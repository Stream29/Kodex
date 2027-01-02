package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.app.sessioncatalog.contract.ObservationCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Lossless 1-to-1 field adapter from [OwnerReplayCursor] to [ObservationCursor] (§4.2–4.3). */
internal fun OwnerReplayCursor.toObservationCursor(): ObservationCursor =
    ObservationCursor(streamId = streamId, offset = offset)

/** Lossless 1-to-1 field adapter from [ObservationCursor] to [OwnerReplayCursor] (§4.2–4.3). */
internal fun ObservationCursor.toOwnerReplayCursor(): OwnerReplayCursor =
    OwnerReplayCursor(streamId = streamId, offset = offset)

/** Maps [OwnerReplayRejectReason] to [WorkspaceResumeRejectReason] without losing reject semantics. */
internal fun OwnerReplayRejectReason.toWorkspaceResumeRejectReason(): WorkspaceResumeRejectReason = when (this) {
    OwnerReplayRejectReason.InvalidCursorFormat -> WorkspaceResumeRejectReason.MalformedCursor
    OwnerReplayRejectReason.FutureCursor -> WorkspaceResumeRejectReason.FutureCursor
}

/**
 * Adapts one pre-encoded [CanonicalWorkspaceReplayEntry] into a [WorkspaceDownstreamBatch] using
 * strictly its exact real [CanonicalWorkspaceReplayEntry.encodedBytes] (no fixed estimation).
 * Returns `null` if [encodedBytes] is out of `Int` positive bounds or cursors are not contiguous.
 */
internal fun <A, F> CanonicalWorkspaceReplayEntry<A, F>.toDownstreamBatchOrNull():
    WorkspaceDownstreamBatch<CanonicalWorkspaceReplayEntry<A, F>>? {
    if (encodedBytes <= 0L || encodedBytes > Int.MAX_VALUE.toLong()) return null
    val prev = previousCursor.toObservationCursor()
    val cur = cursor.toObservationCursor()
    if (!cur.isImmediateSuccessorOf(prev)) return null
    return WorkspaceDownstreamBatch(
        previousCursor = prev,
        cursor = cur,
        payload = this,
        encodedBytes = encodedBytes.toInt(),
    )
}

/**
 * Non-blockingly offers one pre-encoded [CanonicalWorkspaceReplayEntry] to a single downstream
 * subscriber, checking exact actual encoded bytes against `budget.maxBytes` without truncation
 * and revoking ONLY this slow/discontinuous downstream on violation (§4.2).
 */
internal fun <A, F> WorkspaceDownstream<CanonicalWorkspaceReplayEntry<A, F>>.offerCanonicalEntry(
    entry: CanonicalWorkspaceReplayEntry<A, F>,
): WorkspaceDownstreamOfferResult {
    if (entry.encodedBytes > budget.maxBytes.toLong()) {
        val reason = WorkspaceDownstreamRevocationReason.ByteLimitExceeded(
            maxBytes = budget.maxBytes,
            currentBytes = snapshot().queuedBytes,
            attemptedBatchBytes = entry.encodedBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
        revokeContinuity(reason)
        return WorkspaceDownstreamOfferResult.ContinuityRevoked(reason)
    }
    val batch = entry.toDownstreamBatchOrNull() ?: run {
        val reason = WorkspaceDownstreamRevocationReason.OffsetDiscontinuity(
            expectedPrevious = entry.previousCursor.toObservationCursor(),
            actualPrevious = entry.cursor.toObservationCursor(),
        )
        revokeContinuity(reason)
        return WorkspaceDownstreamOfferResult.ContinuityRevoked(reason)
    }
    return offer(batch)
}

/** Authoritative baseline source handed to [WorkspaceBaselinePlanner] without entering any replay ring (§4.2). */
internal sealed interface WorkspaceBaselineSource {
    val owner: ProjectionOwner

    data class FromInitialBaseline(
        val baseline: JointInitialBaseline<*>,
        val liveBaselineMode: LiveBaselineMode = baseline.generation.baselineMode,
    ) : WorkspaceBaselineSource {
        override val owner: ProjectionOwner
            get() = baseline.owner
    }

    data class FromOwnerSnapshot(
        val snapshot: JointOwnerSnapshot,
        val liveBaselineMode: LiveBaselineMode? = null,
    ) : WorkspaceBaselineSource {
        override val owner: ProjectionOwner
            get() = snapshot.owner
    }
}

/** Reason an upstream owner observer cannot currently serve a baseline or resume cut (§4.3). */
internal sealed interface WorkspaceUpstreamUnavailableReason {
    data object NoActiveBaseline : WorkspaceUpstreamUnavailableReason
    data class OwnerResyncPending(val reason: ProjectionResyncReason) : WorkspaceUpstreamUnavailableReason
    data object UpstreamClosed : WorkspaceUpstreamUnavailableReason
}

/**
 * Co-located cut captured from the upstream owner observer STRICTLY AFTER this subscriber's
 * [WorkspaceDownstream] buffer was attached (§4.3: "先接上游缓冲，再取基线和回放切点").
 */
internal sealed interface WorkspaceUpstreamCut<out A, out F> {
    /** Fresh subscribe: build and emit `SnapshotBegin -> SnapshotChunk* -> SnapshotEnd -> Ready(baseCursor, false)`. */
    data class FreshBaseline(
        val source: WorkspaceBaselineSource,
        val snapshotId: String,
        val baseCursor: OwnerReplayCursor,
    ) : WorkspaceUpstreamCut<Nothing, Nothing>

    /**
     * Continuous resume: emit strictly `Ready(resumePlan.requestedCursor, true)` (never confirming
     * `tailCursor` early), replay `resumePlan.entries` in exact order, then switch seamlessly to
     * buffered live deltas strictly after `resumePlan.tailCursor` (§4.3).
     */
    data class Resume<out A, out F>(
        val resumePlan: OwnerReplayResumePlan.Resumed<A, F>,
    ) : WorkspaceUpstreamCut<A, F>

    /**
     * Requested cursor requires rebuild (evicted, stream rotated, generation replaced, or resync):
     * emit `Resync(rebuildPlan.resyncReason) -> SnapshotBegin -> SnapshotChunk* -> SnapshotEnd -> Ready(baseCursor, false)`.
     */
    data class RebuildWithResync(
        val rebuildPlan: OwnerReplayResumePlan.RebuildRequired,
        val source: WorkspaceBaselineSource,
        val snapshotId: String,
        val baseCursor: OwnerReplayCursor,
    ) : WorkspaceUpstreamCut<Nothing, Nothing>

    /** Malformed cursor, future cursor ahead of tail, or resume without a valid baseline (§4.3). */
    data class RejectRequest(
        val reason: WorkspaceResumeRejectReason,
    ) : WorkspaceUpstreamCut<Nothing, Nothing>

    /** Upstream owner observer currently cannot provide a confirmed baseline cut. */
    data class Unavailable(
        val reason: WorkspaceUpstreamUnavailableReason,
    ) : WorkspaceUpstreamCut<Nothing, Nothing>
}

/**
 * Narrow upstream port implemented by an owner observer (or root assembly) for a single subscriber
 * lifecycle (§4.2–4.3, U12).
 *
 * [WorkspaceSubscriberDelivery] guarantees [registerDownstream] succeeds before [captureCut] is ever
 * invoked, and invokes the returned detach callback at most once by object identity on exit/close.
 */
internal interface WorkspaceSubscriberUpstream<A, F> {
    /** Registers [downstream] into live fanout first and returns an idempotent exact-identity detach callback. */
    fun registerDownstream(
        downstream: WorkspaceDownstream<CanonicalWorkspaceReplayEntry<A, F>>,
    ): () -> Unit

    /** Captures the co-located baseline or replay cut strictly after [registerDownstream] succeeded. */
    suspend fun captureCut(requestedCursor: OwnerReplayCursor?): WorkspaceUpstreamCut<A, F>
}

/** Ordered outbound frame delivered sequentially to one subscriber transport sink (§4.3). */
internal sealed interface WorkspaceOutboundFrame<out E, out A, out F> {
    /** Encoded baseline or handshake control frame (`Resync`, `SnapshotBegin`, `SnapshotChunk`, `SnapshotEnd`, `Ready`). */
    data class Baseline<out E>(
        val encodedFrame: WorkspaceEncodedBaselineFrame<E>,
    ) : WorkspaceOutboundFrame<E, Nothing, Nothing>

    /** Contiguous pre-encoded canonical replay or live delta entry. */
    data class Delta<out A, out F>(
        val entry: CanonicalWorkspaceReplayEntry<A, F>,
    ) : WorkspaceOutboundFrame<Nothing, A, F>

    /** Terminal continuity revocation notice for THIS subscriber only (never affects other subscribers). */
    data class ContinuityRevoked(
        val reason: WorkspaceDownstreamRevocationReason,
        val lastDeliveredCursor: ObservationCursor?,
    ) : WorkspaceOutboundFrame<Nothing, Nothing, Nothing>
}

/** Narrow per-subscriber outbound sink consumed sequentially on the delivery coroutine. */
internal fun interface WorkspaceOutboundFrameSink<in E, in A, in F> {
    suspend fun emit(frame: WorkspaceOutboundFrame<E, A, F>)
}

/** Terminal outcome of one [WorkspaceSubscriberDelivery] run (§4.2–4.3). */
internal sealed interface WorkspaceSubscriberDeliveryOutcome {
    /** Request was rejected prior to committing any first business frame (no HTTP 200). */
    data class RejectedRequest(
        val reason: WorkspaceResumeRejectReason,
    ) : WorkspaceSubscriberDeliveryOutcome

    /** Upstream had no valid baseline available prior to committing any first business frame. */
    data class UpstreamUnavailable(
        val reason: WorkspaceUpstreamUnavailableReason,
    ) : WorkspaceSubscriberDeliveryOutcome

    /** Baseline or Ready frame planning/budget check rejected prior to committing any frame. */
    data class BaselineRejected(
        val reason: WorkspaceBaselineRejection,
    ) : WorkspaceSubscriberDeliveryOutcome

    /** Downstream continuity broke or overflowed while capturing cut before any frame was sent. */
    data class ContinuityRevokedBeforeReady(
        val reason: WorkspaceDownstreamRevocationReason,
    ) : WorkspaceSubscriberDeliveryOutcome

    /** Continuity was revoked after handshake started; terminal `ContinuityRevoked` frame was delivered. */
    data class ContinuityRevoked(
        val reason: WorkspaceDownstreamRevocationReason,
        val lastDeliveredCursor: ObservationCursor?,
    ) : WorkspaceSubscriberDeliveryOutcome

    /** Fail-closed handshake or stream continuity invariant violation. */
    data class ProtocolViolation(
        val violation: WorkspaceHandshakeViolation,
        val hasCommittedFirstBusinessFrame: Boolean,
    ) : WorkspaceSubscriberDeliveryOutcome

    /** Delivery stopped cleanly via explicit [WorkspaceSubscriberDelivery.revoke] / [WorkspaceSubscriberDelivery.close]. */
    data class Closed(
        val lastDeliveredCursor: ObservationCursor?,
        val hasCommittedFirstBusinessFrame: Boolean,
    ) : WorkspaceSubscriberDeliveryOutcome
}

/**
 * Single-subscriber handshake, replay, and live-delta delivery coordinator (§4.2–4.3, U12).
 *
 * Connects [WorkspaceDownstream], [WorkspaceBaselinePlanner], [WorkspaceHandshakeSequence],
 * [OwnerReplayResumePlan], and pre-encoded [CanonicalWorkspaceReplayEntry]s with:
 * - Strict attach-before-cut handoff (`registerDownstream` before `captureCut`).
 * - Exact §4.3 frame order (`[Resync?] -> SnapshotBegin -> SnapshotChunk* -> SnapshotEnd -> Ready(false) -> Delta*`
 *   or `Ready(requestedCursor, true) -> replay entries -> live Delta*` confirming strictly `requestedCursor`).
 * - Zero gap and zero duplication across replay and concurrent live arrivals via `commitCut(tailCursor)`
 *   (or `commitCut(baseCursor)` for fresh/rebuild baselines).
 * - Real encoded byte budget enforcement on every baseline, replay, and live frame; baseline frames
 *   never enter the shared replay ring.
 * - Isolated per-subscriber slow-consumer revocation and exact object-identity (`===`) Job capture,
 *   cancellation propagation, self-wait avoidance, and once-only upstream detach.
 */
internal class WorkspaceSubscriberDelivery<A, E, F>(
    val owner: ProjectionOwner,
    private val upstream: WorkspaceSubscriberUpstream<A, F>,
    private val baselineEncoder: WorkspaceBaselineFrameEncoder<E>,
    downstreamBudget: WorkspaceDownstreamBudget = WorkspaceDownstreamBudget(),
    private val baselineBudget: WorkspaceBaselineChunkBudget = WorkspaceBaselineChunkBudget(
        maxDownstreamQueueBytes = minOf(downstreamBudget.maxBytes, BusinessBudget.S.responseBytes),
        maxChunkEncodedBytes = minOf(
            minOf(downstreamBudget.maxBytes, BusinessBudget.S.responseBytes),
            DefaultWorkspaceBaselineMaxChunkEncodedBytes,
        ),
    ),
) : CoroutineCloseable {
    private val downstream: WorkspaceDownstream<CanonicalWorkspaceReplayEntry<A, F>> =
        WorkspaceDownstream(budget = downstreamBudget)

    private val stateLock: Any = Any()
    private var deliveryJob: Job? = null
    private var pendingJoinJob: Job? = null
    private var closed: Boolean = false
    private var committedFirstBusinessFrame: Boolean = false
    private var lastDeliveredCursor: ObservationCursor? = null

    /** True strictly after the first valid business frame has been emitted (HTTP 200 & keepalive gate, §4.3). */
    val hasCommittedFirstBusinessFrame: Boolean
        get() = synchronized(stateLock) { committedFirstBusinessFrame }

    /** Keepalive is forbidden before the first valid business frame is emitted (§4.3). */
    val canEmitKeepalive: Boolean
        get() = hasCommittedFirstBusinessFrame

    val confirmedCursor: ObservationCursor?
        get() = synchronized(stateLock) { lastDeliveredCursor }

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed } || downstream.isClosed

    fun downstreamSnapshot(): WorkspaceDownstreamSnapshot = downstream.snapshot()

    /**
     * Runs the complete single-subscriber lifecycle (attach -> cut -> handshake/replay -> live) on
     * the caller's cancellable coroutine, registering its [Job] by identity (`===`) for clean stop.
     */
    suspend fun run(
        requestedCursor: OwnerReplayCursor?,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
    ): WorkspaceSubscriberDeliveryOutcome {
        currentCoroutineContext().ensureActive()
        val myJob = currentCoroutineContext().job
        synchronized(stateLock) {
            check(!closed) { "Cannot run a closed WorkspaceSubscriberDelivery." }
            check(deliveryJob == null) { "WorkspaceSubscriberDelivery already has an active delivery Job." }
            deliveryJob = myJob
        }
        return try {
            withContext(DeliverySessionContext(session = this)) {
                executeDelivery(requestedCursor, sink)
            }
        } finally {
            finishDeliveryJob(myJob)
        }
    }

    /**
     * Launches the single cancellable delivery coroutine on [scope], capturing the created [Job]
     * prior to starting so [revoke] / [close] always releases the exact original [Job] by identity.
     */
    fun start(
        scope: CoroutineScope,
        requestedCursor: OwnerReplayCursor?,
        name: String = "workspace-subscriber-delivery-${owner.ownerUserId.value}",
        sink: WorkspaceOutboundFrameSink<E, A, F>,
        onComplete: ((WorkspaceSubscriberDeliveryOutcome) -> Unit)? = null,
    ): Job {
        lateinit var launched: Job
        synchronized(stateLock) {
            check(!closed) { "Cannot start a closed WorkspaceSubscriberDelivery." }
            check(deliveryJob == null) { "WorkspaceSubscriberDelivery already has an active delivery Job." }
            launched = scope.launch(
                context = CoroutineName(name) + DeliverySessionContext(session = this),
                start = CoroutineStart.LAZY,
            ) {
                val outcome = try {
                    executeDelivery(requestedCursor, sink)
                } finally {
                    finishDeliveryJob(launched)
                }
                onComplete?.invoke(outcome)
            }
            deliveryJob = launched
        }
        launched.invokeOnCompletion {
            finishDeliveryJob(launched)
        }
        launched.start()
        return launched
    }

    /**
     * Non-blockingly stops this delivery session: marks closed, captures and cancels the original
     * delivery [Job], and revokes/detaches [downstream] once. Idempotent.
     */
    fun revoke(): Boolean {
        val capturedJob: Job?
        synchronized(stateLock) {
            if (closed) return false
            closed = true
            capturedJob = deliveryJob
            pendingJoinJob = capturedJob
        }
        downstream.revoke()
        capturedJob?.cancel()
        return true
    }

    /**
     * Stops this delivery session, detaches upstream, cancels the captured original delivery [Job],
     * and awaits completion without self-deadlock while preserving cancellation propagation.
     */
    override suspend fun close() {
        revoke()
        val jobToJoin = synchronized(stateLock) { pendingJoinJob }
        if (jobToJoin != null) {
            val isSelf = currentCoroutineContext()[DeliverySessionContext]?.session === this ||
                currentCoroutineContext()[Job] === jobToJoin
            try {
                if (!isSelf) {
                    jobToJoin.join()
                }
            } finally {
                synchronized(stateLock) {
                    if (pendingJoinJob === jobToJoin) {
                        pendingJoinJob = null
                    }
                    if (deliveryJob === jobToJoin) {
                        deliveryJob = null
                    }
                }
            }
        }
        downstream.close()
    }

    private suspend fun executeDelivery(
        requestedCursor: OwnerReplayCursor?,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
    ): WorkspaceSubscriberDeliveryOutcome {
        val prepared = downstream.attachAndCaptureCut(
            registerUpstream = upstream::registerDownstream,
            captureCut = { handoff ->
                val cut = upstream.captureCut(requestedCursor)
                prepareCut(requestedCursor, cut, handoff)
            },
        )
        return when (prepared) {
            is PreparedDelivery.Terminate -> {
                downstream.revoke()
                prepared.outcome
            }

            is PreparedDelivery.Baseline -> deliverBaselineThenLive(prepared, sink)

            is PreparedDelivery.Resume -> deliverResumeThenLive(prepared, sink)
        }
    }

    private fun prepareCut(
        requestedCursor: OwnerReplayCursor?,
        cut: WorkspaceUpstreamCut<A, F>,
        handoff: WorkspaceDownstreamCutHandoff<CanonicalWorkspaceReplayEntry<A, F>>,
    ): PreparedDelivery<A, E, F> = when (cut) {
        is WorkspaceUpstreamCut.RejectRequest -> {
            downstream.revoke()
            PreparedDelivery.Terminate(WorkspaceSubscriberDeliveryOutcome.RejectedRequest(cut.reason))
        }

        is WorkspaceUpstreamCut.Unavailable -> {
            downstream.revoke()
            PreparedDelivery.Terminate(WorkspaceSubscriberDeliveryOutcome.UpstreamUnavailable(cut.reason))
        }

        is WorkspaceUpstreamCut.FreshBaseline -> prepareBaselineDelivery(
            source = cut.source,
            snapshotId = cut.snapshotId,
            baseCursor = cut.baseCursor,
            precedingResyncReason = null,
            handoff = handoff,
        )

        is WorkspaceUpstreamCut.RebuildWithResync -> prepareBaselineDelivery(
            source = cut.source,
            snapshotId = cut.snapshotId,
            baseCursor = cut.baseCursor,
            precedingResyncReason = cut.rebuildPlan.resyncReason,
            handoff = handoff,
        )

        is WorkspaceUpstreamCut.Resume -> prepareResumeDelivery(
            requestedCursor = requestedCursor,
            resumePlan = cut.resumePlan,
            handoff = handoff,
        )
    }

    private fun prepareBaselineDelivery(
        source: WorkspaceBaselineSource,
        snapshotId: String,
        baseCursor: OwnerReplayCursor,
        precedingResyncReason: ProjectionResyncReason?,
        handoff: WorkspaceDownstreamCutHandoff<CanonicalWorkspaceReplayEntry<A, F>>,
    ): PreparedDelivery<A, E, F> {
        if (source.owner != owner) {
            downstream.revoke()
            return PreparedDelivery.Terminate(
                WorkspaceSubscriberDeliveryOutcome.ProtocolViolation(
                    violation = WorkspaceHandshakeViolation.OwnerMismatch(
                        expectedOwner = owner,
                        actualOwner = source.owner,
                    ),
                    hasCommittedFirstBusinessFrame = false,
                ),
            )
        }
        val buildResult = when (source) {
            is WorkspaceBaselineSource.FromInitialBaseline -> WorkspaceBaselinePlanner.buildFromInitialBaseline(
                baseline = source.baseline,
                snapshotId = snapshotId,
                baseCursor = baseCursor,
                encoder = baselineEncoder,
                liveBaselineMode = source.liveBaselineMode,
                precedingResyncReason = precedingResyncReason,
                budget = baselineBudget,
            )

            is WorkspaceBaselineSource.FromOwnerSnapshot -> WorkspaceBaselinePlanner.buildFromOwnerSnapshot(
                snapshot = source.snapshot,
                snapshotId = snapshotId,
                baseCursor = baseCursor,
                encoder = baselineEncoder,
                liveBaselineMode = source.liveBaselineMode,
                precedingResyncReason = precedingResyncReason,
                budget = baselineBudget,
            )
        }
        val plan = when (buildResult) {
            is WorkspaceBaselineBuildResult.Rejected -> {
                downstream.revoke()
                return PreparedDelivery.Terminate(
                    WorkspaceSubscriberDeliveryOutcome.BaselineRejected(buildResult.reason),
                )
            }

            is WorkspaceBaselineBuildResult.Built -> buildResult.plan
        }
        check(plan.excludedFromReplayRing) {
            "WorkspaceBaselinePlan must never be inserted into the shared replay ring."
        }
        return when (val committed = handoff.commitCut(plan.baseCursor.toObservationCursor())) {
            is WorkspaceDownstreamCutCommitResult.Established -> PreparedDelivery.Baseline(
                plan = plan,
                expectPrecedingResync = precedingResyncReason != null,
            )

            is WorkspaceDownstreamCutCommitResult.ContinuityRevoked -> {
                downstream.revoke()
                PreparedDelivery.Terminate(
                    WorkspaceSubscriberDeliveryOutcome.ContinuityRevokedBeforeReady(committed.reason),
                )
            }

            WorkspaceDownstreamCutCommitResult.Closed -> PreparedDelivery.Terminate(
                WorkspaceSubscriberDeliveryOutcome.Closed(
                    lastDeliveredCursor = null,
                    hasCommittedFirstBusinessFrame = false,
                ),
            )
        }
    }

    private fun prepareResumeDelivery(
        requestedCursor: OwnerReplayCursor?,
        resumePlan: OwnerReplayResumePlan.Resumed<A, F>,
        handoff: WorkspaceDownstreamCutHandoff<CanonicalWorkspaceReplayEntry<A, F>>,
    ): PreparedDelivery<A, E, F> {
        if (requestedCursor != null && requestedCursor != resumePlan.requestedCursor) {
            downstream.revoke()
            return PreparedDelivery.Terminate(
                WorkspaceSubscriberDeliveryOutcome.ProtocolViolation(
                    violation = WorkspaceHandshakeViolation.ReadyCursorMismatch(
                        expectedCursor = requestedCursor,
                        actualCursor = resumePlan.requestedCursor,
                    ),
                    hasCommittedFirstBusinessFrame = false,
                ),
            )
        }
        val replayViolation = validateReplayEntries(resumePlan)
        if (replayViolation != null) {
            downstream.revoke()
            return PreparedDelivery.Terminate(replayViolation)
        }
        val decision = WorkspaceHandshakeDecision.ResumeFromRequestedCursor(
            requestCursor = resumePlan.requestedCursor,
            tailCursor = resumePlan.tailCursor,
        )
        val readyFrame = when (
            val encodedReady = WorkspaceBaselinePlanner.encodeResumeReady(
                owner = owner,
                decision = decision,
                encoder = baselineEncoder,
                budget = baselineBudget,
            )
        ) {
            is WorkspaceResumeReadyResult.Rejected -> {
                downstream.revoke()
                return PreparedDelivery.Terminate(
                    WorkspaceSubscriberDeliveryOutcome.BaselineRejected(encodedReady.reason),
                )
            }

            is WorkspaceResumeReadyResult.Ready -> encodedReady.frame
        }
        // Commit strictly at tailCursor so already-replayed entries (<= tailCursor) are pruned
        // without duplication while live deltas starting at tailCursor + 1 stay strictly contiguous.
        return when (val committed = handoff.commitCut(resumePlan.tailCursor.toObservationCursor())) {
            is WorkspaceDownstreamCutCommitResult.Established -> PreparedDelivery.Resume(
                readyFrame = readyFrame,
                resumePlan = resumePlan,
            )

            is WorkspaceDownstreamCutCommitResult.ContinuityRevoked -> {
                downstream.revoke()
                PreparedDelivery.Terminate(
                    WorkspaceSubscriberDeliveryOutcome.ContinuityRevokedBeforeReady(committed.reason),
                )
            }

            WorkspaceDownstreamCutCommitResult.Closed -> PreparedDelivery.Terminate(
                WorkspaceSubscriberDeliveryOutcome.Closed(
                    lastDeliveredCursor = null,
                    hasCommittedFirstBusinessFrame = false,
                ),
            )
        }
    }

    private fun validateReplayEntries(
        resumePlan: OwnerReplayResumePlan.Resumed<A, F>,
    ): WorkspaceSubscriberDeliveryOutcome? {
        val maxReplayBytes = baselineBudget.maxFrameEncodedBytes.toLong()
        var expectedPrevious = resumePlan.requestedCursor
        for (entry in resumePlan.entries) {
            if (entry.owner != owner) {
                return WorkspaceSubscriberDeliveryOutcome.ProtocolViolation(
                    violation = WorkspaceHandshakeViolation.OwnerMismatch(
                        expectedOwner = owner,
                        actualOwner = entry.owner,
                    ),
                    hasCommittedFirstBusinessFrame = false,
                )
            }
            if (entry.previousCursor != expectedPrevious ||
                entry.cursor.streamId != expectedPrevious.streamId ||
                expectedPrevious.offset == Long.MAX_VALUE ||
                entry.cursor.offset != expectedPrevious.offset + 1L
            ) {
                return WorkspaceSubscriberDeliveryOutcome.ProtocolViolation(
                    violation = WorkspaceHandshakeViolation.DiscontinuousDeltaCursor(
                        expectedPreviousCursor = expectedPrevious,
                        actualPreviousCursor = entry.previousCursor,
                        actualCursor = entry.cursor,
                    ),
                    hasCommittedFirstBusinessFrame = false,
                )
            }
            if (entry.encodedBytes <= 0L || entry.encodedBytes > maxReplayBytes) {
                return WorkspaceSubscriberDeliveryOutcome.ContinuityRevokedBeforeReady(
                    WorkspaceDownstreamRevocationReason.ByteLimitExceeded(
                        maxBytes = baselineBudget.maxFrameEncodedBytes,
                        currentBytes = 0,
                        attemptedBatchBytes = entry.encodedBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    ),
                )
            }
            expectedPrevious = entry.cursor
        }
        if (expectedPrevious != resumePlan.tailCursor) {
            return WorkspaceSubscriberDeliveryOutcome.ProtocolViolation(
                violation = WorkspaceHandshakeViolation.DiscontinuousDeltaCursor(
                    expectedPreviousCursor = expectedPrevious,
                    actualPreviousCursor = resumePlan.tailCursor,
                    actualCursor = resumePlan.tailCursor,
                ),
                hasCommittedFirstBusinessFrame = false,
            )
        }
        return null
    }

    private suspend fun deliverBaselineThenLive(
        prepared: PreparedDelivery.Baseline<E>,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
    ): WorkspaceSubscriberDeliveryOutcome {
        val verifier = WorkspaceHandshakeSequence.forBaseline(
            owner = owner,
            expectPrecedingResync = prepared.expectPrecedingResync,
            maxActiveEntries = baselineBudget.maxActiveEntries,
        )
        for (encodedFrame in prepared.plan.orderedFrames()) {
            currentCoroutineContext().ensureActive()
            when (val step = verifier.acceptBaselineFrame(encodedFrame.frame)) {
                WorkspaceHandshakeStepResult.Accepted -> Unit
                is WorkspaceHandshakeStepResult.Rejected -> {
                    downstream.revoke()
                    return WorkspaceSubscriberDeliveryOutcome.ProtocolViolation(
                        violation = step.violation,
                        hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
                    )
                }
            }
            sink.emit(WorkspaceOutboundFrame.Baseline(encodedFrame))
            recordEmittedProgress(verifier)
        }
        return streamLiveDeltas(verifier, sink)
    }

    private suspend fun deliverResumeThenLive(
        prepared: PreparedDelivery.Resume<A, E, F>,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
    ): WorkspaceSubscriberDeliveryOutcome {
        val verifier = WorkspaceHandshakeSequence.forResume(
            owner = owner,
            expectedRequestCursor = prepared.resumePlan.requestedCursor,
            maxActiveEntries = baselineBudget.maxActiveEntries,
        )
        currentCoroutineContext().ensureActive()
        when (val readyStep = verifier.acceptBaselineFrame(prepared.readyFrame.frame)) {
            WorkspaceHandshakeStepResult.Accepted -> Unit
            is WorkspaceHandshakeStepResult.Rejected -> {
                downstream.revoke()
                return WorkspaceSubscriberDeliveryOutcome.ProtocolViolation(
                    violation = readyStep.violation,
                    hasCommittedFirstBusinessFrame = false,
                )
            }
        }
        sink.emit(WorkspaceOutboundFrame.Baseline(prepared.readyFrame))
        recordEmittedProgress(verifier)

        for (entry in prepared.resumePlan.entries) {
            currentCoroutineContext().ensureActive()
            when (val step = verifier.acceptDelta(entry.owner, entry.previousCursor, entry.cursor)) {
                WorkspaceHandshakeStepResult.Accepted -> Unit
                is WorkspaceHandshakeStepResult.Rejected -> {
                    downstream.revoke()
                    return WorkspaceSubscriberDeliveryOutcome.ProtocolViolation(
                        violation = step.violation,
                        hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
                    )
                }
            }
            sink.emit(WorkspaceOutboundFrame.Delta(entry))
            recordEmittedProgress(verifier)
        }
        return streamLiveDeltas(verifier, sink)
    }

    private suspend fun streamLiveDeltas(
        verifier: WorkspaceHandshakeSequence,
        sink: WorkspaceOutboundFrameSink<E, A, F>,
    ): WorkspaceSubscriberDeliveryOutcome {
        currentCoroutineContext().ensureActive()
        if (downstream.isClosed) {
            return WorkspaceSubscriberDeliveryOutcome.Closed(
                lastDeliveredCursor = confirmedCursor,
                hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
            )
        }
        var terminalOutcome: WorkspaceSubscriberDeliveryOutcome? = null
        try {
            downstream.runSender { frame ->
                when (frame) {
                    is WorkspaceDownstreamFrame.Batch -> {
                        val entry = frame.batch.payload
                        when (val step = verifier.acceptDelta(entry.owner, entry.previousCursor, entry.cursor)) {
                            WorkspaceHandshakeStepResult.Accepted -> Unit
                            is WorkspaceHandshakeStepResult.Rejected -> {
                                throw DeliveryProtocolViolationException(step.violation)
                            }
                        }
                        sink.emit(WorkspaceOutboundFrame.Delta(entry))
                        recordEmittedProgress(verifier)
                    }

                    is WorkspaceDownstreamFrame.ContinuityRevoked -> {
                        val lastCursor = confirmedCursor ?: frame.lastDeliveredCursor
                        sink.emit(
                            WorkspaceOutboundFrame.ContinuityRevoked(
                                reason = frame.reason,
                                lastDeliveredCursor = lastCursor,
                            ),
                        )
                        terminalOutcome = WorkspaceSubscriberDeliveryOutcome.ContinuityRevoked(
                            reason = frame.reason,
                            lastDeliveredCursor = lastCursor,
                        )
                    }
                }
            }
        } catch (violation: DeliveryProtocolViolationException) {
            return WorkspaceSubscriberDeliveryOutcome.ProtocolViolation(
                violation = violation.violation,
                hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
            )
        }
        return terminalOutcome ?: WorkspaceSubscriberDeliveryOutcome.Closed(
            lastDeliveredCursor = confirmedCursor,
            hasCommittedFirstBusinessFrame = hasCommittedFirstBusinessFrame,
        )
    }

    private fun recordEmittedProgress(verifier: WorkspaceHandshakeSequence) {
        val firstCommitted = verifier.hasCommittedFirstBusinessFrame
        val cursor = verifier.confirmedCursor?.toObservationCursor()
        synchronized(stateLock) {
            if (firstCommitted) {
                committedFirstBusinessFrame = true
            }
            if (cursor != null) {
                lastDeliveredCursor = cursor
            }
        }
    }

    private fun finishDeliveryJob(myJob: Job) {
        synchronized(stateLock) {
            if (deliveryJob === myJob) {
                deliveryJob = null
            }
            if (pendingJoinJob === myJob) {
                pendingJoinJob = null
            }
            closed = true
        }
        downstream.revoke()
    }

    private sealed interface PreparedDelivery<out A, out E, out F> {
        data class Terminate(
            val outcome: WorkspaceSubscriberDeliveryOutcome,
        ) : PreparedDelivery<Nothing, Nothing, Nothing>

        data class Baseline<out E>(
            val plan: WorkspaceBaselinePlan<E>,
            val expectPrecedingResync: Boolean,
        ) : PreparedDelivery<Nothing, E, Nothing>

        data class Resume<out A, out E, out F>(
            val readyFrame: WorkspaceEncodedBaselineFrame<E>,
            val resumePlan: OwnerReplayResumePlan.Resumed<A, F>,
        ) : PreparedDelivery<A, E, F>
    }

    private class DeliverySessionContext(
        val session: WorkspaceSubscriberDelivery<*, *, *>,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<DeliverySessionContext>
    }

    private class DeliveryProtocolViolationException(
        val violation: WorkspaceHandshakeViolation,
    ) : Exception()
}
