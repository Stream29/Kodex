package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier

internal suspend fun KodexAgentStorage.assessSamplingRecovery(
    frontier: MainTrackFrontier,
    mutability: RemoteEffectMutability,
    maxRetries: Int,
): SamplingRecoveryDecision = samplingEvidenceAt(frontier, contentHeadAt(frontier)).decide(mutability, maxRetries)

internal fun samplingRecords(meta: LlmRequestMeta?, success: TokenCountDiagnostics): List<AgentCommit> =
    listOfNotNull(meta, if (meta !is LlmRequestMeta.Response) StableResponsesObservation(success) else null)

internal suspend fun KodexAgentStorage.successAfter(
    frontier: MainTrackFrontier, head: Long, logicalId: String, outcome: String,
): Long? = getCommitsIn(
    (head + 1)..Long.MAX_VALUE, setOf(CommitType.LogProviderRequest, CommitType.LogOther), frontier.revertClock,
).singleOrNull { row ->
    val rec = when (val commit = row.commit) {
        is LlmRequestMeta.Response -> commit.diagnostics?.responses
        is StableResponsesObservation -> commit.diagnostics.responses
        else -> null
    }
    rec?.logicalRequestId == logicalId && rec.outcome == outcome
}?.commitIndex
