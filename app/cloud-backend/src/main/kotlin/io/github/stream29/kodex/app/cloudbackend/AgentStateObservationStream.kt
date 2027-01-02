package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.postgres.AgentStateObservationCloseReason
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.LiveTurnVersion
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.backend.persistence.CloudCommitHints
import io.github.stream29.kodex.app.backend.persistence.PersonalProjectionHint
import io.github.stream29.kodex.app.backend.persistence.ProjectionHintRecheckReason
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrameRejection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.owner
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentStateWireInput
import io.github.stream29.kodex.identity.UserContext
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/**
 * Narrow direct-child wake event delivered by the process-level parent-scope invalidation source
 * for one observed [parentAgentId] (§4.5).
 *
 * Strictly a non-authoritative wakeup hint—never carries child rows, counts, owner `H`, or
 * authorization grants. Emitting [AgentStateFrame.ChildrenChanged] always remains gated behind live
 * primary RR RO `AgentAction.ListAgents` re-verification via [AgentStateOutboundGuard].
 */
internal sealed interface AgentStateParentChildrenWake {
    /** One or more direct children of the observed parent changed (durable or live). */
    data object DirectChildrenChanged : AgentStateParentChildrenWake

    /** Parent-scope notification channel interrupted/reconnected/overflowed; conservative recheck required. */
    data class ChannelInterrupted(
        val reason: String,
    ) : AgentStateParentChildrenWake
}

/**
 * Strongly-typed process-level parent-scope invalidation source to be wired by Cloud assembly
 * (e.g., from folded `subagentParentIds` / live direct-child change routing) without creating
 * per-target polling loops or introducing a new standalone service (§4.5).
 */
internal fun interface AgentStateParentChildrenWakeSource {
    fun subscribeParentChildren(parentAgentId: AgentId): Flow<AgentStateParentChildrenWake>
}

/**
 * Strongly-typed process-level revocation wakeup source to be wired by Cloud assembly (e.g., from
 * auth revocation / member-removal / tenant-deletion signals) so idle A72 streams promptly re-verify
 * and close on revocation (§4.5).
 */
internal fun interface AgentStateRevocationWakeSource {
    fun subscribeRevocations(caller: UserContext): Flow<Unit>
}

/**
 * Non-authoritative wake signals consumed by [AgentStateObservationStream] (§2.6, §3.3, §4.5).
 *
 * Hints never substitute for watermarks, durable state, live state, or authorization: every wake
 * triggers authoritative reads/re-verification through [AgentStateObservationReader].
 */
internal sealed interface AgentStateWakeSignal {
    /** Target's durable `D`, live `L`, or existence may have changed. */
    data object TargetStateHint : AgentStateWakeSignal

    /** Direct children under [parentAgentId] may have changed (`ChildrenChanged` requires independent `ListAgents`). */
    data class DirectChildrenHint(
        val parentAgentId: AgentId,
    ) : AgentStateWakeSignal

    /** Upstream wake channel disconnected/reconnected/overflowed; immediate authoritative recheck required. */
    data class UpstreamChannelInterrupted(
        val channel: String,
        val affectsDirectChildren: Boolean = false,
    ) : AgentStateWakeSignal

    /** Principal/credential/tenant revocation hint; immediate live authorization recheck required. */
    data object RevocationHint : AgentStateWakeSignal

    /** An upstream wake flow ended or failed; stream must run a final recheck and close cleanly for reconnect. */
    data class UpstreamChannelEnded(
        val channel: String,
        val detail: String,
    ) : AgentStateWakeSignal
}

/**
 * Process-level wake source subscribed BEFORE capturing the opening A72 [AgentStateFrame.Snapshot]
 * (§2.6, §3.3, §4.3).
 *
 * [boundOwnerProvider] returns `null` until the opening `Snapshot` establishes target ownership, and
 * the target's [ProjectionOwner] thereafter strictly for non-sensitive post-commit wake filtering
 * (never exposing owner `H` or `ActiveSet`).
 */
internal fun interface AgentStateObservationWakeSource {
    fun subscribe(
        caller: UserContext,
        targetAgentId: AgentId,
        boundOwnerProvider: () -> ProjectionOwner?,
    ): Flow<AgentStateWakeSignal>
}

/**
 * Default event-driven wake composition wiring existing process-level channels (`RedisTurnStoreHandle`,
 * `CloudTurnRecoveryGate`, `CloudCommitHints`, plus optional strongly-typed parent-child and
 * revocation wake sources) without introducing a new service or per-target polling (§2.6, §3.3, §4.5).
 */
internal class CompositeAgentStateWakeSource(
    private val turnStore: RedisTurnStoreHandle,
    private val recoveryGate: CloudTurnRecoveryGate,
    private val commitHints: CloudCommitHints? = null,
    private val parentChildrenWakeSource: AgentStateParentChildrenWakeSource? = null,
    private val revocationWakeSource: AgentStateRevocationWakeSource? = null,
) : AgentStateObservationWakeSource {
    override fun subscribe(
        caller: UserContext,
        targetAgentId: AgentId,
        boundOwnerProvider: () -> ProjectionOwner?,
    ): Flow<AgentStateWakeSignal> = channelFlow {
        launch(start = CoroutineStart.UNDISPATCHED) {
            var sawInitialEmission = false
            try {
                turnStore.activeAgentIdInvalidations().collect { ids ->
                    if (!sawInitialEmission && ids == null) {
                        sawInitialEmission = true
                        return@collect
                    }
                    sawInitialEmission = true
                    when {
                        ids == null -> send(
                            AgentStateWakeSignal.UpstreamChannelInterrupted(
                                channel = "redis_active_invalidations",
                                affectsDirectChildren = false,
                            ),
                        )
                        targetAgentId in ids -> send(AgentStateWakeSignal.TargetStateHint)
                    }
                }
                send(
                    AgentStateWakeSignal.UpstreamChannelEnded(
                        channel = "redis_active_invalidations",
                        detail = "Shared activeAgentIdInvalidations flow completed unexpectedly.",
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                send(
                    AgentStateWakeSignal.UpstreamChannelEnded(
                        channel = "redis_active_invalidations",
                        detail = failure.message ?: failure::class.simpleName.orEmpty(),
                    ),
                )
            }
        }

        launch(start = CoroutineStart.UNDISPATCHED) {
            var sawInitialEmission = false
            try {
                turnStore.headInvalidations(targetAgentId).collect {
                    if (!sawInitialEmission) {
                        sawInitialEmission = true
                        return@collect
                    }
                    send(AgentStateWakeSignal.TargetStateHint)
                }
                send(
                    AgentStateWakeSignal.UpstreamChannelEnded(
                        channel = "redis_head_invalidations",
                        detail = "Target headInvalidations flow completed unexpectedly.",
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                send(
                    AgentStateWakeSignal.UpstreamChannelEnded(
                        channel = "redis_head_invalidations",
                        detail = failure.message ?: failure::class.simpleName.orEmpty(),
                    ),
                )
            }
        }

        launch(start = CoroutineStart.UNDISPATCHED) {
            var previousState: CloudTurnRecoveryGateState? = null
            recoveryGate.state.collect { nextState ->
                val prior = previousState
                previousState = nextState
                if (prior != null && prior != nextState) {
                    send(AgentStateWakeSignal.TargetStateHint)
                }
            }
        }

        if (commitHints != null) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                var sawInitialConfirm = false
                try {
                    commitHints.subscribePersonalProjectionHints().collect { hint ->
                        when (hint) {
                            is PersonalProjectionHint.Owners -> {
                                val boundOwner = boundOwnerProvider()
                                if (boundOwner == null || boundOwner in hint.owners) {
                                    send(AgentStateWakeSignal.TargetStateHint)
                                }
                            }
                            is PersonalProjectionHint.RecheckAll -> {
                                if (hint.reason == ProjectionHintRecheckReason.SubscriptionConfirmed && !sawInitialConfirm) {
                                    sawInitialConfirm = true
                                } else {
                                    send(
                                        AgentStateWakeSignal.UpstreamChannelInterrupted(
                                            channel = "pg_personal_commit_hints:${hint.reason.name}",
                                            affectsDirectChildren = false,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    send(
                        AgentStateWakeSignal.UpstreamChannelEnded(
                            channel = "pg_personal_commit_hints",
                            detail = "Personal projection commit hint flow completed unexpectedly.",
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    send(
                        AgentStateWakeSignal.UpstreamChannelEnded(
                            channel = "pg_personal_commit_hints",
                            detail = failure.message ?: failure::class.simpleName.orEmpty(),
                        ),
                    )
                }
            }
        }

        if (parentChildrenWakeSource != null) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    parentChildrenWakeSource.subscribeParentChildren(targetAgentId).collect { wake ->
                        when (wake) {
                            AgentStateParentChildrenWake.DirectChildrenChanged ->
                                send(AgentStateWakeSignal.DirectChildrenHint(targetAgentId))
                            is AgentStateParentChildrenWake.ChannelInterrupted ->
                                send(
                                    AgentStateWakeSignal.UpstreamChannelInterrupted(
                                        channel = "parent_children:${wake.reason}",
                                        affectsDirectChildren = true,
                                    ),
                                )
                        }
                    }
                    send(
                        AgentStateWakeSignal.UpstreamChannelEnded(
                            channel = "parent_children",
                            detail = "Parent direct-children wake flow completed unexpectedly.",
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    send(
                        AgentStateWakeSignal.UpstreamChannelEnded(
                            channel = "parent_children",
                            detail = failure.message ?: failure::class.simpleName.orEmpty(),
                        ),
                    )
                }
            }
        }

        if (revocationWakeSource != null) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    revocationWakeSource.subscribeRevocations(caller).collect {
                        send(AgentStateWakeSignal.RevocationHint)
                    }
                    send(
                        AgentStateWakeSignal.UpstreamChannelEnded(
                            channel = "auth_revocations",
                            detail = "Revocation wake flow completed unexpectedly.",
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    send(
                        AgentStateWakeSignal.UpstreamChannelEnded(
                            channel = "auth_revocations",
                            detail = failure.message ?: failure::class.simpleName.orEmpty(),
                        ),
                    )
                }
            }
        }
    }
}

/**
 * Opening request for one target-scoped A72 observation stream (§4.3, §4.5).
 *
 * - [Initial]: brand-new observation for [targetAgentId] (never emits `TargetDeleted` on open).
 * - [Reconnect]: reconnect against an already-known [expectedTarget] identity (with optional prior
 *   [previousGeneration] / [previousConfirmedLive] / [priorProjection] for §1.5 / §3.5 `Merge` vs
 *   `Replace` continuity). Even on reconnect, opening readiness still requires a legal first
 *   [AgentStateFrame.Snapshot]—never empty `Ready`, keepalive, or `Deleted` as first frame.
 */
internal sealed interface AgentStateStreamRequest {
    val targetAgentId: AgentId

    data class Initial(
        override val targetAgentId: AgentId,
    ) : AgentStateStreamRequest

    data class Reconnect(
        val expectedTarget: AgentIdentity,
        val previousGeneration: LiveObservationGeneration? = null,
        val previousConfirmedLive: LiveTurnVersion? = null,
        val priorProjection: AgentProjection? = null,
    ) : AgentStateStreamRequest {
        init {
            if (priorProjection != null) {
                require(priorProjection.identity == expectedTarget) {
                    "Reconnect.priorProjection.identity (${priorProjection.identity}) " +
                        "must match expectedTarget ($expectedTarget)."
                }
            }
        }

        override val targetAgentId: AgentId
            get() = expectedTarget.agentId
    }
}

/** Outbound frame consumer invoked strictly behind [AgentStateOutboundGuard] (§4.5). */
internal fun interface AgentStateFrameSink {
    suspend fun emit(frame: AgentStateFrame)
}

/**
 * Reason an A72 stream failed BEFORE emitting its mandatory opening [AgentStateFrame.Snapshot]
 * (§4.3). Ktor/route adapters must reject BEFORE committing HTTP 200 and never emit keepalive.
 */
internal sealed interface AgentStatePreSnapshotFailure {
    data class Closed(val reason: AgentStateObservationCloseReason) : AgentStatePreSnapshotFailure

    /** Target was already physically deleted before a reconnect could establish a new Snapshot. */
    data class TargetDeletedBeforeSnapshot(val target: AgentIdentity) : AgentStatePreSnapshotFailure

    data class Unavailable(val reason: AgentStateUnavailableReason) : AgentStatePreSnapshotFailure

    data class ProtocolRejected(val reason: AgentStateFrameRejection) : AgentStatePreSnapshotFailure
}

/** Preserved pending recheck obligations when an established A72 stream stops cleanly for reconnect. */
internal data class AgentStatePendingObligations(
    val pendingStateRecheck: Boolean,
    val pendingChildrenChanged: Boolean,
    val pendingAuthRecheck: Boolean,
) {
    val hasAny: Boolean
        get() = pendingStateRecheck || pendingChildrenChanged || pendingAuthRecheck
}

/** Reason an already-ready A72 stream was interrupted and closed for reconnect without fabricating frames. */
internal sealed interface AgentStateStreamInterruptReason {
    data class LiveUnavailable(val reason: AgentStateUnavailableReason) : AgentStateStreamInterruptReason

    data class UpstreamWakeChannelEnded(
        val channel: String,
        val detail: String,
    ) : AgentStateStreamInterruptReason

    data class ProtocolRejected(val reason: AgentStateFrameRejection) : AgentStateStreamInterruptReason
}

/** Terminal outcome of running one target-scoped A72 observation stream (§4.3, §4.5). */
internal sealed interface AgentStateStreamOutcome {
    /** Failed before any opening [AgentStateFrame.Snapshot] was emitted (no HTTP 200 committed). */
    data class FailedBeforeSnapshot(
        val failure: AgentStatePreSnapshotFailure,
    ) : AgentStateStreamOutcome

    /** Established stream emitted authoritative [AgentStateFrame.Deleted] and closed cleanly. */
    data class CompletedAfterTargetDeleted(
        val target: AgentIdentity,
    ) : AgentStateStreamOutcome

    /** Established stream lost `Observe`, caller/owner/tenant changed or deleting, or proof failed; frames dropped. */
    data class Revoked(
        val reason: AgentStateObservationCloseReason,
    ) : AgentStateStreamOutcome

    /** Established stream interrupted cleanly for reconnect while preserving unfulfilled recheck obligations. */
    data class Interrupted(
        val reason: AgentStateStreamInterruptReason,
        val pendingObligations: AgentStatePendingObligations,
        val lastState: AgentStateStreamState.Ready,
    ) : AgentStateStreamOutcome
}

/**
 * Single-target A72 observation stream orchestrator composing [AgentStateObservationReader],
 * [AgentStateFrame] handshake/reducer invariants, and event-driven upstream wakes (§2.6, §3.3,
 * §4.1–4.5).
 *
 * Invariants:
 * - Subscribes to [wakeSource] BEFORE calling `establishSnapshot`/`reconnectSnapshot` so zero
 *   target or direct-child changes occurring during initial read are lost.
 * - Never establishes readiness with empty `Ready`, keepalive, or non-Snapshot frames; validates
 *   every opening and follow-up frame via `reduceAgentStateWireInput`.
 * - Gates every outbound frame (`Snapshot`, `Updated`, `Deleted`, `ChildrenChanged`) strictly
 *   through [AgentStateOutboundGuard]; emits `ChildrenChanged(parentAgentId)` ONLY when independent
 *   `AgentAction.ListAgents` is authorized (suppressing `ListAgentsDenied` without breaking an
 *   active `Observe` stream).
 * - Preserves concurrent in-flight changes and pending recheck obligations across reads; never
 *   treats wake hints as watermarks, never sends owner `H` or `ActiveSet`, and never runs a
 *   per-target polling loop.
 */
internal class AgentStateObservationStream(
    private val reader: AgentStateObservationReader,
    private val wakeSource: AgentStateObservationWakeSource,
) {
    /**
     * Runs one single-target A72 observation stream until terminal deletion, revocation, interruption,
     * or coroutine cancellation. Invokes [sink] ONLY behind live [AgentStateOutboundGuard] checks.
     */
    suspend fun run(
        caller: UserContext,
        request: AgentStateStreamRequest,
        sink: AgentStateFrameSink,
    ): AgentStateStreamOutcome = coroutineScope {
        currentCoroutineContext().ensureActive()
        val mailbox = ObservationWakeMailbox()
        val boundOwnerRef = AtomicReference<ProjectionOwner?>(
            (request as? AgentStateStreamRequest.Reconnect)?.expectedTarget?.owner,
        )

        // Step 1: Subscribe to upstream wake channels BEFORE taking the opening Snapshot (§4.3).
        val wakeCollector = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                wakeSource.subscribe(
                    caller = caller,
                    targetAgentId = request.targetAgentId,
                    boundOwnerProvider = boundOwnerRef::get,
                ).collect { signal ->
                    mailbox.record(signal, request.targetAgentId)
                }
                mailbox.recordUpstreamEnded(
                    channel = "wake_source",
                    detail = "A72 wake source flow completed unexpectedly.",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mailbox.recordUpstreamEnded(
                    channel = "wake_source",
                    detail = failure.message ?: failure::class.simpleName.orEmpty(),
                )
            }
        }

        try {
            // Step 2: Capture legal opening Snapshot and verify first-frame handshake before emitting.
            val openingResult = when (request) {
                is AgentStateStreamRequest.Initial ->
                    reader.establishSnapshot(caller = caller, targetAgentId = request.targetAgentId)
                is AgentStateStreamRequest.Reconnect ->
                    reader.reconnectSnapshot(
                        caller = caller,
                        expectedTarget = request.expectedTarget,
                        previousGeneration = request.previousGeneration,
                        previousConfirmedLive = request.previousConfirmedLive,
                    )
            }
            val openingReady = when (openingResult) {
                is AgentStateSnapshotReadResult.Closed ->
                    return@coroutineScope AgentStateStreamOutcome.FailedBeforeSnapshot(
                        AgentStatePreSnapshotFailure.Closed(openingResult.reason),
                    )
                is AgentStateSnapshotReadResult.TargetDeleted ->
                    return@coroutineScope AgentStateStreamOutcome.FailedBeforeSnapshot(
                        AgentStatePreSnapshotFailure.TargetDeletedBeforeSnapshot(openingResult.target),
                    )
                is AgentStateSnapshotReadResult.Unavailable ->
                    return@coroutineScope AgentStateStreamOutcome.FailedBeforeSnapshot(
                        AgentStatePreSnapshotFailure.Unavailable(openingResult.reason),
                    )
                is AgentStateSnapshotReadResult.Ready -> openingResult
            }

            // Bind target owner for subsequent non-sensitive PG post-commit wake filtering.
            boundOwnerRef.set(openingReady.binding.target.owner)

            val awaitingState = AgentStateStreamState.AwaitingSnapshot(
                binding = openingReady.binding.toWireTargetBinding(),
                priorProjection = (request as? AgentStateStreamRequest.Reconnect)?.priorProjection,
            )
            val initialStep = reduceAgentStateWireInput(
                state = awaitingState,
                input = AgentStateWireInput.Frame(openingReady.snapshot),
            )
            var streamState = when (initialStep) {
                is AgentStateStreamStep.ReadyEstablished -> initialStep.state
                is AgentStateStreamStep.Rejected ->
                    return@coroutineScope AgentStateStreamOutcome.FailedBeforeSnapshot(
                        AgentStatePreSnapshotFailure.ProtocolRejected(initialStep.reason),
                    )
                else -> error("Unexpected opening A72 step: $initialStep")
            }

            // Gate the opening Snapshot itself through outboundGuard before committing readiness.
            when (val delivered = openingReady.outboundGuard.emitIfAuthorized(openingReady.snapshot) { sink.emit(it) }) {
                is AgentStateOutboundDelivery.Delivered -> Unit
                is AgentStateOutboundDelivery.Revoked ->
                    return@coroutineScope AgentStateStreamOutcome.FailedBeforeSnapshot(
                        AgentStatePreSnapshotFailure.Closed(delivered.reason),
                    )
                is AgentStateOutboundDelivery.TargetDeleted ->
                    return@coroutineScope AgentStateStreamOutcome.FailedBeforeSnapshot(
                        when (request) {
                            is AgentStateStreamRequest.Initial ->
                                AgentStatePreSnapshotFailure.Closed(
                                    AgentStateObservationCloseReason.TargetNotFoundOrUnavailable,
                                )
                            is AgentStateStreamRequest.Reconnect ->
                                AgentStatePreSnapshotFailure.TargetDeletedBeforeSnapshot(delivered.target)
                        },
                    )
            }

            var currentBinding = openingReady.binding
            var currentGeneration = openingReady.generation
            var currentGuard = openingReady.outboundGuard

            // Step 3: Event-driven wake drain loop (zero per-target polling; preserves in-flight changes).
            while (currentCoroutineContext().isActive) {
                val batch = mailbox.takePendingOrNull()
                if (batch == null) {
                    val ended = mailbox.upstreamEndedOrNull()
                    if (ended != null) {
                        return@coroutineScope AgentStateStreamOutcome.Interrupted(
                            reason = AgentStateStreamInterruptReason.UpstreamWakeChannelEnded(
                                channel = ended.channel,
                                detail = ended.detail,
                            ),
                            pendingObligations = mailbox.snapshotObligations(),
                            lastState = streamState,
                        )
                    }
                    mailbox.awaitWake()
                    continue
                }

                var ranPgAuthCheck = false

                if (batch.stateRecheck) {
                    ranPgAuthCheck = true
                    val deltaResult = reader.readDelta(
                        binding = currentBinding,
                        previousGeneration = currentGeneration,
                        previousProjection = streamState.projection,
                    )
                    when (deltaResult) {
                        is AgentStateDeltaReadResult.Closed -> {
                            mailbox.discardAll()
                            return@coroutineScope AgentStateStreamOutcome.Revoked(deltaResult.reason)
                        }
                        is AgentStateDeltaReadResult.Unavailable -> {
                            // Preserve unfulfilled recheck obligation without fabricating frames.
                            mailbox.restoreObligations(
                                stateRecheck = true,
                                childrenChanged = batch.childrenChanged,
                                authRecheck = batch.authRecheck,
                            )
                            return@coroutineScope AgentStateStreamOutcome.Interrupted(
                                reason = AgentStateStreamInterruptReason.LiveUnavailable(deltaResult.reason),
                                pendingObligations = mailbox.snapshotObligations(),
                                lastState = streamState,
                            )
                        }
                        is AgentStateDeltaReadResult.TargetDeleted -> {
                            mailbox.discardAll()
                            return@coroutineScope emitTerminalDeleted(
                                guard = currentGuard,
                                streamState = streamState,
                                deletedFrame = deltaResult.frame,
                                sink = sink,
                            )
                        }
                        is AgentStateDeltaReadResult.Unchanged -> {
                            currentBinding = deltaResult.binding
                            currentGeneration = deltaResult.generation
                        }
                        is AgentStateDeltaReadResult.Updated -> {
                            if (deltaResult.projection.durable.childCount != streamState.projection.durable.childCount) {
                                mailbox.markChildrenChanged()
                            }
                            val nextStep = reduceAgentStateWireInput(
                                state = streamState,
                                input = AgentStateWireInput.Frame(deltaResult.frame),
                            )
                            val nextState = when (nextStep) {
                                is AgentStateStreamStep.Updated -> nextStep.state
                                is AgentStateStreamStep.Rejected -> {
                                    mailbox.restoreObligations(
                                        stateRecheck = true,
                                        childrenChanged = batch.childrenChanged,
                                        authRecheck = batch.authRecheck,
                                    )
                                    return@coroutineScope AgentStateStreamOutcome.Interrupted(
                                        reason = AgentStateStreamInterruptReason.ProtocolRejected(nextStep.reason),
                                        pendingObligations = mailbox.snapshotObligations(),
                                        lastState = streamState,
                                    )
                                }
                                else -> error("Unexpected A72 update step: $nextStep")
                            }
                            when (
                                val delivery = deltaResult.outboundGuard.emitIfAuthorized(deltaResult.frame) {
                                    sink.emit(it)
                                }
                            ) {
                                is AgentStateOutboundDelivery.Delivered -> {
                                    streamState = nextState
                                    currentBinding = deltaResult.binding
                                    currentGeneration = deltaResult.generation
                                    currentGuard = deltaResult.outboundGuard
                                }
                                is AgentStateOutboundDelivery.Revoked -> {
                                    mailbox.discardAll()
                                    return@coroutineScope AgentStateStreamOutcome.Revoked(delivery.reason)
                                }
                                is AgentStateOutboundDelivery.TargetDeleted -> {
                                    mailbox.discardAll()
                                    return@coroutineScope emitTerminalDeleted(
                                        guard = deltaResult.outboundGuard,
                                        streamState = streamState,
                                        deletedFrame = delivery.deletedFrame,
                                        sink = sink,
                                    )
                                }
                            }
                        }
                        is AgentStateDeltaReadResult.ReplacementSnapshot -> {
                            if (deltaResult.frame.durable.childCount != streamState.projection.durable.childCount) {
                                mailbox.markChildrenChanged()
                            }
                            val nextStep = reduceAgentStateWireInput(
                                state = streamState,
                                input = AgentStateWireInput.Frame(deltaResult.frame),
                            )
                            val nextState = when (nextStep) {
                                is AgentStateStreamStep.Updated -> nextStep.state
                                is AgentStateStreamStep.Rejected -> {
                                    mailbox.restoreObligations(
                                        stateRecheck = true,
                                        childrenChanged = batch.childrenChanged,
                                        authRecheck = batch.authRecheck,
                                    )
                                    return@coroutineScope AgentStateStreamOutcome.Interrupted(
                                        reason = AgentStateStreamInterruptReason.ProtocolRejected(nextStep.reason),
                                        pendingObligations = mailbox.snapshotObligations(),
                                        lastState = streamState,
                                    )
                                }
                                else -> error("Unexpected A72 replacement snapshot step: $nextStep")
                            }
                            when (
                                val delivery = deltaResult.outboundGuard.emitIfAuthorized(deltaResult.frame) {
                                    sink.emit(it)
                                }
                            ) {
                                is AgentStateOutboundDelivery.Delivered -> {
                                    streamState = nextState
                                    currentBinding = deltaResult.binding
                                    currentGeneration = deltaResult.generation
                                    currentGuard = deltaResult.outboundGuard
                                }
                                is AgentStateOutboundDelivery.Revoked -> {
                                    mailbox.discardAll()
                                    return@coroutineScope AgentStateStreamOutcome.Revoked(delivery.reason)
                                }
                                is AgentStateOutboundDelivery.TargetDeleted -> {
                                    mailbox.discardAll()
                                    return@coroutineScope emitTerminalDeleted(
                                        guard = deltaResult.outboundGuard,
                                        streamState = streamState,
                                        deletedFrame = delivery.deletedFrame,
                                        sink = sink,
                                    )
                                }
                            }
                        }
                    }
                }

                // Independent ListAgents gate for ChildrenChanged(parentAgentId) (§4.5).
                if (batch.childrenChanged || mailbox.consumePendingChildrenChanged()) {
                    ranPgAuthCheck = true
                    val childrenFrame = AgentStateFrame.ChildrenChanged(parentAgentId = currentBinding.targetAgentId)
                    val nextChildrenState = when (
                        val step = reduceAgentStateWireInput(
                            state = streamState,
                            input = AgentStateWireInput.Frame(childrenFrame),
                        )
                    ) {
                        is AgentStateStreamStep.ChildrenInvalidated -> step.state
                        is AgentStateStreamStep.Rejected -> {
                            mailbox.restoreObligations(
                                stateRecheck = false,
                                childrenChanged = true,
                                authRecheck = batch.authRecheck,
                            )
                            return@coroutineScope AgentStateStreamOutcome.Interrupted(
                                reason = AgentStateStreamInterruptReason.ProtocolRejected(step.reason),
                                pendingObligations = mailbox.snapshotObligations(),
                                lastState = streamState,
                            )
                        }
                        else -> error("Unexpected A72 children-changed step: $step")
                    }
                    when (val delivery = currentGuard.emitChildrenChangedIfAuthorized { sink.emit(it) }) {
                        is AgentStateOutboundDelivery.Delivered -> {
                            streamState = nextChildrenState
                        }
                        is AgentStateOutboundDelivery.Revoked -> {
                            if (delivery.reason == AgentStateObservationCloseReason.ListAgentsDenied) {
                                // Caller still holds Observe; suppress ChildrenChanged without breaking Observe stream.
                                currentBinding = currentBinding.copy(childrenChangeAuthorized = false)
                            } else {
                                mailbox.discardAll()
                                return@coroutineScope AgentStateStreamOutcome.Revoked(delivery.reason)
                            }
                        }
                        is AgentStateOutboundDelivery.TargetDeleted -> {
                            mailbox.discardAll()
                            return@coroutineScope emitTerminalDeleted(
                                guard = currentGuard,
                                streamState = streamState,
                                deletedFrame = delivery.deletedFrame,
                                sink = sink,
                            )
                        }
                    }
                }

                if (batch.authRecheck && !ranPgAuthCheck) {
                    val probeFrame = AgentStateFrame.Snapshot(
                        target = currentBinding.target,
                        projection = streamState.projection,
                    )
                    when (val auth = currentGuard.reverifyForFrame(probeFrame)) {
                        is AgentStateOutboundAuthorization.Authorized -> {
                            currentBinding = auth.binding
                        }
                        is AgentStateOutboundAuthorization.Revoked -> {
                            mailbox.discardAll()
                            return@coroutineScope AgentStateStreamOutcome.Revoked(auth.reason)
                        }
                        is AgentStateOutboundAuthorization.TargetDeleted -> {
                            mailbox.discardAll()
                            return@coroutineScope emitTerminalDeleted(
                                guard = currentGuard,
                                streamState = streamState,
                                deletedFrame = auth.deletedFrame,
                                sink = sink,
                            )
                        }
                    }
                }
            }
            // Only cancellation falls through; propagate its cause, never a synthetic outcome.
            awaitCancellation()
        } finally {
            wakeCollector.cancel()
        }
    }

    /**
     * Exposes a cold [Flow] of verified [AgentStateFrame]s suitable for Ktor SSE adapters (e.g.,
     * `CloudBusinessSse.writeBusinessStream`).
     *
     * - Emits zero frames before a verified opening [AgentStateFrame.Snapshot] passes
     *   [AgentStateOutboundGuard].
     * - If establishment fails before the first Snapshot, throws the [Throwable] returned by
     *   [mapPreSnapshotFailure] so the HTTP adapter can reject before committing HTTP 200.
     * - Invokes [onOutcome] once on any non-cancellation completion (including post-snapshot
     *   deletion, revocation, or clean interruption for reconnect).
     */
    fun openFlow(
        caller: UserContext,
        request: AgentStateStreamRequest,
        mapPreSnapshotFailure: (AgentStatePreSnapshotFailure) -> Throwable,
        onOutcome: ((AgentStateStreamOutcome) -> Unit)? = null,
    ): Flow<AgentStateFrame> = flow {
        val outcome = run(
            caller = caller,
            request = request,
            sink = AgentStateFrameSink { frame -> emit(frame) },
        )
        onOutcome?.invoke(outcome)
        if (outcome is AgentStateStreamOutcome.FailedBeforeSnapshot) {
            throw mapPreSnapshotFailure(outcome.failure)
        }
    }

    private suspend fun emitTerminalDeleted(
        guard: AgentStateOutboundGuard,
        streamState: AgentStateStreamState.Ready,
        deletedFrame: AgentStateFrame.Deleted,
        sink: AgentStateFrameSink,
    ): AgentStateStreamOutcome {
        when (val step = reduceAgentStateWireInput(streamState, AgentStateWireInput.Frame(deletedFrame))) {
            is AgentStateStreamStep.Deleted -> Unit
            is AgentStateStreamStep.Rejected -> return AgentStateStreamOutcome.Revoked(
                AgentStateObservationCloseReason.ScopeDataCorrupted,
            )
            else -> error("Unexpected A72 deleted step: $step")
        }
        return when (val delivery = guard.emitIfAuthorized(deletedFrame) { sink.emit(it) }) {
            is AgentStateOutboundDelivery.Delivered ->
                AgentStateStreamOutcome.CompletedAfterTargetDeleted(deletedFrame.target)
            is AgentStateOutboundDelivery.TargetDeleted ->
                AgentStateStreamOutcome.CompletedAfterTargetDeleted(delivery.target)
            is AgentStateOutboundDelivery.Revoked ->
                AgentStateStreamOutcome.Revoked(delivery.reason)
        }
    }
}

private data class DrainedWakeBatch(
    val stateRecheck: Boolean,
    val childrenChanged: Boolean,
    val authRecheck: Boolean,
)

private data class UpstreamEndRecord(
    val channel: String,
    val detail: String,
)

/**
 * Thread-safe coalescing wake mailbox with zero unbounded queues. Recording new wakes during an
 * active PG/Redis read sets fresh dirty bits so in-flight changes are never dropped.
 */
private class ObservationWakeMailbox {
    private val lock = Any()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var pendingStateRecheck: Boolean = false
    private var pendingChildrenChanged: Boolean = false
    private var pendingAuthRecheck: Boolean = false
    private var upstreamEnded: UpstreamEndRecord? = null

    fun record(signal: AgentStateWakeSignal, expectedTargetAgentId: AgentId) {
        val shouldSignal = synchronized(lock) {
            when (signal) {
                AgentStateWakeSignal.TargetStateHint -> {
                    pendingStateRecheck = true
                    true
                }
                is AgentStateWakeSignal.DirectChildrenHint -> {
                    if (signal.parentAgentId == expectedTargetAgentId) {
                        pendingChildrenChanged = true
                        true
                    } else {
                        false
                    }
                }
                is AgentStateWakeSignal.UpstreamChannelInterrupted -> {
                    pendingStateRecheck = true
                    if (signal.affectsDirectChildren) {
                        pendingChildrenChanged = true
                    }
                    true
                }
                AgentStateWakeSignal.RevocationHint -> {
                    pendingAuthRecheck = true
                    true
                }
                is AgentStateWakeSignal.UpstreamChannelEnded -> {
                    if (upstreamEnded == null) {
                        upstreamEnded = UpstreamEndRecord(signal.channel, signal.detail)
                    }
                    pendingStateRecheck = true
                    true
                }
            }
        }
        if (shouldSignal) {
            wake.trySend(Unit)
        }
    }

    fun recordUpstreamEnded(channel: String, detail: String) {
        synchronized(lock) {
            if (upstreamEnded == null) {
                upstreamEnded = UpstreamEndRecord(channel, detail)
            }
            pendingStateRecheck = true
        }
        wake.trySend(Unit)
    }

    fun markChildrenChanged() {
        synchronized(lock) {
            pendingChildrenChanged = true
        }
    }

    fun consumePendingChildrenChanged(): Boolean = synchronized(lock) {
        val flag = pendingChildrenChanged
        pendingChildrenChanged = false
        flag
    }

    fun takePendingOrNull(): DrainedWakeBatch? = synchronized(lock) {
        if (!pendingStateRecheck && !pendingChildrenChanged && !pendingAuthRecheck) {
            return@synchronized null
        }
        val batch = DrainedWakeBatch(
            stateRecheck = pendingStateRecheck,
            childrenChanged = pendingChildrenChanged,
            authRecheck = pendingAuthRecheck,
        )
        pendingStateRecheck = false
        pendingChildrenChanged = false
        pendingAuthRecheck = false
        batch
    }

    fun restoreObligations(
        stateRecheck: Boolean,
        childrenChanged: Boolean,
        authRecheck: Boolean,
    ) {
        synchronized(lock) {
            if (stateRecheck) pendingStateRecheck = true
            if (childrenChanged) pendingChildrenChanged = true
            if (authRecheck) pendingAuthRecheck = true
        }
    }

    fun snapshotObligations(): AgentStatePendingObligations = synchronized(lock) {
        AgentStatePendingObligations(
            pendingStateRecheck = pendingStateRecheck,
            pendingChildrenChanged = pendingChildrenChanged,
            pendingAuthRecheck = pendingAuthRecheck,
        )
    }

    fun discardAll() {
        synchronized(lock) {
            pendingStateRecheck = false
            pendingChildrenChanged = false
            pendingAuthRecheck = false
        }
    }

    fun upstreamEndedOrNull(): UpstreamEndRecord? = synchronized(lock) { upstreamEnded }

    suspend fun awaitWake() {
        wake.receive()
    }
}
