package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.contract.AgentResponseRetryLimitExceededException
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.DurablePosition
import io.github.stream29.kodex.agentstate.contract.PositionChanged
import io.github.stream29.kodex.agentstate.contract.canRequestLlm
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstate.contract.readDurablePosition
import io.github.stream29.kodex.agentstorage.contract.AgentWriteDenied
import io.github.stream29.kodex.agentstorage.contract.ExecutionBoundary
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnErrorAlreadyCommittedException
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentturn.contract.TurnAgentDeletedException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.provider.llm.SamplingFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.random.Random

internal const val MAX_SAMPLING_RETRIES: Int = 6
internal const val DEFAULT_RETRY_BASE_DELAY_MS: Long = 1_000L
internal const val DEFAULT_RETRY_MAX_DELAY_MS: Long = 30_000L

/** Narrow read-only state and admission capabilities bound to one Agent for [RetryLayer]. */
internal interface RetryStateAccess {
    suspend fun readPosition(): DurablePosition
    suspend fun verifyOwnership()
    suspend fun isPreempted(): Boolean
}

internal fun retryStateAccess(
    storage: MutableKodexAgentStorage,
    verifyOwnership: suspend () -> Unit,
    isPreempted: suspend () -> Boolean,
): RetryStateAccess = object : RetryStateAccess {
    override suspend fun readPosition(): DurablePosition = storage.readDurablePosition()
    override suspend fun verifyOwnership() = verifyOwnership.invoke()
    override suspend fun isPreempted(): Boolean = isPreempted.invoke()
}

internal enum class RetryFailureReason { RetryLimitExhausted, ExposedAfterOutput, SamplingRejected, UnexpectedFailure }

/**
 * Typed terminal sampling failure delivered to the single durable failure port
 * (`FailureNotice` + `Completed.Failure`), distinct from window rejections passed through to
 * `CompactionLayer` and from ownership/cancellation/drift interruptions.
 */
internal class RetryTerminalFailureException(
    val reason: RetryFailureReason,
    val attempts: Int,
    val boundary: ExecutionBoundary,
    val samplingFailure: SamplingFailure? = null,
    message: String,
    cause: Throwable,
) : IllegalStateException(message, cause)

/**
 * RL33 §6 retry layer sitting directly outside `LlmSamplingLayer` (max initial + [maxRetries],
 * stack-local, cancellable exponential backoff with `Retry-After`, same-projection re-check per
 * send). Passes unexposed window rejections to `CompactionLayer` unchanged; delivers exhausted,
 * exposed, rejected, and ordinary failures as [RetryTerminalFailureException].
 */
internal class RetryLayer(
    private val state: RetryStateAccess,
    private val sampling: RuntimeLayer,
    private val maxRetries: Int = MAX_SAMPLING_RETRIES,
    private val baseDelayMs: Long = DEFAULT_RETRY_BASE_DELAY_MS,
    private val maxDelayMs: Long = DEFAULT_RETRY_MAX_DELAY_MS,
    private val random: Random = Random.Default,
    private val awaitDelay: suspend (Long) -> Unit = { delayMs -> if (delayMs > 0L) delay(delayMs) },
) : RuntimeLayer {
    init {
        require(maxRetries >= 0) { "maxRetries must be non-negative: $maxRetries" }
        require(baseDelayMs > 0L && maxDelayMs >= baseDelayMs) {
            "Invalid retry backoff bounds: baseDelayMs=$baseDelayMs, maxDelayMs=$maxDelayMs"
        }
    }

    override suspend fun resume() {
        currentCoroutineContext().ensureActive()
        state.verifyOwnership()
        val baseline = state.readPosition()
        if (!baseline.isEligibleForSampling() || state.isPreempted()) return

        var retriesUsed = 0
        while (true) {
            try {
                sampling.resume()
                return
            } catch (failure: SamplingFailure) {
                currentCoroutineContext().ensureActive()
                failure.cause?.takeIf(Throwable::isNonTerminalRuntimeEscape)?.let { throw it }
                val attempts = retriesUsed + 1
                if (failure.isWindowRejectionForCompaction()) throw failure
                if (!failure.retryable) throw failure.toTerminalFailure(attempts, baseline.boundary)
                if (retriesUsed >= maxRetries) {
                    val limit = AgentResponseRetryLimitExceededException(maxRetries).apply { initCause(failure) }
                    throw RetryTerminalFailureException(
                        reason = RetryFailureReason.RetryLimitExhausted,
                        attempts = attempts,
                        boundary = baseline.boundary,
                        samplingFailure = failure,
                        message = "Sampling failed after $maxRetries retries ($attempts attempts): ${failure.diagnosticSummary()}",
                        cause = limit,
                    )
                }
                if (!verifySameProjectionOrPreempted(baseline)) return
                retriesUsed += 1
                val delayMs = computeRetryDelayMs(retriesUsed, failure.retryAfterMs, baseDelayMs, maxDelayMs, random)
                if (delayMs > 0L) awaitDelay(delayMs)
                if (!verifySameProjectionOrPreempted(baseline)) return
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (failure.isNonTerminalRuntimeEscape()) throw failure
                throw RetryTerminalFailureException(
                    reason = RetryFailureReason.UnexpectedFailure,
                    attempts = retriesUsed + 1,
                    boundary = baseline.boundary,
                    message = "Sampling failed: ${failure.diagnosticSummary()}",
                    cause = failure,
                )
            }
        }
    }

    private suspend fun verifySameProjectionOrPreempted(baseline: DurablePosition): Boolean {
        currentCoroutineContext().ensureActive()
        state.verifyOwnership()
        val current = state.readPosition()
        if (!current.matchesSamplingBaseline(baseline)) throw PositionChanged()
        return !state.isPreempted()
    }
}

internal fun computeRetryDelayMs(
    retryNumber: Int,
    retryAfterMs: Long?,
    baseDelayMs: Long = DEFAULT_RETRY_BASE_DELAY_MS,
    maxDelayMs: Long = DEFAULT_RETRY_MAX_DELAY_MS,
    random: Random = Random.Default,
): Long {
    require(retryNumber >= 1) { "retryNumber must be positive: $retryNumber" }
    require(baseDelayMs > 0L && maxDelayMs >= baseDelayMs)
    var base = baseDelayMs
    repeat(retryNumber - 1) {
        base = if (base >= maxDelayMs / 2L) maxDelayMs else (base * 2L).coerceAtMost(maxDelayMs)
    }
    val minJitter = (base * 9L) / 10L
    val maxJitterExclusive = base + (base / 10L) + 1L
    val jittered = if (maxJitterExclusive > minJitter) random.nextLong(minJitter, maxJitterExclusive) else base
    val serverDelay = retryAfterMs?.coerceAtLeast(0L) ?: 0L
    return maxOf(jittered, serverDelay).coerceAtMost(maxDelayMs)
}

private fun SamplingFailure.isWindowRejectionForCompaction(): Boolean = !exposed && when (kind) {
    SamplingFailure.Kind.PreviousIdRejected,
    SamplingFailure.Kind.PrivateDataRejected,
    SamplingFailure.Kind.ContextLengthExceeded,
    -> true
    SamplingFailure.Kind.Transient, SamplingFailure.Kind.Rejected -> false
}

private fun SamplingFailure.toTerminalFailure(
    attempts: Int,
    boundary: ExecutionBoundary,
): RetryTerminalFailureException {
    val reason = if (exposed) RetryFailureReason.ExposedAfterOutput else RetryFailureReason.SamplingRejected
    val detail = if (exposed) {
        "Sampling failed after exposing visible output ($kind): ${diagnosticSummary()}"
    } else {
        "Sampling rejected by provider: ${diagnosticSummary()}"
    }
    return RetryTerminalFailureException(
        reason = reason,
        attempts = attempts,
        boundary = boundary,
        samplingFailure = this,
        message = detail,
        cause = this,
    )
}

private fun Throwable.isNonTerminalRuntimeEscape(): Boolean =
    this is CancellationException ||
        containsStorageHandoff() ||
        this is RecoverableTurnInterruptionException ||
        this is TurnInvalidException || this is TurnCancellingException || this is TurnAgentDeletedException ||
        this is RevertClockMismatchException || this is MainTrackFrontierMismatchException || this is PositionChanged ||
        this is TurnErrorAlreadyCommittedException || this is AgentWriteDenied || this is RejectedControl ||
        this is RetryTerminalFailureException ||
        isProviderWriteOwnershipLost()

private fun DurablePosition.isEligibleForSampling(): Boolean =
    boundary.status == TurnStatus.Open && execution.state.canRequestLlm && !paused &&
        execution.pending.isEmpty() && boundary.pending.items.isEmpty() && settings != null

private fun DurablePosition.matchesSamplingBaseline(baseline: DurablePosition): Boolean =
    isEligibleForSampling() && boundary == baseline.boundary &&
        execution.state == baseline.execution.state &&
        execution.stateCommit?.position == baseline.execution.stateCommit?.position &&
        settings == baseline.settings && asks == baseline.asks

private fun Throwable.diagnosticSummary(): String {
    val root = (this as? SamplingFailure)?.cause ?: this
    return root.message?.takeIf(String::isNotBlank) ?: root::class.simpleName ?: "Sampling failed"
}
