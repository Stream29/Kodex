package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ArchivedLog
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResponsesRequestDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableGeminiModelSteps
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnknownWork
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt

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

/** Commit types required by [ModelWindow.samplingEvidence]; add this to any shared frozen window read. */
internal val samplingEvidenceTypes: Set<CommitType> =
    CommitType.StateHistoryCommitTypes +
        CommitType.LogProviderRequest +
        CommitType.LogOther +
        CommitType.SnapshotLlmSettings +
        CommitType.Continuation

internal class SamplingEvidence(
    private val retries: Int,
    val pending: Map<String, ResponsesRequestDiagnostics>,
) {
    val unconfirmed get() = pending.keys
    val blocksCompaction: Boolean get() = pending.isNotEmpty() || retries > 0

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

/** Reduces sampling recovery evidence strictly within this checkpoint-bounded [ModelWindow]. */
internal fun ModelWindow.samplingEvidence(): SamplingEvidence {
    val cut = checkpoint?.position
    var previous: HistoryPosition? = null
    val switchGroups = HashSet<Long>()
    val compactionGroups = HashSet<Long>()
    checkpoint?.let { compactionGroups.add(it.commitIndex) }
    for (row in suffix) {
        val position = row.position
        require(cut == null || position > cut) {
            "Sampling evidence row $position does not follow checkpoint $cut."
        }
        require(previous == null || position > previous) {
            "Sampling evidence rows must be strictly ordered: $previous then $position."
        }
        previous = position
        when (row.commit) {
            is KodexAgentSettings, is Continuation.Invalid -> switchGroups.add(row.commitIndex)
            is CompactionPoint -> compactionGroups.add(row.commitIndex)
            else -> Unit
        }
    }

    var retries = 0
    val pending = mutableMapOf<String, ResponsesRequestDiagnostics>()
    val unconfirmedIds = mutableSetOf<String>()

    fun reset() {
        retries = 0
        pending.clear()
        unconfirmedIds.clear()
    }

    for (row in suffix) {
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
                        val previousPending = pending[id]
                        if (previousPending != null) {
                            unconfirmedIds.add(id)
                        }
                        if (previousPending?.outcome?.removePrefix("Gemini:") != "OutcomeUnconfirmed") {
                            pending[id] = it
                        }
                    }
                }
            }
            is Resume -> {
                // A reconfiguration can explicitly request UserRequest. That changes
                // execution intent, not the outcome of the outstanding wire operation.
                val attached = commit.reason == ResumeReason.Recovery ||
                    row.commitIndex in switchGroups || row.commitIndex in compactionGroups
                if (!attached) reset()
            }
            is AgentCommit.CompletedTool -> if (row.commitIndex !in switchGroups) reset()
            // A usage_update can precede actual completion. A missing TPS sample
            // has its own success observation; a measurement alone is not an ACK.
            is LlmRequestMeta.Usage -> Unit
            is KodexAgentSettings, is Continuation, is StableGeminiModelSteps, is ArchivedLog,
            is IndexEvent.NoSteer, is Snapshot.PendingTools, is Snapshot.AskUser -> Unit
            is IndexEvent.Steer, is AssistantMessage, is CompactionPoint,
            is Completed, is StableScriptRunExitedEvent, is Work.Event,
            is StableReasoning, is UnknownWork, is LlmRequestMeta.Response -> reset()
        }
    }
    return SamplingEvidence(retries, pending)
}

internal suspend fun KodexAgentStorage.samplingEvidenceAt(
    frontier: MainTrackFrontier,
    head: Long,
): SamplingEvidence =
    // Dispatch observations do not advance the main track; modelWindowAt enforces the revert clock even at head 0.
    modelWindowAt(TimelineHead(frontier.revertClock, head), samplingEvidenceTypes).samplingEvidence()
