package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn

internal const val SAMPLING_MAX_RECOVERY_RETRIES = 6

internal enum class RemoteEffectMutability { Pure, Stateful }

internal sealed interface SamplingRecoveryDecision {
    data class Proceed(val initialRetries: Int) : SamplingRecoveryDecision
    data class FenceRemoteUnconfirmed(val requestIds: List<String>) : SamplingRecoveryDecision
    data class FenceBudgetExhausted(val attempts: Int, val maxRetries: Int) : SamplingRecoveryDecision
}

internal fun SamplingRecoveryDecision.requireRetries(provider: String): Int = when (this) {
    is SamplingRecoveryDecision.Proceed -> initialRetries
    is SamplingRecoveryDecision.FenceRemoteUnconfirmed -> error(
        "$provider request history contains unconfirmed stateful dispatches (${requestIds.joinToString()}); " +
            "the request was not resent. Send new input or explicitly resume to continue.",
    )
    is SamplingRecoveryDecision.FenceBudgetExhausted -> error(
        "$provider recovery budget exhausted after $attempts attempts (maximum $maxRetries retries). " +
            "Send new input or explicitly resume to continue.",
    )
}

private val boundaryCandidates = AgentCommitType.CleanEventTypes + AgentCommitType.LlmRequestMetaResponse
private val samplingEvidence = setOf(AgentCommitType.ResponsesObservation, AgentCommitType.Retry)

internal suspend fun KodexAgentStorage.assessSamplingRecovery(
    frontier: MainTrackFrontier,
    mutability: RemoteEffectMutability,
    maxRetries: Int,
): SamplingRecoveryDecision {
    // Dispatch observations do not advance the main track.
    val (clock, head) = currentHead()
    if (clock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, clock)
    if (head < 0) return SamplingRecoveryDecision.Proceed(0)

    var through = head
    var boundary = -1
    while (through >= 0) {
        val page = getLastCommitsIn(0..through, boundaryCandidates, limit = 8, expectedRevertClock = clock)
        if (page.isEmpty()) break
        val last = page.lastOrNull {
            (it.commit as? StableResume)?.reason != ResumeReason.RecoveryAfterDisconnect
        }
        if (last != null) {
            boundary = last.index
            break
        }
        through = page.first().index - 1
    }
    if (boundary == head) return SamplingRecoveryDecision.Proceed(0)

    var retries = 0
    val latest = mutableMapOf<String, String>()
    for (row in getCommitsIn((boundary + 1)..head, samplingEvidence, clock)) {
        when (val commit = row.commit) {
            is StableRetry -> retries++
            is StableResponsesObservation -> commit.diagnostics.responses?.let {
                latest[it.logicalRequestId] = it.outcome.removePrefix("Gemini:")
            }
            else -> error("Unexpected sampling evidence: ${commit.commitType}")
        }
    }
    val unconfirmed = latest.filterValues { it != "Success" && it != "Rejected" }.keys
    val attempts = retries + unconfirmed.size
    return when {
        mutability == RemoteEffectMutability.Stateful && unconfirmed.isNotEmpty() ->
            SamplingRecoveryDecision.FenceRemoteUnconfirmed(unconfirmed.toList())
        attempts > maxRetries -> SamplingRecoveryDecision.FenceBudgetExhausted(attempts, maxRetries)
        else -> SamplingRecoveryDecision.Proceed(attempts)
    }
}
