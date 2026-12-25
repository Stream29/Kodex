package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResponsesRequestDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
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
        "$provider request history contains unconfirmed dispatches (${requestIds.joinToString()}); " +
            "the remote outcome is unknown. The request was not resent. Verify before explicitly resuming.",
    )
    is SamplingRecoveryDecision.FenceBudgetExhausted -> error(
        "$provider recovery budget exhausted after $attempts attempts (maximum $maxRetries retries). " +
            "Send new input or explicitly resume to continue.",
    )
}

private val boundaryCandidates = CommitType.StateHistoryCommitTypes + CommitType.LogProviderRequest
private val samplingEvidence = setOf(CommitType.LogOther)

internal class SamplingEvidence(
    private val retries: Int,
    val pending: Map<String, ResponsesRequestDiagnostics>,
) {
    val unconfirmed get() = pending.keys

    fun decide(mutability: RemoteEffectMutability, maxRetries: Int): SamplingRecoveryDecision {
        val attempts = retries + pending.size
        return when {
            mutability == RemoteEffectMutability.Stateful && pending.isNotEmpty() ->
                SamplingRecoveryDecision.FenceRemoteUnconfirmed(unconfirmed.toList())
            attempts > maxRetries -> SamplingRecoveryDecision.FenceBudgetExhausted(attempts, maxRetries)
            else -> SamplingRecoveryDecision.Proceed(attempts)
        }
    }
}

internal suspend fun KodexAgentStorage.samplingEvidenceAt(
    frontier: MainTrackFrontier,
    head: Long,
): SamplingEvidence {
    // Dispatch observations do not advance the main track.
    val clock = frontier.revertClock
    if (head == 0L) return SamplingEvidence(0, emptyMap())

    var through = head
    var boundary = 0L
    while (through > 0) {
        val page = getLastCommitsIn(1L..through, boundaryCandidates, limit = 8, expectedRevertClock = clock)
        if (page.isEmpty()) break
        val last = page.lastOrNull {
            (it.commit as? Resume)?.reason != ResumeReason.Recovery
        }
        if (last != null) {
            boundary = last.commitIndex
            break
        }
        through = page.first().commitIndex - 1
    }
    if (boundary == head) return SamplingEvidence(0, emptyMap())

    var retries = 0
    val pending = mutableMapOf<String, ResponsesRequestDiagnostics>()
    val unconfirmedIds = mutableSetOf<String>()
    for (row in getCommitsIn((boundary + 1)..head, samplingEvidence, clock)) {
        when (val commit = row.commit) {
            is StableRetry -> if (commit.recoveryScope == null) {
                retries++
                // Any logical request still pending across a retry had an unclosed prior attempt.
                unconfirmedIds.addAll(pending.keys)
            }
            is StableResponsesObservation -> commit.diagnostics.responses?.let {
                val id = it.logicalRequestId
                when (it.outcome.removePrefix("Gemini:")) {
                    "Success" -> {
                        pending.remove(id)
                        unconfirmedIds.remove(id)
                    }
                    "Rejected" -> {
                        if (id !in unconfirmedIds) {
                            pending.remove(id)
                        }
                    }
                    "OutcomeUnconfirmed" -> {
                        unconfirmedIds.add(id)
                        pending[id] = it
                    }
                    else -> {
                        val previous = pending[id]
                        if (previous != null) {
                            unconfirmedIds.add(id)
                        }
                        if (previous?.outcome?.removePrefix("Gemini:") != "OutcomeUnconfirmed") {
                            pending[id] = it
                        }
                    }
                }
            }
            else -> Unit
        }
    }
    return SamplingEvidence(retries, pending)
}
