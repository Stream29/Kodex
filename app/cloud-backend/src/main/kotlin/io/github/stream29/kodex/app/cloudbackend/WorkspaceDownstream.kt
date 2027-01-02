package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.app.sessioncatalog.contract.ObservationCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Maximum queued batches per downstream subscriber (§4.2). */
internal const val DefaultWorkspaceDownstreamMaxBatches: Int = 64

/** Maximum queued actual encoded bytes per downstream subscriber (512 KiB, §4.2). */
internal const val DefaultWorkspaceDownstreamMaxBytes: Int = 512 * 1024

/** Dual bounded queue limits (batch count AND actual encoded bytes) for one [WorkspaceDownstream] (§4.2). */
internal data class WorkspaceDownstreamBudget(
    val maxBatches: Int = DefaultWorkspaceDownstreamMaxBatches,
    val maxBytes: Int = DefaultWorkspaceDownstreamMaxBytes,
) {
    init {
        require(maxBatches >= 1) {
            "WorkspaceDownstreamBudget.maxBatches must be >= 1 (got $maxBatches)."
        }
        require(maxBytes >= 1) {
            "WorkspaceDownstreamBudget.maxBytes must be >= 1 (got $maxBytes)."
        }
    }
}

/**
 * Mandatory exact-byte encoder port for payloads offered to [WorkspaceDownstream] (§4.2).
 *
 * Implementations must return the exact actual encoded byte size (`> 0`) produced by real payload
 * encoding — never a fixed constant estimate. Returning `<= 0` fails closed.
 */
internal fun interface WorkspaceDownstreamByteSizer<in T> {
    fun encodedByteSize(payload: T): Int
}

/**
 * One canonical sequenced batch offered to a single downstream subscriber with its exact actual
 * encoded byte size (`encodedBytes > 0`) and strict contiguous cursor transition
 * (`previousCursor -> cursor`, §4.2).
 */
internal data class WorkspaceDownstreamBatch<out T>(
    val previousCursor: ObservationCursor,
    val cursor: ObservationCursor,
    val payload: T,
    val encodedBytes: Int,
) {
    init {
        require(cursor.isImmediateSuccessorOf(previousCursor)) {
            "WorkspaceDownstreamBatch cursor ($cursor) must immediately succeed previousCursor ($previousCursor)."
        }
        require(encodedBytes > 0) {
            "WorkspaceDownstreamBatch.encodedBytes must be positive actual encoded bytes (got $encodedBytes)."
        }
    }
}

/** Deterministic reason why a single downstream's observation continuity was revoked (§3.5, §4.2, §4.3). */
internal sealed interface WorkspaceDownstreamRevocationReason {
    /** Enqueuing would exceed the downstream's batch count budget (default 64 batches, §4.2). */
    data class BatchLimitExceeded(
        val maxBatches: Int,
        val currentBatches: Int,
    ) : WorkspaceDownstreamRevocationReason

    /** Enqueuing would exceed the downstream's actual encoded byte budget (default 512 KiB, §4.2). */
    data class ByteLimitExceeded(
        val maxBytes: Int,
        val currentBytes: Int,
        val attemptedBatchBytes: Int,
    ) : WorkspaceDownstreamRevocationReason

    /** Upstream observation streamId rotated (e.g., Redis generation replacement or resync, §3.5, §4.2). */
    data class StreamRotated(
        val expectedStreamId: String,
        val actualStreamId: String,
    ) : WorkspaceDownstreamRevocationReason

    /** Offered or buffered batch broke strict offset contiguity; silent offset skipping is forbidden (§4.2, §4.3). */
    data class OffsetDiscontinuity(
        val expectedPrevious: ObservationCursor,
        val actualPrevious: ObservationCursor,
    ) : WorkspaceDownstreamRevocationReason

    /** Upstream observer explicitly revoked continuity for resync (e.g., replay unavailable / delta budget, §4.2). */
    data class ExplicitResync(
        val reason: ProjectionResyncReason,
    ) : WorkspaceDownstreamRevocationReason
}

/** Frame delivered sequentially to one downstream consumer by [WorkspaceDownstream]. */
internal sealed interface WorkspaceDownstreamFrame<out T> {
    /** Contiguous sequenced payload batch ready for downstream delivery. */
    data class Batch<out T>(
        val batch: WorkspaceDownstreamBatch<T>,
    ) : WorkspaceDownstreamFrame<T>

    /**
     * Terminal continuity revocation notice for THIS downstream only; queued batches were cleared
     * without silent offset skipping and the downstream must rebuild from a fresh baseline (§4.2).
     */
    data class ContinuityRevoked(
        val reason: WorkspaceDownstreamRevocationReason,
        val lastDeliveredCursor: ObservationCursor?,
    ) : WorkspaceDownstreamFrame<Nothing>
}

/** Non-blocking result of offering one batch from an upstream publisher to a [WorkspaceDownstream]. */
internal sealed interface WorkspaceDownstreamOfferResult {
    data class Enqueued(
        val queuedBatches: Int,
        val queuedBytes: Int,
    ) : WorkspaceDownstreamOfferResult

    data object NotAttached : WorkspaceDownstreamOfferResult

    data class ContinuityRevoked(
        val reason: WorkspaceDownstreamRevocationReason,
    ) : WorkspaceDownstreamOfferResult

    data object Closed : WorkspaceDownstreamOfferResult
}

/** Result of committing a baseline/replay cut after upstream attachment (§4.3). */
internal sealed interface WorkspaceDownstreamCutCommitResult {
    data class Established(
        val cutCursor: ObservationCursor,
        val pendingBatches: Int,
        val pendingBytes: Int,
    ) : WorkspaceDownstreamCutCommitResult

    data class ContinuityRevoked(
        val reason: WorkspaceDownstreamRevocationReason,
    ) : WorkspaceDownstreamCutCommitResult

    data object Closed : WorkspaceDownstreamCutCommitResult
}

/** Read-only progress and queue snapshot for one [WorkspaceDownstream]. */
internal data class WorkspaceDownstreamSnapshot(
    val phase: WorkspaceDownstreamPhase,
    val cutCursor: ObservationCursor?,
    val lastEnqueuedCursor: ObservationCursor?,
    val lastDeliveredCursor: ObservationCursor?,
    val queuedBatches: Int,
    val queuedBytes: Int,
    val revocationReason: WorkspaceDownstreamRevocationReason?,
)

/** Lifecycle phase of a single [WorkspaceDownstream]. */
internal enum class WorkspaceDownstreamPhase {
    Created,
    Attaching,
    BufferingBeforeCut,
    Streaming,
    ContinuityRevoked,
    Closed,
}

/**
 * One-shot cut handoff token issued strictly AFTER a [WorkspaceDownstream] has been attached to its
 * upstream buffer (§4.3: "先接上游缓冲，再取基线和回放切点").
 *
 * Cannot be constructed externally; guarantees callers cannot commit a baseline/replay cut before
 * upstream buffering is active.
 */
internal class WorkspaceDownstreamCutHandoff<T> internal constructor(
    private val downstream: WorkspaceDownstream<T>,
    private val token: Any,
) {
    val isContinuityIntact: Boolean
        get() = downstream.isBufferingIntact(token)

    fun snapshot(): WorkspaceDownstreamSnapshot = downstream.snapshot()

    /**
     * Commits [cutCursor] as this downstream's baseline/replay cut, pruning already-covered buffered
     * batches (`offset <= cutCursor.offset` on the same stream), verifying strict contiguity for
     * every remaining buffered batch without silent offset skips, and enabling live delivery.
     */
    fun commitCut(cutCursor: ObservationCursor): WorkspaceDownstreamCutCommitResult =
        downstream.commitCut(token, cutCursor)

    /** Revokes this downstream's continuity explicitly before streaming begins. */
    fun revokeContinuity(reason: WorkspaceDownstreamRevocationReason) {
        downstream.revokeContinuity(reason)
    }
}

/**
 * Single-downstream bounded send queue and slow-consumer continuity revoker (§4.2, §4.3, U12).
 *
 * Invariants:
 * - Enforces dual limits on both queued batch count (`<= 64`) and exact actual encoded bytes
 *   (`<= 512 KiB`) supplied by real encoding (never fixed estimates).
 * - Upstream [offer] is strictly non-blocking and never suspends for a slow downstream; overflow or
 *   discontinuity revokes ONLY this downstream's continuity, frees queued memory immediately, and
 *   never silently skips offsets or disturbs upstream business work or other downstreams.
 * - Enforces attach-before-cut handoff: [WorkspaceDownstreamCutHandoff] is only created after
 *   upstream registration succeeds; buffered deltas never emit prior to [WorkspaceDownstreamCutHandoff.commitCut].
 * - Maintains independent per-downstream delivery progress ([WorkspaceDownstreamSnapshot.lastDeliveredCursor])
 *   and a single cancellable sender [Job] released strictly by object identity (`===`) on stop/close
 *   without self-deadlock, preserving coroutine cancellation propagation and releasing upstream
 *   registrations at most once without leaking resources.
 */
internal class WorkspaceDownstream<T>(
    val budget: WorkspaceDownstreamBudget = WorkspaceDownstreamBudget(),
) : CoroutineCloseable {
    private sealed interface State {
        data object Created : State
        data object Attaching : State
        data class BufferingBeforeCut(val handoffToken: Any) : State
        data object Streaming : State
        data class ContinuityRevoked(val reason: WorkspaceDownstreamRevocationReason) : State
        data object Closed : State
    }

    private val stateLock: Any = Any()
    private val queue: ArrayDeque<WorkspaceDownstreamBatch<T>> = ArrayDeque()
    private val wake: Channel<Unit> = Channel(Channel.CONFLATED)

    private var state: State = State.Created
    private var queuedBytes: Int = 0
    private var cutCursor: ObservationCursor? = null
    private var lastEnqueuedCursor: ObservationCursor? = null
    private var lastDeliveredCursor: ObservationCursor? = null
    private var pendingRevocationNotice: WorkspaceDownstreamRevocationReason? = null
    private var detachHandle: (() -> Unit)? = null
    private var senderJob: Job? = null
    private var pendingJoinJob: Job? = null

    val isClosed: Boolean
        get() = synchronized(stateLock) { state == State.Closed }

    fun snapshot(): WorkspaceDownstreamSnapshot = synchronized(stateLock) {
        val (phase, revocation) = when (val current = state) {
            State.Created -> WorkspaceDownstreamPhase.Created to null
            State.Attaching -> WorkspaceDownstreamPhase.Attaching to null
            is State.BufferingBeforeCut -> WorkspaceDownstreamPhase.BufferingBeforeCut to null
            State.Streaming -> WorkspaceDownstreamPhase.Streaming to null
            is State.ContinuityRevoked -> WorkspaceDownstreamPhase.ContinuityRevoked to current.reason
            State.Closed -> WorkspaceDownstreamPhase.Closed to null
        }
        WorkspaceDownstreamSnapshot(
            phase = phase,
            cutCursor = cutCursor,
            lastEnqueuedCursor = lastEnqueuedCursor,
            lastDeliveredCursor = lastDeliveredCursor,
            queuedBatches = queue.size,
            queuedBytes = queuedBytes,
            revocationReason = revocation,
        )
    }

    /**
     * Attaches this downstream to its upstream buffer via [registerUpstream] FIRST, returning a
     * one-shot [WorkspaceDownstreamCutHandoff] strictly after attachment succeeds (§4.3).
     *
     * [registerUpstream] executes outside [stateLock] to prevent lock-order inversions with the
     * upstream observer and must return an idempotent detach callback for exact-identity cleanup.
     *
     * @throws IllegalStateException if this downstream was already attached or closed.
     * @throws BackendStopping if this downstream was closed concurrently while attaching.
     */
    fun attach(
        registerUpstream: (WorkspaceDownstream<T>) -> () -> Unit,
    ): WorkspaceDownstreamCutHandoff<T> {
        val handoffToken = Any()
        synchronized(stateLock) {
            check(state == State.Created) {
                "WorkspaceDownstream can only attach once from Created state (current=$state)."
            }
            state = State.Attaching
        }
        val detach = try {
            registerUpstream(this)
        } catch (failure: Throwable) {
            synchronized(stateLock) {
                state = State.Closed
                queue.clear()
                queuedBytes = 0
                pendingRevocationNotice = null
            }
            wake.close()
            throw failure
        }
        val closedWhileAttaching = synchronized(stateLock) {
            when (state) {
                State.Attaching -> {
                    detachHandle = detach
                    state = State.BufferingBeforeCut(handoffToken)
                    false
                }
                is State.ContinuityRevoked -> {
                    detachHandle = detach
                    false
                }
                State.Closed -> true
                State.Created,
                is State.BufferingBeforeCut,
                State.Streaming,
                -> error("Unexpected WorkspaceDownstream state after attach: $state")
            }
        }
        if (closedWhileAttaching) {
            detach.invoke()
            throw BackendStopping()
        }
        return WorkspaceDownstreamCutHandoff(downstream = this, token = handoffToken)
    }

    /**
     * Scoped attach-before-cut handoff (§4.3): invokes [registerUpstream] FIRST, then executes
     * [captureCut] with the issued [WorkspaceDownstreamCutHandoff].
     *
     * On failure, cancellation, or returning without committing/revoking/closing the handoff,
     * detaches upstream and closes this downstream fail-closed while preserving cancellation
     * propagation.
     */
    suspend fun <R> attachAndCaptureCut(
        registerUpstream: (WorkspaceDownstream<T>) -> () -> Unit,
        captureCut: suspend (WorkspaceDownstreamCutHandoff<T>) -> R,
    ): R {
        currentCoroutineContext().ensureActive()
        val handoff = attach(registerUpstream)
        val outcome = try {
            captureCut(handoff)
        } catch (failure: Throwable) {
            revoke()
            throw failure
        }
        val stillUncommitted = synchronized(stateLock) {
            state is State.BufferingBeforeCut
        }
        if (stillUncommitted) {
            revoke()
            error("WorkspaceDownstream.attachAndCaptureCut completed without committing or revoking the cut.")
        }
        return outcome
    }

    /**
     * Non-blockingly offers one pre-sized batch from the upstream broadcaster to this downstream.
     *
     * Never suspends; enforces strict contiguity (no silent offset skips) and dual limits
     * (`<= maxBatches` AND `<= maxBytes`). Exceeding either limit or breaking continuity revokes
     * ONLY this downstream's continuity and frees its queue immediately.
     */
    fun offer(batch: WorkspaceDownstreamBatch<T>): WorkspaceDownstreamOfferResult {
        var shouldWake = false
        val result = synchronized(stateLock) {
            when (val current = state) {
                State.Created -> WorkspaceDownstreamOfferResult.NotAttached
                State.Closed -> WorkspaceDownstreamOfferResult.Closed
                is State.ContinuityRevoked -> WorkspaceDownstreamOfferResult.ContinuityRevoked(current.reason)
                State.Attaching,
                is State.BufferingBeforeCut,
                State.Streaming,
                -> {
                    val previous = lastEnqueuedCursor
                    if (previous != null) {
                        if (batch.cursor.streamId != previous.streamId) {
                            val reason = WorkspaceDownstreamRevocationReason.StreamRotated(
                                expectedStreamId = previous.streamId,
                                actualStreamId = batch.cursor.streamId,
                            )
                            shouldWake = revokeContinuityLocked(reason)
                            return@synchronized WorkspaceDownstreamOfferResult.ContinuityRevoked(reason)
                        }
                        if (batch.previousCursor != previous) {
                            val reason = WorkspaceDownstreamRevocationReason.OffsetDiscontinuity(
                                expectedPrevious = previous,
                                actualPrevious = batch.previousCursor,
                            )
                            shouldWake = revokeContinuityLocked(reason)
                            return@synchronized WorkspaceDownstreamOfferResult.ContinuityRevoked(reason)
                        }
                    }
                    val nextBatches = queue.size + 1
                    if (nextBatches > budget.maxBatches) {
                        val reason = WorkspaceDownstreamRevocationReason.BatchLimitExceeded(
                            maxBatches = budget.maxBatches,
                            currentBatches = queue.size,
                        )
                        shouldWake = revokeContinuityLocked(reason)
                        return@synchronized WorkspaceDownstreamOfferResult.ContinuityRevoked(reason)
                    }
                    val nextBytes = queuedBytes.toLong() + batch.encodedBytes.toLong()
                    if (nextBytes > budget.maxBytes.toLong()) {
                        val reason = WorkspaceDownstreamRevocationReason.ByteLimitExceeded(
                            maxBytes = budget.maxBytes,
                            currentBytes = queuedBytes,
                            attemptedBatchBytes = batch.encodedBytes,
                        )
                        shouldWake = revokeContinuityLocked(reason)
                        return@synchronized WorkspaceDownstreamOfferResult.ContinuityRevoked(reason)
                    }
                    queue.addLast(batch)
                    queuedBytes = nextBytes.toInt()
                    lastEnqueuedCursor = batch.cursor
                    shouldWake = current == State.Streaming
                    WorkspaceDownstreamOfferResult.Enqueued(
                        queuedBatches = queue.size,
                        queuedBytes = queuedBytes,
                    )
                }
            }
        }
        if (shouldWake) {
            wake.trySend(Unit)
        }
        return result
    }

    /**
     * Non-blockingly measures [payload]'s exact actual encoded byte size via mandatory [sizer]
     * (only while this downstream can still accept batches) and delegates to [offer].
     */
    fun offer(
        previousCursor: ObservationCursor,
        cursor: ObservationCursor,
        payload: T,
        sizer: WorkspaceDownstreamByteSizer<T>,
    ): WorkspaceDownstreamOfferResult {
        synchronized(stateLock) {
            when (val current = state) {
                State.Created -> return WorkspaceDownstreamOfferResult.NotAttached
                State.Closed -> return WorkspaceDownstreamOfferResult.Closed
                is State.ContinuityRevoked -> return WorkspaceDownstreamOfferResult.ContinuityRevoked(current.reason)
                State.Attaching,
                is State.BufferingBeforeCut,
                State.Streaming,
                -> Unit
            }
        }
        val encodedBytes = sizer.encodedByteSize(payload)
        require(encodedBytes > 0) {
            "WorkspaceDownstreamByteSizer must return positive actual encoded bytes (got $encodedBytes)."
        }
        return offer(
            WorkspaceDownstreamBatch(
                previousCursor = previousCursor,
                cursor = cursor,
                payload = payload,
                encodedBytes = encodedBytes,
            ),
        )
    }

    /**
     * Explicitly revokes ONLY this downstream's continuity (e.g., upstream stream rotation or
     * resync), clearing queued memory immediately and waking the sender to deliver one terminal
     * [WorkspaceDownstreamFrame.ContinuityRevoked] frame. Non-blocking and idempotent.
     */
    fun revokeContinuity(reason: WorkspaceDownstreamRevocationReason): Boolean {
        val shouldWake = synchronized(stateLock) {
            revokeContinuityLocked(reason)
        }
        if (shouldWake) {
            wake.trySend(Unit)
        }
        return shouldWake
    }

    /**
     * Launches the single cancellable sender coroutine on [scope] to drain frames via [deliver].
     *
     * Captures the created [Job] under [stateLock] prior to starting so [revoke] / [close] always
     * cancels and releases the exact original [Job] by object identity (`===`).
     *
     * @throws IllegalStateException if a sender is already active or this downstream is closed.
     */
    fun startSender(
        scope: CoroutineScope,
        name: String = "workspace-downstream-sender",
        deliver: suspend (WorkspaceDownstreamFrame<T>) -> Unit,
    ): Job {
        lateinit var launched: Job
        synchronized(stateLock) {
            check(state != State.Closed) {
                "Cannot start sender on a closed WorkspaceDownstream."
            }
            check(senderJob == null) {
                "WorkspaceDownstream already has an active sender Job."
            }
            launched = scope.launch(
                context = CoroutineName(name) + DownstreamSenderContext(downstream = this),
                start = CoroutineStart.LAZY,
            ) {
                runSenderLoop(launched, deliver)
            }
            senderJob = launched
        }
        launched.invokeOnCompletion {
            finishSenderAndDetach(launched)
        }
        launched.start()
        return launched
    }

    /**
     * Runs the cancellable sender loop directly on the calling coroutine, registering its [Job]
     * by identity (`===`) so external [revoke] / [close] cancels and joins it without self-deadlock.
     *
     * Preserves cancellation propagation and detaches upstream on normal exit, revocation, error,
     * or cancellation.
     *
     * @throws IllegalStateException if a sender is already active or this downstream is closed.
     */
    suspend fun runSender(
        deliver: suspend (WorkspaceDownstreamFrame<T>) -> Unit,
    ) {
        currentCoroutineContext().ensureActive()
        val myJob = currentCoroutineContext().job
        synchronized(stateLock) {
            check(state != State.Closed) {
                "Cannot run sender on a closed WorkspaceDownstream."
            }
            check(senderJob == null) {
                "WorkspaceDownstream already has an active sender Job."
            }
            senderJob = myJob
        }
        try {
            withContext(DownstreamSenderContext(downstream = this)) {
                runSenderLoop(myJob, deliver)
            }
        } finally {
            finishSenderAndDetach(myJob)
        }
    }

    /**
     * Non-blockingly stops this downstream: transitions to `Closed`, clears queued memory, closes
     * the wake channel, captures and cancels the original sender [Job], and detaches upstream
     * strictly once outside [stateLock]. Idempotent.
     */
    fun revoke(): Boolean {
        val capturedJob: Job?
        val capturedDetach: (() -> Unit)?
        synchronized(stateLock) {
            if (state == State.Closed) return false
            state = State.Closed
            queue.clear()
            queuedBytes = 0
            pendingRevocationNotice = null
            capturedJob = senderJob
            capturedDetach = detachHandle
            detachHandle = null
            pendingJoinJob = capturedJob
        }
        wake.close()
        capturedJob?.cancel()
        capturedDetach?.invoke()
        return true
    }

    /**
     * Stops this downstream, detaches upstream once, cancels the captured original sender [Job],
     * and awaits its completion without self-deadlock while preserving cancellation propagation.
     */
    override suspend fun close() {
        revoke()
        val jobToJoin = synchronized(stateLock) { pendingJoinJob } ?: return
        val isSelf = currentCoroutineContext()[DownstreamSenderContext]?.downstream === this ||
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
                if (senderJob === jobToJoin) {
                    senderJob = null
                }
            }
        }
    }

    internal fun isBufferingIntact(token: Any): Boolean = synchronized(stateLock) {
        val current = state
        current is State.BufferingBeforeCut && current.handoffToken === token
    }

    internal fun commitCut(
        token: Any,
        targetCut: ObservationCursor,
    ): WorkspaceDownstreamCutCommitResult {
        var shouldWake = false
        val result = synchronized(stateLock) {
            when (val current = state) {
                State.Closed -> WorkspaceDownstreamCutCommitResult.Closed
                is State.ContinuityRevoked -> {
                    shouldWake = pendingRevocationNotice != null
                    WorkspaceDownstreamCutCommitResult.ContinuityRevoked(current.reason)
                }
                is State.BufferingBeforeCut -> {
                    check(current.handoffToken === token) {
                        "Stale WorkspaceDownstreamCutHandoff token cannot commit cut."
                    }
                    while (queue.isNotEmpty()) {
                        val head = queue.first()
                        if (head.cursor.streamId != targetCut.streamId) {
                            val reason = WorkspaceDownstreamRevocationReason.StreamRotated(
                                expectedStreamId = targetCut.streamId,
                                actualStreamId = head.cursor.streamId,
                            )
                            shouldWake = revokeContinuityLocked(reason)
                            return@synchronized WorkspaceDownstreamCutCommitResult.ContinuityRevoked(reason)
                        }
                        if (head.cursor.offset <= targetCut.offset) {
                            queue.removeFirst()
                            queuedBytes -= head.encodedBytes
                        } else {
                            break
                        }
                    }
                    var expectedPrevious = targetCut
                    for (batch in queue) {
                        if (batch.cursor.streamId != targetCut.streamId) {
                            val reason = WorkspaceDownstreamRevocationReason.StreamRotated(
                                expectedStreamId = targetCut.streamId,
                                actualStreamId = batch.cursor.streamId,
                            )
                            shouldWake = revokeContinuityLocked(reason)
                            return@synchronized WorkspaceDownstreamCutCommitResult.ContinuityRevoked(reason)
                        }
                        if (batch.previousCursor != expectedPrevious) {
                            val reason = WorkspaceDownstreamRevocationReason.OffsetDiscontinuity(
                                expectedPrevious = expectedPrevious,
                                actualPrevious = batch.previousCursor,
                            )
                            shouldWake = revokeContinuityLocked(reason)
                            return@synchronized WorkspaceDownstreamCutCommitResult.ContinuityRevoked(reason)
                        }
                        expectedPrevious = batch.cursor
                    }
                    cutCursor = targetCut
                    lastDeliveredCursor = targetCut
                    lastEnqueuedCursor = expectedPrevious
                    state = State.Streaming
                    shouldWake = queue.isNotEmpty()
                    WorkspaceDownstreamCutCommitResult.Established(
                        cutCursor = targetCut,
                        pendingBatches = queue.size,
                        pendingBytes = queuedBytes,
                    )
                }
                State.Created,
                State.Attaching,
                State.Streaming,
                -> error("WorkspaceDownstream cannot commit cut in state $current.")
            }
        }
        if (shouldWake) {
            wake.trySend(Unit)
        }
        return result
    }

    private suspend fun runSenderLoop(
        myJob: Job,
        deliver: suspend (WorkspaceDownstreamFrame<T>) -> Unit,
    ) {
        try {
            while (currentCoroutineContext().isActive) {
                when (val step = pollNextForSenderLocked()) {
                    SenderStep.Wait -> {
                        val signal = wake.receiveCatching()
                        if (signal.isClosed) return
                    }
                    is SenderStep.DeliverBatch -> {
                        deliver(WorkspaceDownstreamFrame.Batch(step.batch))
                        synchronized(stateLock) {
                            val previous = lastDeliveredCursor
                            if (previous == null ||
                                (previous.streamId == step.batch.cursor.streamId && step.batch.cursor.offset > previous.offset)
                            ) {
                                lastDeliveredCursor = step.batch.cursor
                            }
                        }
                    }
                    is SenderStep.DeliverRevoked -> {
                        deliver(
                            WorkspaceDownstreamFrame.ContinuityRevoked(
                                reason = step.reason,
                                lastDeliveredCursor = step.lastDeliveredCursor,
                            ),
                        )
                        return
                    }
                    SenderStep.Stop -> return
                }
            }
        } finally {
            finishSenderAndDetach(myJob)
        }
    }

    private fun pollNextForSenderLocked(): SenderStep<T> = synchronized(stateLock) {
        when (state) {
            State.Closed -> SenderStep.Stop
            State.Created,
            State.Attaching,
            is State.BufferingBeforeCut,
            -> SenderStep.Wait
            is State.ContinuityRevoked -> {
                val notice = pendingRevocationNotice
                if (notice != null) {
                    pendingRevocationNotice = null
                    SenderStep.DeliverRevoked(
                        reason = notice,
                        lastDeliveredCursor = lastDeliveredCursor,
                    )
                } else {
                    SenderStep.Stop
                }
            }
            State.Streaming -> {
                if (queue.isEmpty()) {
                    SenderStep.Wait
                } else {
                    val batch = queue.removeFirst()
                    queuedBytes -= batch.encodedBytes
                    SenderStep.DeliverBatch(batch)
                }
            }
        }
    }

    private fun revokeContinuityLocked(reason: WorkspaceDownstreamRevocationReason): Boolean = when (state) {
        State.Created,
        State.Closed,
        is State.ContinuityRevoked,
        -> false
        State.Attaching,
        is State.BufferingBeforeCut,
        State.Streaming,
        -> {
            queue.clear()
            queuedBytes = 0
            pendingRevocationNotice = reason
            state = State.ContinuityRevoked(reason)
            true
        }
    }

    private fun finishSenderAndDetach(myJob: Job) {
        val capturedDetach: (() -> Unit)?
        synchronized(stateLock) {
            if (senderJob === myJob) {
                senderJob = null
            }
            if (pendingJoinJob === myJob) {
                pendingJoinJob = null
            }
            state = State.Closed
            queue.clear()
            queuedBytes = 0
            pendingRevocationNotice = null
            capturedDetach = detachHandle
            detachHandle = null
        }
        wake.close()
        capturedDetach?.invoke()
    }

    private sealed interface SenderStep<out T> {
        data object Wait : SenderStep<Nothing>
        data object Stop : SenderStep<Nothing>
        data class DeliverBatch<out T>(val batch: WorkspaceDownstreamBatch<T>) : SenderStep<T>
        data class DeliverRevoked(
            val reason: WorkspaceDownstreamRevocationReason,
            val lastDeliveredCursor: ObservationCursor?,
        ) : SenderStep<Nothing>
    }

    private class DownstreamSenderContext(
        val downstream: WorkspaceDownstream<*>,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<DownstreamSenderContext>
    }
}
