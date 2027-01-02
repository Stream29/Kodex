@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.*
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.provider.llm.ProviderStreamSink
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private val previewLogger = KotlinLogging.logger {}
private const val DEFAULT_PREVIEW_LEASE_TTL_MS: Long = 5_000L
private const val STREAM_NOT_RETAINED_REASON: String = "stream_not_retained"
private val STREAM_REPORT_TIMEOUT = 2.seconds

/** Returns a real A53 [SamplingPreviewScope] when [turnStreamSink] is installed, else [NoopSamplingPreviewScope]. */
internal fun samplingPreviewScope(
    agentId: AgentId, store: TurnStore, storage: MutableKodexAgentStorage, turnStreamSink: TurnStreamSink?,
    leaseTtlMs: Long = DEFAULT_PREVIEW_LEASE_TTL_MS, openOnEntry: Boolean = false,
    timeSource: TimeSource = TimeSource.Monotonic, nextFlowId: () -> String = { Uuid.random().toString() },
    renewalDispatcher: CoroutineDispatcher = Dispatchers.IO,
): SamplingPreviewScope = if (turnStreamSink == null) NoopSamplingPreviewScope else TurnStreamSamplingPreviewScope(
    agentId, store, storage, turnStreamSink, leaseTtlMs, openOnEntry, timeSource, nextFlowId, renewalDispatcher,
)

/** Revokes only a sealed preview owned by `(leaseId, revertClock, turnClock)` after a history-replacing write. */
internal suspend fun revokeOwnedSealedStreamBestEffort(
    store: TurnStore, agentId: AgentId, leaseId: TurnLeaseId, revertClock: RevertClock, turnClock: TurnClock,
) {
    try {
        store.revokeSealedStream(agentId, expectedLeaseId = leaseId, expectedRevertClock = revertClock, expectedTurnClock = turnClock)
    } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Exception) {
        previewLogger.warn(failure) { "Failed to revoke sealed stream agent=${agentId.value} lease=$leaseId clock=${turnClock.value}." }
    }
}

/** RL33 §6 & §9 real A53 preview-stream lifecycle and post-commit seal adapter wired into [LlmSamplingLayer]. */
internal class TurnStreamSamplingPreviewScope(
    private val agentId: AgentId, private val store: TurnStore, private val storage: MutableKodexAgentStorage,
    private val turnStreamSink: TurnStreamSink, private val leaseTtlMs: Long = DEFAULT_PREVIEW_LEASE_TTL_MS,
    private val openOnEntry: Boolean = false, private val timeSource: TimeSource = TimeSource.Monotonic,
    private val nextFlowId: () -> String = { Uuid.random().toString() },
    private val renewalDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SamplingPreviewScope {
    init { require(leaseTtlMs > 0L) { "leaseTtlMs must be positive: $leaseTtlMs" } }

    override suspend fun open(boundary: ExecutionBoundary, leaseId: TurnLeaseId): SamplingPreviewSession {
        currentCoroutineContext().ensureActive()
        require(boundary.status == TurnStatus.Open && boundary.frontier.turnClock.value > 0L) { "Preview requires an Open boundary with positive turnClock." }
        val session = Session(boundary.frontier, leaseId, currentCoroutineContext().job)
        try { session.initialize(); return session } catch (failure: Throwable) {
            withContext(NonCancellable) { session.close(failure) }
            throw failure
        }
    }

    private enum class PartState { Pending, Started, HistoryOnly, PrefixLost }

    private inner class Session(private val anchor: MainTrackFrontier, private val leaseId: TurnLeaseId, private val ownerJob: Job) : SamplingPreviewSession {
        private val mutex = Mutex()
        private val renewalScope = CoroutineScope(SupervisorJob() + renewalDispatcher)
        private var writer: TurnStreamWriter? = null
        private var renewalJob: Job? = null
        private var segmentGeneration: Long = 0L
        private var part: PartState = PartState.Pending
        private var enteredRequestPhase: Boolean = false
        private var committedHandled: Boolean = false
        private var closed: Boolean = false
        @Volatile private var renewalAbort: Throwable? = null

        override val sink: ProviderStreamSink = ProviderStreamSink { event -> emitEvent(event) }

        suspend fun initialize() = mutex.withLock {
            val live = requireOwnedActiveTurn()
            if (live.phase != TurnPhase.RequestLlm(null)) transitionOwnedPhaseLocked(live, TurnPhase.RequestLlm(null))
            enteredRequestPhase = true
            if (openOnEntry) openWriterLocked()
        }

        private suspend fun emitEvent(event: AgentStreamEvent) {
            if (event is AgentStreamEvent.ToolStatusChanged || event is AgentStreamEvent.UnknownItem) return
            var missingFlowId: String? = null; var conflictReason: String? = null
            mutex.withLock {
                currentCoroutineContext().ensureActive(); ownerJob.ensureActive()
                renewalAbort?.let { throw it }
                if (closed || committedHandled) throw TurnInvalidException("Sampling preview session is no longer writable.")
                if (part == PartState.HistoryOnly || part == PartState.PrefixLost) return@withLock
                val nextPart = when {
                    event.isSegmentStart() -> PartState.Started
                    event == AgentStreamEvent.PartEnded -> if (writer == null) return@withLock else PartState.Pending
                    part == PartState.Started -> PartState.Started
                    else -> return@withLock
                }
                val active = writer ?: openWriterLocked() ?: return@withLock
                part = nextPart
                when (val result = active.publish(event)) {
                    TurnStreamPublishResult.NoDelta, is TurnStreamPublishResult.Appended, is TurnStreamPublishResult.DuplicateIdempotent -> Unit
                    TurnStreamPublishResult.FencedRejected -> throw ownershipFailureAfterFence()
                    TurnStreamPublishResult.StreamNotRetained -> if (abandonMissingLocked(active, fromRenewal = false)) missingFlowId = active.stream.flowId
                    is TurnStreamPublishResult.GapOrConflict -> {
                        conflictReason = result.reason
                        previewLogger.error { "Preview stream gap/conflict agent=${agentId.value} flow=${active.stream.flowId}: ${result.reason}" }
                        withContext(NonCancellable) {
                            part = PartState.HistoryOnly
                            if (writer === active) detachWriterLocked()?.let { r ->
                                clearPhaseBestEffortLocked(r.stream, TurnPhase.RequestLlm(null), null); closeWriterSafely(r, null)
                            }
                        }
                    }
                    is TurnStreamPublishResult.UnknownTransportFailure -> {
                        previewLogger.warn(result.cause) { "Preview transport failure agent=${agentId.value} flow=${active.stream.flowId}; frozen batch kept." }
                    }
                }
            }
            missingFlowId?.let { reportStreamErrorBestEffort(it, STREAM_NOT_RETAINED_REASON) }
            conflictReason?.let { reportStreamErrorBestEffort(null, it) }
        }

        override suspend fun sealCommitted(commitIndex: Long, sealedThrough: Long, shouldSeal: Boolean) {
            require(commitIndex > 0L && sealedThrough >= commitIndex) { "Invalid seal bounds: commitIndex=$commitIndex sealedThrough=$sealedThrough." }
            var revokeStaleSealed = false
            mutex.withLock {
                renewalAbort?.let { throw it }
                if (closed) throw TurnInvalidException("Sampling preview session is already closed.")
                if (committedHandled) return@withLock
                val live = requireOwnedActiveTurn()
                verifyDurableBoundary(if (shouldSeal) commitIndex else anchor.mainTrackIndex, minHead = commitIndex)
                committedHandled = true
                val retired = detachWriterLocked()
                val eligible = shouldSeal && commitIndex > anchor.mainTrackIndex && retired != null &&
                    part != PartState.PrefixLost && part != PartState.HistoryOnly
                if (!eligible) {
                    if (retired != null) { clearPhaseBestEffortLocked(retired.stream, TurnPhase.RequestLlm(null), null); closeWriterSafely(retired, null) }
                    revokeStaleSealed = shouldSeal && commitIndex > anchor.mainTrackIndex
                    return@withLock
                }
                if ((live.phase as? TurnPhase.RequestLlm)?.stream != retired.stream) {
                    previewLogger.info { "Preview stream ${retired.stream.flowId} agent=${agentId.value} replaced before seal." }
                    closeWriterSafely(retired, null); revokeStaleSealed = true; return@withLock
                }
                var sealed = false; var ownershipLost = false
                var sealError: Throwable? = null
                try {
                    val nextState = live.copy(phase = TurnPhase.RequestLlm(null))
                    var result = retired.seal(live, nextState, commitIndex, sealedThrough)
                    if (result is TurnStreamSealResult.Unconfirmed) result = retired.seal(live, nextState, commitIndex, sealedThrough)
                    when (result) {
                        TurnStreamSealResult.Sealed, TurnStreamSealResult.AlreadySealed -> sealed = true
                        TurnStreamSealResult.FencedRejected -> { ownershipLost = true; throw ownershipFailureAfterFence() }
                        TurnStreamSealResult.StreamMissing -> previewLogger.warn { "Preview stream ${retired.stream.flowId} missing before seal agent=${agentId.value}." }
                        is TurnStreamSealResult.Rejected -> previewLogger.warn { "Preview stream ${retired.stream.flowId} seal rejected agent=${agentId.value}: ${result.reason}" }
                        is TurnStreamSealResult.Unconfirmed -> previewLogger.warn(result.cause) { "Preview stream ${retired.stream.flowId} seal unconfirmed agent=${agentId.value}." }
                    }
                } catch (e: CancellationException) { sealError = e; throw e } catch (e: TurnStoreException) { sealError = e; throw e } catch (e: Exception) {
                    previewLogger.warn(e) { "Preview stream seal failed agent=${agentId.value} flow=${retired.stream.flowId}; preserving durable commit." }
                } finally {
                    withContext(NonCancellable) {
                        if (!sealed && !ownershipLost) {
                            clearPhaseBestEffortLocked(retired.stream, TurnPhase.RequestLlm(null), sealError)
                            if (sealError == null) revokeStaleSealed = true
                        }
                        closeWriterSafely(retired, sealError)
                    }
                }
            }
            if (revokeStaleSealed) revokeOwnedSealedStreamBestEffort(store, agentId, leaseId, anchor.revertClock, anchor.turnClock)
        }

        override suspend fun close(primaryFailure: Throwable?) = mutex.withLock {
            if (closed) return@withLock
            closed = true
            val retired = detachWriterLocked()
            renewalScope.cancel()
            if (retired != null) {
                var closeError = primaryFailure
                try { restoreRunningPhaseLocked(retired.stream, primaryFailure) } catch (e: Throwable) { closeError = e; throw e }
                finally { closeWriterSafely(retired, closeError) }
            } else if (enteredRequestPhase) {
                restoreRunningPhaseLocked(null, primaryFailure)
            } else if (primaryFailure == null) {
                renewalAbort?.let { throw it }; requireOwnedActiveTurn()
            }
        }

        private suspend fun openWriterLocked(): TurnStreamWriter? {
            verifyDurableBoundary(anchor.mainTrackIndex)
            val live = requireOwnedActiveTurn()
            if (live.phase != TurnPhase.RequestLlm(null)) throw TurnInvalidException("Unexpected turn phase before opening preview stream.")
            val stream = TurnStream(anchor.revertClock, anchor.turnClock, nextFlowId(), anchor.mainTrackIndex)
            val openedAt = timeSource.markNow()
            val candidate = try { turnStreamSink.openStream(agentId, leaseId, stream) } catch (unavailable: TurnStreamInitializationUnavailable) {
                verifyDurableBoundary(anchor.mainTrackIndex); val current = requireOwnedActiveTurn(); currentCoroutineContext().ensureActive(); ownerJob.ensureActive()
                if (current.phase != TurnPhase.RequestLlm(null)) throw unavailable
                part = PartState.HistoryOnly
                previewLogger.warn(unavailable) { "Preview stream init unavailable agent=${agentId.value}; using history-only." }
                return null
            }
            try { transitionOwnedPhaseLocked(live, TurnPhase.RequestLlm(candidate.stream)) } catch (failure: Throwable) {
                withContext(NonCancellable) { closeWriterSafely(candidate, failure) }; throw failure
            }
            writer = candidate; renewalJob = startRenewal(candidate, openedAt, ++segmentGeneration)
            return candidate
        }

        private fun startRenewal(handle: TurnStreamWriter, initialStart: TimeMark, expectedGeneration: Long): Job {
            val intervalMs = (handle.renewalIntervalMs ?: (leaseTtlMs / 3L)).coerceAtLeast(1L)
            return renewalScope.launch {
                var lastStart = initialStart
                while (isActive && ownerJob.isActive) {
                    val remaining = (intervalMs - lastStart.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)).coerceAtLeast(0L)
                    if (remaining > 0L) delay(remaining)
                    currentCoroutineContext().ensureActive(); if (!ownerJob.isActive) break
                    lastStart = timeSource.markNow()
                    val result = try {
                        withTimeoutOrNull(intervalMs) { handle.renew() } ?: TurnStreamRenewalResult.Unconfirmed().also {
                            previewLogger.warn { "Timed out renewing preview agent=${agentId.value} flow=${handle.stream.flowId} after ${intervalMs}ms." }
                        }
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        previewLogger.error(e) { "Stopping preview renewal after error agent=${agentId.value} flow=${handle.stream.flowId}." }; return@launch
                    }
                    when (result) {
                        TurnStreamRenewalResult.Renewed -> Unit
                        is TurnStreamRenewalResult.Unconfirmed -> result.cause?.let {
                            previewLogger.warn(it) { "Unconfirmed preview renewal agent=${agentId.value} flow=${handle.stream.flowId}; retrying." }
                        }
                        TurnStreamRenewalResult.StreamMissing -> {
                            val report = mutex.withLock { matchesActiveWriterLocked(handle, expectedGeneration) && abandonMissingLocked(handle, fromRenewal = true) }
                            if (report) reportStreamErrorBestEffort(handle.stream.flowId, STREAM_NOT_RETAINED_REASON)
                            return@launch
                        }
                        TurnStreamRenewalResult.Cancelling, TurnStreamRenewalResult.FencedRejected -> {
                            mutex.withLock {
                                if (!matchesActiveWriterLocked(handle, expectedGeneration)) return@withLock
                                renewalJob = null
                                val abort = if (result == TurnStreamRenewalResult.Cancelling) TurnCancellingException()
                                else TurnInvalidException("Preview stream renewal fenced rejected agent=${agentId.value}.")
                                if (renewalAbort == null) renewalAbort = abort
                                ownerJob.cancel(CancellationException(abort.message, abort))
                            }
                            return@launch
                        }
                    }
                }
            }
        }

        private fun matchesActiveWriterLocked(handle: TurnStreamWriter, gen: Long): Boolean =
            !closed && writer === handle && segmentGeneration == gen && part != PartState.PrefixLost
        private fun detachWriterLocked(): TurnStreamWriter? {
            renewalJob?.cancel(); renewalJob = null
            return writer?.also { writer = null; segmentGeneration++ }
        }
        private fun abandonMissingLocked(handle: TurnStreamWriter, fromRenewal: Boolean): Boolean {
            val first = part != PartState.PrefixLost; part = PartState.PrefixLost; handle.abandonMissing()
            val job = renewalJob; renewalJob = null; if (!fromRenewal) job?.cancel()
            return first
        }
        private suspend fun requireOwnedActiveTurn(): TurnState.Active {
            val live = store.getTurnState(agentId) as? TurnState.Active
            if (live == null || live.leaseId != leaseId || live.turnClock != anchor.turnClock) {
                throw TurnInvalidException("Turn lease $leaseId no longer owns agent=${agentId.value} clock=${anchor.turnClock.value}.")
            }
            if (live.phase is TurnPhase.Cancelling) throw TurnCancellingException()
            return live
        }
        private suspend fun ownershipFailureAfterFence(): TurnStoreException {
            val live = try { store.getTurnState(agentId) as? TurnState.Active } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            return if (live?.leaseId == leaseId && live.phase is TurnPhase.Cancelling) TurnCancellingException()
            else TurnInvalidException("Preview stream fenced agent=${agentId.value} lease=$leaseId.")
        }
        private suspend fun transitionOwnedPhaseLocked(expected: TurnState.Active, nextPhase: TurnPhase) {
            if (!store.transitionTurnState(agentId, expected, expected.copy(phase = nextPhase))) throw ownershipFailureAfterFence()
        }
        private suspend fun verifyDurableBoundary(expectedMain: Long, minHead: Long = 0L) {
            val actual = storage.executionBoundary()
            if (actual.frontier.revertClock != anchor.revertClock) throw RevertClockMismatchException(anchor.revertClock, actual.frontier.revertClock)
            if (actual.status != TurnStatus.Open || actual.frontier.turnClock != anchor.turnClock ||
                actual.frontier.mainTrackIndex != expectedMain || (actual.head?.commitIndex ?: 0L) < minHead
            ) {
                val stopped = actual.status != TurnStatus.Open && actual.frontier.turnClock == anchor.turnClock
                throw MainTrackFrontierMismatchException(anchor.turnClock, expectedMain, actual.frontier, stopped = stopped)
            }
        }
        private suspend fun restoreRunningPhaseLocked(expectedStream: TurnStream?, primary: Throwable?) {
            if (primary != null) { clearPhaseBestEffortLocked(expectedStream, TurnPhase.Running, primary); return }
            renewalAbort?.let { throw it }
            val live = requireOwnedActiveTurn()
            if ((live.phase as? TurnPhase.RequestLlm)?.stream == expectedStream) transitionOwnedPhaseLocked(live, TurnPhase.Running)
        }
        private suspend fun clearPhaseBestEffortLocked(expectedStream: TurnStream?, targetPhase: TurnPhase, primary: Throwable?) =
            runCleanup(primary, "clear preview phase flow=${expectedStream?.flowId}") {
                val live = store.getTurnState(agentId) as? TurnState.Active ?: return@runCleanup
                if (live.leaseId == leaseId && live.turnClock == anchor.turnClock && live.phase !is TurnPhase.Cancelling &&
                    (live.phase as? TurnPhase.RequestLlm)?.stream == expectedStream
                ) store.transitionTurnState(agentId, live, live.copy(phase = targetPhase))
            }
        private suspend fun closeWriterSafely(retired: TurnStreamWriter, primary: Throwable?) =
            runCleanup(primary, "close preview stream flow=${retired.stream.flowId}") { retired.close() }
        private suspend fun runCleanup(primary: Throwable?, action: String, block: suspend () -> Unit) {
            try { block() } catch (cleanup: Throwable) {
                if (primary != null) { if (primary !== cleanup) primary.addSuppressed(cleanup) }
                else if (cleanup is CancellationException || cleanup !is Exception) throw cleanup
                else previewLogger.warn(cleanup) { "Failed to $action agent=${agentId.value}." }
            }
        }
        private suspend fun reportStreamErrorBestEffort(flowId: String?, reason: String) {
            if (reason == STREAM_NOT_RETAINED_REASON) previewLogger.error { "Streaming output not retained agent=${agentId.value} flow=$flowId." }
            try {
                val ok = withTimeoutOrNull(STREAM_REPORT_TIMEOUT) { store.publishTurnError(agentId, TurnError(leaseId.value, "stream", "STREAM_CONFLICT", reason)) }
                if (ok == null) previewLogger.warn { "Timed out reporting $reason agent=${agentId.value} flow=$flowId." }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                previewLogger.warn(e) { "Failed to report $reason agent=${agentId.value} flow=$flowId." }
            }
        }
    }
}
private fun AgentStreamEvent.isSegmentStart(): Boolean = this is AgentStreamEvent.MessageStarted ||
    this is AgentStreamEvent.AgentMessageStarted || this is AgentStreamEvent.ReasoningStarted || this is AgentStreamEvent.ToolCallStarted
