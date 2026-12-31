package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TokenCountDiagnostics
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn

/**
 * Single built-in send-recovery consumer entrypoint (`D3.1 §2`).
 *
 * Captures the actual head `h` under [frontier] (`F`, `h`, `revertClock`), streams the narrow
 * post-boundary dispatch tail directly into [SamplingRecoveryFolder] without constructing a
 * context window, and re-verifies the exact head fence before returning [SamplingEvidence].
 */
internal suspend fun KodexAgentStorage.samplingRecoveryForSend(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
): SamplingEvidence = streamSamplingRecoveryAt(
    frontier = frontier,
    settings = settings,
    maxRetries = SAMPLING_MAX_RECOVERY_RETRIES,
    requireExactHead = true,
).evidence

internal fun samplingRecords(meta: LlmRequestMeta?, success: TokenCountDiagnostics): List<AgentCommit> =
    listOfNotNull(meta, if (meta !is LlmRequestMeta.Response) StableResponsesObservation(success) else null)

internal suspend fun KodexAgentStorage.successAfter(
    frontier: MainTrackFrontier,
    head: Long,
    logicalId: String,
    outcome: String,
): Long? = getCommitsIn(
    (head + 1)..Long.MAX_VALUE,
    setOf(CommitType.LogProviderRequest, CommitType.LogOther),
    frontier.revertClock,
).singleOrNull { row ->
    val rec = when (val commit = row.commit) {
        is LlmRequestMeta.Response -> commit.diagnostics?.responses
        is StableResponsesObservation -> commit.diagnostics.responses
        else -> null
    }
    rec?.logicalRequestId == logicalId && rec.outcome == outcome
}?.commitIndex
