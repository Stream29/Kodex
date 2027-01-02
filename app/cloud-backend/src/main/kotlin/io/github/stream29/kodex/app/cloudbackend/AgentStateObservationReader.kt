package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.postgres.AgentStateObservationBinding
import io.github.stream29.kodex.agentsession.postgres.AgentStateObservationCloseReason
import io.github.stream29.kodex.agentsession.postgres.AgentStateObservationResult
import io.github.stream29.kodex.agentsession.postgres.AgentStateObservationScope
import io.github.stream29.kodex.agentsession.postgres.AgentStateObservedTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCheck
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCorruption
import io.github.stream29.kodex.agentturn.contract.LiveTurnConfirmResult
import io.github.stream29.kodex.agentturn.contract.LiveTurnObservationSnapshot
import io.github.stream29.kodex.agentturn.contract.LiveTurnResolution
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.agentturn.contract.LiveTurnVersion
import io.github.stream29.kodex.agentturn.contract.TurnStoreException
import io.github.stream29.kodex.agentturn.contract.resolveWith
import io.github.stream29.kodex.agentturn.redis.RedisServerRunId
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionMergeResult
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrameBuildResult
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateHandshakeDecision
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.IdentifiedLiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.buildAgentStateSnapshotFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.buildAgentStateUpdatedFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.composeAgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.evaluateAgentStateFirstFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.merge
import io.github.stream29.kodex.identity.UserContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Default bounded PG↔Redis convergence passes for single-target A72 reads (§3.3, §4.5). */
internal const val DefaultAgentStateMaxReconcilePasses: Int = 2

/** Hard upper bound on PG↔Redis reconcile passes to prevent unbounded retry loops. */
internal const val MaxAgentStateMaxReconcilePasses: Int = 4

/** Validated runtime limits for server-side single-target A72 observation reads (§3.3, §4.5). */
internal data class AgentStateObservationReaderConfig(
    val maxReconcilePasses: Int = DefaultAgentStateMaxReconcilePasses,
) {
    init {
        require(maxReconcilePasses in 1..MaxAgentStateMaxReconcilePasses) {
            "maxReconcilePasses must be in 1..$MaxAgentStateMaxReconcilePasses, got $maxReconcilePasses."
        }
    }
}

/** Deterministic fail-closed reason A72 live observation cannot safely produce a consistent frame (§3.3, §3.5, §4.5). */
internal sealed interface AgentStateUnavailableReason {
    /** [CloudTurnRecoveryGate] is not `Ready` (e.g. `Uninitialized`, `Recovering`, `AwaitingRunIdVerification`). */
    data class GateNotReady(
        val gateState: CloudTurnRecoveryGateState,
    ) : AgentStateUnavailableReason

    /** Redis run generation changed mid-read; escalated via [CloudTurnRecoveryGate.probeRunGeneration]. */
    data class RunGenerationChanged(
        val expectedRunId: RedisServerRunId,
        val observedRunId: RedisServerRunId?,
    ) : AgentStateUnavailableReason

    /** Companion or key-type corruption detected; escalated via [CloudTurnRecoveryGate.reportCompanionCorruption]. */
    data class LiveCompanionCorrupted(
        val reason: LiveTurnCompanionCorruption,
        val agentId: AgentId,
    ) : AgentStateUnavailableReason

    /**
     * Unsettled PG `cancelling_handoff_pending` obligation cannot be proven active or terminal in
     * Redis; never fabricates `Idle` or drops the handoff obligation (§3.4, §3.5).
     */
    data class PendingCancellingHandoffRecoveryRequired(
        val agentId: AgentId,
        val turnClock: TurnClock,
    ) : AgentStateUnavailableReason

    /**
     * Provisional turn, concurrent PG/Redis skew, or non-clean Redis artifact did not settle within
     * bounded reconcile passes; stop without fabricating `Idle` or deleting the target.
     */
    data class LiveEvidenceUnsettled(
        val agentId: AgentId,
        val detail: String,
    ) : AgentStateUnavailableReason

    /** Redis observation failed closed (excluding coroutine cancellation, which propagates). */
    data class RedisObservationFailed(
        val detail: String,
    ) : AgentStateUnavailableReason
}

/** Outcome of re-verifying outbound eligibility right before transmitting an [AgentStateFrame] (§4.5). */
internal sealed interface AgentStateOutboundAuthorization {
    /** Caller, tenant, active owner, target identity, and required authority (`Observe`, plus `ListAgents` for `ChildrenChanged`) hold. */
    data class Authorized(
        val binding: AgentStateObservationBinding,
    ) : AgentStateOutboundAuthorization

    /**
     * Target was physically deleted in PG while caller, tenant, active non-deleting owner, `Observe`,
     * and `agents_access` RLS visibility all remain proven intact. Non-delete frames must be dropped
     * in favor of [deletedFrame].
     */
    data class TargetDeleted(
        val target: AgentIdentity,
        val deletedFrame: AgentStateFrame.Deleted,
    ) : AgentStateOutboundAuthorization

    /** Authorization revoked, caller/owner/tenant changed or deleting, or proof/data failed; drop queued frames immediately. */
    data class Revoked(
        val reason: AgentStateObservationCloseReason,
    ) : AgentStateOutboundAuthorization
}

/** Outcome of emitting an [AgentStateFrame] strictly behind a live pre-outbound authorization barrier (§4.5). */
internal sealed interface AgentStateOutboundDelivery<out R> {
    data class Delivered<out R>(
        val value: R,
    ) : AgentStateOutboundDelivery<R>

    /** Stale non-delete frame dropped because PG proved physical target deletion under intact `Observe` + RLS. */
    data class TargetDeleted(
        val target: AgentIdentity,
        val deletedFrame: AgentStateFrame.Deleted,
    ) : AgentStateOutboundDelivery<Nothing>

    /** Outbound eligibility revoked; queued frame dropped without invoking `emit`. */
    data class Revoked(
        val reason: AgentStateObservationCloseReason,
    ) : AgentStateOutboundDelivery<Nothing>
}

/**
 * Bound pre-outbound authorization barrier returned alongside verified A72 snapshots and updates
 * (§4.5). Never allows queued frames to bypass live primary RR RO re-verification, enforces
 * independent `AgentAction.ListAgents` on `ChildrenChanged(parentAgentId)`, and strips outbound
 * eligibility immediately on revocation or owner/tenant deletion.
 */
internal interface AgentStateOutboundGuard {
    val binding: AgentStateObservationBinding

    suspend fun reverifyForFrame(
        frame: AgentStateFrame,
    ): AgentStateOutboundAuthorization

    suspend fun <R> emitIfAuthorized(
        frame: AgentStateFrame,
        emit: suspend (AgentStateFrame) -> R,
    ): AgentStateOutboundDelivery<R>

    suspend fun <R> emitChildrenChangedIfAuthorized(
        emit: suspend (AgentStateFrame.ChildrenChanged) -> R,
    ): AgentStateOutboundDelivery<R>
}

/** Result of reading an authoritative A72 target [AgentStateFrame.Snapshot] (establish, reconnect, or refresh). */
internal sealed interface AgentStateSnapshotReadResult {
    /**
     * Authoritative target-matched [snapshot] (already verified via `buildAgentStateSnapshotFrame`,
     * `evaluateAgentStateFirstFrame`, and post-Redis `reverifyOutbound`); legal first frame before
     * committing HTTP 200 (§4.3, §4.5).
     */
    data class Ready(
        val binding: AgentStateObservationBinding,
        val generation: LiveObservationGeneration,
        val snapshot: AgentStateFrame.Snapshot,
        val observedAtMs: Long,
        val outboundGuard: AgentStateOutboundGuard,
    ) : AgentStateSnapshotReadResult

    /**
     * Proven physical target deletion strictly for an already-held binding/identity (never emitted
     * on initial [AgentStateObservationReader.establishSnapshot]).
     */
    data class TargetDeleted(
        val target: AgentIdentity,
        val frame: AgentStateFrame.Deleted,
    ) : AgentStateSnapshotReadResult

    /** Caller/owner/tenant changed or deleting, `Observe` denied, target unavailable, or proof/data failed. */
    data class Closed(
        val reason: AgentStateObservationCloseReason,
    ) : AgentStateSnapshotReadResult

    /** Redis run generation or live turn evidence could not prove a consistent `(D, L)` pair. */
    data class Unavailable(
        val reason: AgentStateUnavailableReason,
    ) : AgentStateSnapshotReadResult
}

/** Result of reading an incremental A72 update against an already-established target projection (§4.5). */
internal sealed interface AgentStateDeltaReadResult {
    /** Incremental target `D`, `L`, or joint `(D, L)` update within the same valid Redis run generation. */
    data class Updated(
        val binding: AgentStateObservationBinding,
        val generation: LiveObservationGeneration,
        val frame: AgentStateFrame.Updated,
        val projection: AgentProjection,
        val observedAtMs: Long,
        val outboundGuard: AgentStateOutboundGuard,
    ) : AgentStateDeltaReadResult

    /**
     * Redis run generation changed relative to `previousGeneration`: emits a full
     * [AgentStateFrame.Snapshot] with [LiveBaselineMode.Replace] so stale prior `L` cannot shadow
     * the new generation (§1.5, §3.5).
     */
    data class ReplacementSnapshot(
        val binding: AgentStateObservationBinding,
        val generation: LiveObservationGeneration,
        val frame: AgentStateFrame.Snapshot,
        val observedAtMs: Long,
        val outboundGuard: AgentStateOutboundGuard,
    ) : AgentStateDeltaReadResult

    /** Target remains live and authorized under the same generation with no new outward `D` or `L` advance. */
    data class Unchanged(
        val binding: AgentStateObservationBinding,
        val generation: LiveObservationGeneration,
        val observedAtMs: Long,
    ) : AgentStateDeltaReadResult

    /** Target was physically deleted under intact caller + active owner + `Observe` + `agents_access` RLS proof. */
    data class TargetDeleted(
        val target: AgentIdentity,
        val frame: AgentStateFrame.Deleted,
    ) : AgentStateDeltaReadResult

    /** Authorization revoked, caller/owner/tenant changed or deleting, or proof/data failed. */
    data class Closed(
        val reason: AgentStateObservationCloseReason,
    ) : AgentStateDeltaReadResult

    /** Live observation could not prove a consistent target update without guessing `Idle` or deletion. */
    data class Unavailable(
        val reason: AgentStateUnavailableReason,
    ) : AgentStateDeltaReadResult
}

/**
 * Server-side U14 single-target A72 observation reader and pre-outbound authorization barrier
 * (§3.3, §4.1–4.5).
 *
 * Invariants:
 * - Consumes strictly [AgentStateObservationScope] (primary RR RO, real `AgentAction.Observe`,
 *   independent `AgentAction.ListAgents`, `agents_access` RLS visibility proof),
 *   [RedisTurnStoreHandle] (single-target `inspectLiveTurnObservation`, `readServerRunId`, and
 *   conditional `confirmLiveTurnIssued` ONLY on `LiveTurnResolution.ConfirmIssuedRequired`), and
 *   [CloudTurnRecoveryGate].
 * - Always releases PG before reading Redis; never borrows Personal G168/H/`ActiveSet`, never
 *   impersonates a user, never spawns agents or mutates business state, and never performs
 *   unconditional turn confirmation.
 * - Never infers `TargetDeleted` from invisibility, permission drift, RLS, owner deletion, or
 *   initial open absence; never fabricates `LiveTurnState.Idle` from `!turnOpen` or unsettled Redis.
 * - Gates every outbound frame behind live primary RR RO [AgentStateObservationScope.reverifyOutbound],
 *   independently enforcing `AgentAction.ListAgents` on [AgentStateFrame.ChildrenChanged].
 */
internal class AgentStateObservationReader(
    private val database: PostgresDatabase,
    private val turnStore: RedisTurnStoreHandle,
    private val recoveryGate: CloudTurnRecoveryGate,
    val config: AgentStateObservationReaderConfig = AgentStateObservationReaderConfig(),
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
) {
    /**
     * Reads the opening target-matched [AgentStateFrame.Snapshot] for a brand-new A72 connection
     * (`caller`, `targetAgentId`). Never returns [AgentStateSnapshotReadResult.TargetDeleted].
     */
    suspend fun establishSnapshot(
        caller: UserContext,
        targetAgentId: AgentId,
    ): AgentStateSnapshotReadResult = readVerifiedSnapshot(
        mode = TargetReadMode.Establish(caller = caller, targetAgentId = targetAgentId),
        previousGeneration = null,
        previousConfirmedLive = null,
    )

    /**
     * Reconnects an already-bound A72 stream (`caller`, `expectedTarget`), producing an authoritative
     * [AgentStateFrame.Snapshot] (`Merge` on same generation, `Replace` across Redis run-generation
     * change) or proven [AgentStateSnapshotReadResult.TargetDeleted].
     */
    suspend fun reconnectSnapshot(
        caller: UserContext,
        expectedTarget: AgentIdentity,
        previousGeneration: LiveObservationGeneration? = null,
        previousConfirmedLive: LiveTurnVersion? = null,
    ): AgentStateSnapshotReadResult = readVerifiedSnapshot(
        mode = TargetReadMode.Bound(caller = caller, expectedTarget = expectedTarget),
        previousGeneration = previousGeneration,
        previousConfirmedLive = previousConfirmedLive,
    )

    /** Refreshes an already-established [binding] into a fresh authoritative [AgentStateFrame.Snapshot]. */
    suspend fun refreshSnapshot(
        binding: AgentStateObservationBinding,
        previousGeneration: LiveObservationGeneration? = null,
        previousConfirmedLive: LiveTurnVersion? = null,
    ): AgentStateSnapshotReadResult = reconnectSnapshot(
        caller = binding.caller,
        expectedTarget = binding.target,
        previousGeneration = previousGeneration,
        previousConfirmedLive = previousConfirmedLive,
    )

    /**
     * Reads an incremental A72 update against an established [binding], [previousGeneration], and
     * [previousProjection]. Returns [AgentStateDeltaReadResult.Updated] (carrying only changed
     * `D`/`L` planes), [AgentStateDeltaReadResult.ReplacementSnapshot] (`LiveBaselineMode.Replace`)
     * when the Redis run generation changed, [AgentStateDeltaReadResult.Unchanged] when neither
     * plane advanced, [AgentStateDeltaReadResult.TargetDeleted] on proven physical deletion, or
     * fail-closed [Closed]/[Unavailable].
     */
    suspend fun readDelta(
        binding: AgentStateObservationBinding,
        previousGeneration: LiveObservationGeneration,
        previousProjection: AgentProjection,
    ): AgentStateDeltaReadResult {
        require(previousProjection.identity == binding.target) {
            "previousProjection.identity (${previousProjection.identity}) must match binding.target (${binding.target})."
        }
        val resolved = resolveTargetState(
            mode = TargetReadMode.Bound(caller = binding.caller, expectedTarget = binding.target),
            previousGeneration = previousGeneration,
            previousConfirmedLive = previousProjection.live.version,
        )
        val state = when (resolved) {
            is TargetResolveOutcome.Closed -> return AgentStateDeltaReadResult.Closed(resolved.reason)
            is TargetResolveOutcome.TargetDeleted -> return AgentStateDeltaReadResult.TargetDeleted(
                target = resolved.target,
                frame = AgentStateFrame.Deleted(resolved.target),
            )
            is TargetResolveOutcome.Unavailable -> return AgentStateDeltaReadResult.Unavailable(resolved.reason)
            is TargetResolveOutcome.Ready -> resolved
        }

        if (state.liveBaselineMode == LiveBaselineMode.Replace) {
            val built = buildAgentStateSnapshotFrame(
                target = state.binding.target,
                durable = state.observed.durable,
                live = IdentifiedLiveTurnState(identity = state.binding.target, state = state.liveState),
                liveBaselineMode = LiveBaselineMode.Replace,
            )
            val snapshotFrame = when (built) {
                is AgentStateFrameBuildResult.Rejected ->
                    return AgentStateDeltaReadResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
                is AgentStateFrameBuildResult.Accepted -> built.frame
            }
            return when (val postCheck = postRedisReverifyForBoundRead(state.binding, state.generation)) {
                is PostRedisCheckOutcome.Closed -> AgentStateDeltaReadResult.Closed(postCheck.reason)
                is PostRedisCheckOutcome.TargetDeleted -> AgentStateDeltaReadResult.TargetDeleted(
                    target = postCheck.target,
                    frame = AgentStateFrame.Deleted(postCheck.target),
                )
                is PostRedisCheckOutcome.Unavailable -> AgentStateDeltaReadResult.Unavailable(postCheck.reason)
                is PostRedisCheckOutcome.Ready -> AgentStateDeltaReadResult.ReplacementSnapshot(
                    binding = postCheck.binding,
                    generation = state.generation,
                    frame = snapshotFrame,
                    observedAtMs = state.observedAtMs,
                    outboundGuard = BoundAgentStateOutboundGuard(this, postCheck.binding),
                )
            }
        }

        val incomingComposed = composeAgentProjection(
            durable = state.observed.durable,
            live = IdentifiedLiveTurnState(identity = state.binding.target, state = state.liveState),
        )
        val incomingProjection = when (incomingComposed) {
            is AgentProjectionMergeResult.Rejected ->
                return AgentStateDeltaReadResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            is AgentProjectionMergeResult.Accepted -> incomingComposed.projection
        }
        val merged = when (val mergeResult = previousProjection.merge(incomingProjection)) {
            is AgentProjectionMergeResult.Rejected ->
                return AgentStateDeltaReadResult.Unavailable(
                    AgentStateUnavailableReason.LiveEvidenceUnsettled(
                        agentId = state.binding.targetAgentId,
                        detail = "Same-generation target merge rejected (${mergeResult.rejection}); baseline rebuild required.",
                    ),
                )
            is AgentProjectionMergeResult.Accepted -> mergeResult.projection
        }

        val durableToSend = if (merged.durable != previousProjection.durable) merged.durable else null
        val liveToSend = if (merged.live != previousProjection.live) {
            IdentifiedLiveTurnState(identity = state.binding.target, state = merged.live)
        } else {
            null
        }

        val postCheck = postRedisReverifyForBoundRead(state.binding, state.generation)
        val verifiedBinding = when (postCheck) {
            is PostRedisCheckOutcome.Closed -> return AgentStateDeltaReadResult.Closed(postCheck.reason)
            is PostRedisCheckOutcome.TargetDeleted -> return AgentStateDeltaReadResult.TargetDeleted(
                target = postCheck.target,
                frame = AgentStateFrame.Deleted(postCheck.target),
            )
            is PostRedisCheckOutcome.Unavailable -> return AgentStateDeltaReadResult.Unavailable(postCheck.reason)
            is PostRedisCheckOutcome.Ready -> postCheck.binding
        }

        if (durableToSend == null && liveToSend == null) {
            return AgentStateDeltaReadResult.Unchanged(
                binding = verifiedBinding,
                generation = state.generation,
                observedAtMs = state.observedAtMs,
            )
        }

        val builtUpdate = buildAgentStateUpdatedFrame(
            target = verifiedBinding.target,
            durable = durableToSend,
            live = liveToSend,
        )
        val updateFrame = when (builtUpdate) {
            is AgentStateFrameBuildResult.Rejected ->
                return AgentStateDeltaReadResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            is AgentStateFrameBuildResult.Accepted -> builtUpdate.frame
        }
        return AgentStateDeltaReadResult.Updated(
            binding = verifiedBinding,
            generation = state.generation,
            frame = updateFrame,
            projection = merged,
            observedAtMs = state.observedAtMs,
            outboundGuard = BoundAgentStateOutboundGuard(this, verifiedBinding),
        )
    }

    /**
     * Live primary RR RO pre-outbound authorization barrier for any [AgentStateFrame] queued on an
     * established A72 stream (§4.5).
     *
     * - Verifies exact frame-to-[binding] identity co-location before touching PostgreSQL.
     * - Independently requires `AgentAction.ListAgents` when [frame] is [AgentStateFrame.ChildrenChanged].
     * - For [AgentStateFrame.Deleted], authorizes emission ONLY when PG proves physical deletion
     *   under intact caller + active non-deleting owner + `Observe` + `agents_access` RLS visibility;
     *   rejects bogus `Deleted` frames if the target row still exists.
     */
    suspend fun reverifyForOutboundFrame(
        binding: AgentStateObservationBinding,
        frame: AgentStateFrame,
    ): AgentStateOutboundAuthorization {
        currentCoroutineContext().ensureActive()
        if (!frameMatchesObservationBinding(binding, frame)) {
            return AgentStateOutboundAuthorization.Revoked(AgentStateObservationCloseReason.ScopeDataCorrupted)
        }
        val requireListAgents = frame is AgentStateFrame.ChildrenChanged
        val reverified = AgentStateObservationScope.reverifyOutbound(
            database = database,
            expected = binding,
            requireChildrenChangeAuthority = requireListAgents,
            dispatcher = dispatcher,
        )
        return when (reverified) {
            is AgentStateObservationResult.Closed -> AgentStateOutboundAuthorization.Revoked(reverified.reason)
            is AgentStateObservationResult.Ready -> {
                if (frame is AgentStateFrame.Deleted) {
                    AgentStateOutboundAuthorization.Revoked(AgentStateObservationCloseReason.ScopeDataCorrupted)
                } else {
                    AgentStateOutboundAuthorization.Authorized(reverified.binding)
                }
            }
            is AgentStateObservationResult.TargetDeleted -> {
                if (reverified.target != binding.target) {
                    AgentStateOutboundAuthorization.Revoked(AgentStateObservationCloseReason.ScopeDataCorrupted)
                } else if (frame is AgentStateFrame.Deleted) {
                    AgentStateOutboundAuthorization.Authorized(binding)
                } else {
                    AgentStateOutboundAuthorization.TargetDeleted(
                        target = reverified.target,
                        deletedFrame = AgentStateFrame.Deleted(reverified.target),
                    )
                }
            }
        }
    }

    /**
     * Emits [frame] strictly behind [reverifyForOutboundFrame]; revokes or drops stale frames
     * without invoking [emit] if authority, owner liveness, or target existence changed (§4.5).
     */
    suspend fun <R> deliverFrameIfAuthorized(
        binding: AgentStateObservationBinding,
        frame: AgentStateFrame,
        emit: suspend (AgentStateFrame) -> R,
    ): AgentStateOutboundDelivery<R> = when (val auth = reverifyForOutboundFrame(binding, frame)) {
        is AgentStateOutboundAuthorization.Authorized -> AgentStateOutboundDelivery.Delivered(emit(frame))
        is AgentStateOutboundAuthorization.TargetDeleted -> AgentStateOutboundDelivery.TargetDeleted(
            target = auth.target,
            deletedFrame = auth.deletedFrame,
        )
        is AgentStateOutboundAuthorization.Revoked -> AgentStateOutboundDelivery.Revoked(auth.reason)
    }

    /**
     * Emits [AgentStateFrame.ChildrenChanged] for `binding.targetAgentId` ONLY if live primary RR RO
     * re-verification confirms BOTH `Observe` AND independent `AgentAction.ListAgents` (§4.5).
     */
    suspend fun <R> deliverChildrenChangedIfAuthorized(
        binding: AgentStateObservationBinding,
        emit: suspend (AgentStateFrame.ChildrenChanged) -> R,
    ): AgentStateOutboundDelivery<R> {
        val frame = AgentStateFrame.ChildrenChanged(parentAgentId = binding.targetAgentId)
        return when (val auth = reverifyForOutboundFrame(binding, frame)) {
            is AgentStateOutboundAuthorization.Authorized -> AgentStateOutboundDelivery.Delivered(emit(frame))
            is AgentStateOutboundAuthorization.TargetDeleted -> AgentStateOutboundDelivery.TargetDeleted(
                target = auth.target,
                deletedFrame = auth.deletedFrame,
            )
            is AgentStateOutboundAuthorization.Revoked -> AgentStateOutboundDelivery.Revoked(auth.reason)
        }
    }

    private suspend fun readVerifiedSnapshot(
        mode: TargetReadMode,
        previousGeneration: LiveObservationGeneration?,
        previousConfirmedLive: LiveTurnVersion?,
    ): AgentStateSnapshotReadResult {
        val resolved = resolveTargetState(
            mode = mode,
            previousGeneration = previousGeneration,
            previousConfirmedLive = previousConfirmedLive,
        )
        val state = when (resolved) {
            is TargetResolveOutcome.Closed -> return AgentStateSnapshotReadResult.Closed(resolved.reason)
            is TargetResolveOutcome.TargetDeleted -> return when (mode) {
                is TargetReadMode.Establish ->
                    AgentStateSnapshotReadResult.Closed(AgentStateObservationCloseReason.TargetNotFoundOrUnavailable)
                is TargetReadMode.Bound -> AgentStateSnapshotReadResult.TargetDeleted(
                    target = resolved.target,
                    frame = AgentStateFrame.Deleted(resolved.target),
                )
            }
            is TargetResolveOutcome.Unavailable -> return AgentStateSnapshotReadResult.Unavailable(resolved.reason)
            is TargetResolveOutcome.Ready -> resolved
        }

        val built = buildAgentStateSnapshotFrame(
            target = state.binding.target,
            durable = state.observed.durable,
            live = IdentifiedLiveTurnState(identity = state.binding.target, state = state.liveState),
            liveBaselineMode = state.liveBaselineMode,
        )
        val snapshotFrame = when (built) {
            is AgentStateFrameBuildResult.Rejected ->
                return AgentStateSnapshotReadResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            is AgentStateFrameBuildResult.Accepted -> built.frame
        }

        // Validate first-frame contract legality before post-Redis re-verification and return (§4.3).
        when (
            evaluateAgentStateFirstFrame(
                binding = state.binding.toWireTargetBinding(),
                input = AgentStateWireInput.Frame(snapshotFrame),
            )
        ) {
            is AgentStateHandshakeDecision.Rejected ->
                return AgentStateSnapshotReadResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            is AgentStateHandshakeDecision.Established -> Unit
        }

        val postCheck = postRedisReverifyForBoundRead(state.binding, state.generation)
        val verifiedBinding = when (postCheck) {
            is PostRedisCheckOutcome.Closed -> return AgentStateSnapshotReadResult.Closed(postCheck.reason)
            is PostRedisCheckOutcome.TargetDeleted -> return when (mode) {
                // Initial open had no established binding yet: never emit Deleted as first frame.
                is TargetReadMode.Establish ->
                    AgentStateSnapshotReadResult.Closed(AgentStateObservationCloseReason.TargetNotFoundOrUnavailable)
                is TargetReadMode.Bound -> AgentStateSnapshotReadResult.TargetDeleted(
                    target = postCheck.target,
                    frame = AgentStateFrame.Deleted(postCheck.target),
                )
            }
            is PostRedisCheckOutcome.Unavailable -> return AgentStateSnapshotReadResult.Unavailable(postCheck.reason)
            is PostRedisCheckOutcome.Ready -> postCheck.binding
        }

        return AgentStateSnapshotReadResult.Ready(
            binding = verifiedBinding,
            generation = state.generation,
            snapshot = snapshotFrame,
            observedAtMs = state.observedAtMs,
            outboundGuard = BoundAgentStateOutboundGuard(this, verifiedBinding),
        )
    }

    private suspend fun resolveTargetState(
        mode: TargetReadMode,
        previousGeneration: LiveObservationGeneration?,
        previousConfirmedLive: LiveTurnVersion?,
    ): TargetResolveOutcome {
        currentCoroutineContext().ensureActive()
        var pinnedGeneration: LiveObservationGeneration? = null
        var lastUnsettledDetail = "Live observation did not settle within ${config.maxReconcilePasses} passes."
        var lastTargetAgentId: AgentId = when (mode) {
            is TargetReadMode.Establish -> mode.targetAgentId
            is TargetReadMode.Bound -> mode.expectedTarget.agentId
        }

        for (pass in 1..config.maxReconcilePasses) {
            currentCoroutineContext().ensureActive()
            // Phase A: Authorized primary RR RO target narrow read (PG connection released before Redis).
            val pgResult = when (mode) {
                is TargetReadMode.Establish -> AgentStateObservationScope.establish(
                    database = database,
                    caller = mode.caller,
                    targetAgentId = mode.targetAgentId,
                    dispatcher = dispatcher,
                )
                is TargetReadMode.Bound -> AgentStateObservationScope.reconnect(
                    database = database,
                    caller = mode.caller,
                    expectedTarget = mode.expectedTarget,
                    dispatcher = dispatcher,
                )
            }
            val (binding, observed) = when (pgResult) {
                is AgentStateObservationResult.Closed -> return TargetResolveOutcome.Closed(pgResult.reason)
                is AgentStateObservationResult.TargetDeleted -> return TargetResolveOutcome.TargetDeleted(pgResult.target)
                is AgentStateObservationResult.Ready -> pgResult.binding to pgResult.value
            }
            lastTargetAgentId = binding.targetAgentId

            // Phase B: PG released. Verify active Redis run generation before reading target live state.
            val activeGeneration = recoveryGate.currentObservationGenerationOrNull()
                ?: return TargetResolveOutcome.Unavailable(
                    AgentStateUnavailableReason.GateNotReady(recoveryGate.state.value),
                )
            val priorPinned = pinnedGeneration
            if (priorPinned == null) {
                pinnedGeneration = activeGeneration
            } else if (activeGeneration != priorPinned) {
                return TargetResolveOutcome.Unavailable(
                    AgentStateUnavailableReason.RunGenerationChanged(
                        expectedRunId = priorPinned.runId,
                        observedRunId = activeGeneration.runId,
                    ),
                )
            }
            verifyRedisRunGenerationContinuous(activeGeneration)?.let { unavailable ->
                return TargetResolveOutcome.Unavailable(unavailable)
            }

            val liveBaselineMode = if (previousGeneration != null && previousGeneration != activeGeneration) {
                LiveBaselineMode.Replace
            } else {
                LiveBaselineMode.Merge
            }
            val effectivePreviousConfirmed = if (liveBaselineMode == LiveBaselineMode.Merge) {
                previousConfirmedLive
            } else {
                null
            }

            val liveSnapshot = try {
                turnStore.inspectLiveTurnObservation(binding.targetAgentId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is TurnStoreException || failure is IllegalStateException) {
                    recoveryGate.reportDisconnect()
                }
                return TargetResolveOutcome.Unavailable(
                    AgentStateUnavailableReason.RedisObservationFailed(
                        "inspectLiveTurnObservation(${binding.targetAgentId}) failed: " +
                            "${failure.message ?: failure::class.simpleName}",
                    ),
                )
            }

            val companionCheck = liveSnapshot.companionCheck
            if (companionCheck is LiveTurnCompanionCheck.Corrupted) {
                recoveryGate.reportCompanionCorruption(companionCheck.reason, binding.targetAgentId)
                return TargetResolveOutcome.Unavailable(
                    AgentStateUnavailableReason.LiveCompanionCorrupted(
                        reason = companionCheck.reason,
                        agentId = binding.targetAgentId,
                    ),
                )
            }

            val liveStep = resolveTargetLiveState(
                agentId = binding.targetAgentId,
                pg = observed.committedTurn,
                snapshot = liveSnapshot,
                previousConfirmed = effectivePreviousConfirmed,
            )
            val resolvedLive = when (liveStep) {
                is TargetLiveStep.Resolved -> liveStep.state
                is TargetLiveStep.Corrupted -> {
                    recoveryGate.reportCompanionCorruption(liveStep.reason, binding.targetAgentId)
                    return TargetResolveOutcome.Unavailable(
                        AgentStateUnavailableReason.LiveCompanionCorrupted(
                            reason = liveStep.reason,
                            agentId = binding.targetAgentId,
                        ),
                    )
                }
                is TargetLiveStep.RecoveryRequired -> return TargetResolveOutcome.Unavailable(
                    AgentStateUnavailableReason.PendingCancellingHandoffRecoveryRequired(
                        agentId = binding.targetAgentId,
                        turnClock = liveStep.turnClock,
                    ),
                )
                is TargetLiveStep.RedisFailed -> return TargetResolveOutcome.Unavailable(
                    AgentStateUnavailableReason.RedisObservationFailed(liveStep.detail),
                )
                is TargetLiveStep.Unsettled -> {
                    lastUnsettledDetail = liveStep.detail
                    if (pass < config.maxReconcilePasses) {
                        continue
                    }
                    return TargetResolveOutcome.Unavailable(
                        AgentStateUnavailableReason.LiveEvidenceUnsettled(
                            agentId = binding.targetAgentId,
                            detail = lastUnsettledDetail,
                        ),
                    )
                }
            }

            // Confirm Redis run-generation continuity after targeted observation and conditional confirmation.
            verifyRedisRunGenerationContinuous(activeGeneration)?.let { unavailable ->
                return TargetResolveOutcome.Unavailable(unavailable)
            }

            return TargetResolveOutcome.Ready(
                binding = binding,
                observed = observed,
                generation = activeGeneration,
                liveBaselineMode = liveBaselineMode,
                liveState = resolvedLive,
                observedAtMs = liveSnapshot.observedAtMs,
            )
        }

        return TargetResolveOutcome.Unavailable(
            AgentStateUnavailableReason.LiveEvidenceUnsettled(
                agentId = lastTargetAgentId,
                detail = lastUnsettledDetail,
            ),
        )
    }

    private suspend fun resolveTargetLiveState(
        agentId: AgentId,
        pg: CommittedPgTurn,
        snapshot: LiveTurnObservationSnapshot,
        previousConfirmed: LiveTurnVersion?,
    ): TargetLiveStep = when (val resolution = snapshot.resolveWith(pg, previousConfirmed = previousConfirmed)) {
        is LiveTurnResolution.Corrupted -> TargetLiveStep.Corrupted(resolution.reason)
        is LiveTurnResolution.RecoveryRequired -> TargetLiveStep.RecoveryRequired(resolution.turnClock)
        is LiveTurnResolution.ConfirmIssuedRequired -> {
            // Conditional standalone confirmation ONLY when PG proved turnClock and companion holds p:k.
            val confirmed = try {
                turnStore.confirmLiveTurnIssued(
                    agentId = agentId,
                    pg = pg,
                    previousConfirmed = previousConfirmed,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is TurnStoreException || failure is IllegalStateException) {
                    recoveryGate.reportDisconnect()
                }
                return TargetLiveStep.RedisFailed(
                    "confirmLiveTurnIssued($agentId) failed: ${failure.message ?: failure::class.simpleName}",
                )
            }
            when (confirmed) {
                is LiveTurnConfirmResult.Confirmed -> TargetLiveStep.Resolved(confirmed.liveState)
                is LiveTurnConfirmResult.AlreadyIssued -> TargetLiveStep.Resolved(confirmed.liveState)
                is LiveTurnConfirmResult.Corrupted -> TargetLiveStep.Corrupted(confirmed.reason)
                LiveTurnConfirmResult.NotFound,
                is LiveTurnConfirmResult.Rejected,
                -> TargetLiveStep.Unsettled(
                    "Standalone issuance confirmation for $agentId did not confirm (${confirmed::class.simpleName}).",
                )
            }
        }
        is LiveTurnResolution.Resolved -> when (val state = resolution.state) {
            is LiveTurnState.Active -> TargetLiveStep.Resolved(state)
            is LiveTurnState.Idle -> {
                if (!pg.turnOpen && !pg.cancellingHandoffPending && snapshot.isCleanlyAbsentForRecovery()) {
                    TargetLiveStep.Resolved(LiveTurnState.Idle(pg.turnClock))
                } else {
                    TargetLiveStep.Unsettled(
                        "Target $agentId not cleanly terminal (turnOpen=${pg.turnOpen}, " +
                            "cancellingHandoffPending=${pg.cancellingHandoffPending}, " +
                            "redisAbsent=${snapshot.isCleanlyAbsentForRecovery()}).",
                    )
                }
            }
        }
        LiveTurnResolution.RefreshPgRequired -> TargetLiveStep.Unsettled(
            "Redis issued turn for $agentId is ahead of PG committedTurnClock=${pg.turnClock}.",
        )
        LiveTurnResolution.FallbackRequired -> TargetLiveStep.Unsettled(
            "PG turn_status<>'parked' for $agentId lacked matching live turn in Redis.",
        )
        is LiveTurnResolution.ProvisionalPending -> TargetLiveStep.Unsettled(
            "Target $agentId holds uncommitted provisional turn p:${resolution.turnClock.value}.",
        )
    }

    private suspend fun verifyRedisRunGenerationContinuous(
        expected: LiveObservationGeneration,
    ): AgentStateUnavailableReason? {
        val currentGeneration = recoveryGate.currentObservationGenerationOrNull()
            ?: return AgentStateUnavailableReason.GateNotReady(recoveryGate.state.value)
        if (currentGeneration != expected) {
            return AgentStateUnavailableReason.RunGenerationChanged(
                expectedRunId = expected.runId,
                observedRunId = currentGeneration.runId,
            )
        }
        val observedRunId = try {
            turnStore.readServerRunId()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            recoveryGate.reportDisconnect()
            return AgentStateUnavailableReason.RedisObservationFailed(
                "readServerRunId failed: ${failure.message ?: failure::class.simpleName}",
            )
        }
        if (observedRunId != expected.runId) {
            try {
                recoveryGate.probeRunGeneration()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                recoveryGate.reportDisconnect()
            }
            return AgentStateUnavailableReason.RunGenerationChanged(
                expectedRunId = expected.runId,
                observedRunId = observedRunId,
            )
        }
        if (!recoveryGate.isObservationGenerationValid(expected)) {
            return AgentStateUnavailableReason.GateNotReady(recoveryGate.state.value)
        }
        return null
    }

    private suspend fun postRedisReverifyForBoundRead(
        binding: AgentStateObservationBinding,
        generation: LiveObservationGeneration,
    ): PostRedisCheckOutcome {
        val reverified = AgentStateObservationScope.reverifyOutbound(
            database = database,
            expected = binding,
            requireChildrenChangeAuthority = false,
            dispatcher = dispatcher,
        )
        return when (reverified) {
            is AgentStateObservationResult.Closed -> PostRedisCheckOutcome.Closed(reverified.reason)
            is AgentStateObservationResult.TargetDeleted -> PostRedisCheckOutcome.TargetDeleted(reverified.target)
            is AgentStateObservationResult.Ready -> {
                if (!recoveryGate.isObservationGenerationValid(generation)) {
                    PostRedisCheckOutcome.Unavailable(
                        AgentStateUnavailableReason.GateNotReady(recoveryGate.state.value),
                    )
                } else {
                    PostRedisCheckOutcome.Ready(reverified.binding)
                }
            }
        }
    }
}

private class BoundAgentStateOutboundGuard(
    private val reader: AgentStateObservationReader,
    override val binding: AgentStateObservationBinding,
) : AgentStateOutboundGuard {
    override suspend fun reverifyForFrame(
        frame: AgentStateFrame,
    ): AgentStateOutboundAuthorization = reader.reverifyForOutboundFrame(binding, frame)

    override suspend fun <R> emitIfAuthorized(
        frame: AgentStateFrame,
        emit: suspend (AgentStateFrame) -> R,
    ): AgentStateOutboundDelivery<R> = reader.deliverFrameIfAuthorized(binding, frame, emit)

    override suspend fun <R> emitChildrenChangedIfAuthorized(
        emit: suspend (AgentStateFrame.ChildrenChanged) -> R,
    ): AgentStateOutboundDelivery<R> = reader.deliverChildrenChangedIfAuthorized(binding, emit)
}

private sealed interface TargetReadMode {
    data class Establish(
        val caller: UserContext,
        val targetAgentId: AgentId,
    ) : TargetReadMode

    data class Bound(
        val caller: UserContext,
        val expectedTarget: AgentIdentity,
    ) : TargetReadMode
}

private sealed interface TargetResolveOutcome {
    data class Ready(
        val binding: AgentStateObservationBinding,
        val observed: AgentStateObservedTarget,
        val generation: LiveObservationGeneration,
        val liveBaselineMode: LiveBaselineMode,
        val liveState: LiveTurnState,
        val observedAtMs: Long,
    ) : TargetResolveOutcome

    data class TargetDeleted(
        val target: AgentIdentity,
    ) : TargetResolveOutcome

    data class Closed(
        val reason: AgentStateObservationCloseReason,
    ) : TargetResolveOutcome

    data class Unavailable(
        val reason: AgentStateUnavailableReason,
    ) : TargetResolveOutcome
}

private sealed interface TargetLiveStep {
    data class Resolved(val state: LiveTurnState) : TargetLiveStep
    data class Corrupted(val reason: LiveTurnCompanionCorruption) : TargetLiveStep
    data class RecoveryRequired(val turnClock: TurnClock) : TargetLiveStep
    data class Unsettled(val detail: String) : TargetLiveStep
    data class RedisFailed(val detail: String) : TargetLiveStep
}

private sealed interface PostRedisCheckOutcome {
    data class Ready(val binding: AgentStateObservationBinding) : PostRedisCheckOutcome
    data class TargetDeleted(val target: AgentIdentity) : PostRedisCheckOutcome
    data class Closed(val reason: AgentStateObservationCloseReason) : PostRedisCheckOutcome
    data class Unavailable(val reason: AgentStateUnavailableReason) : PostRedisCheckOutcome
}

private fun frameMatchesObservationBinding(
    binding: AgentStateObservationBinding,
    frame: AgentStateFrame,
): Boolean = when (frame) {
    is AgentStateFrame.Snapshot -> frame.target == binding.target && frame.projection.identity == binding.target
    is AgentStateFrame.Updated -> frame.target == binding.target &&
        (frame.durable?.identity == null || frame.durable?.identity == binding.target)
    is AgentStateFrame.Deleted -> frame.target == binding.target
    is AgentStateFrame.ChildrenChanged -> frame.parentAgentId == binding.targetAgentId
}
