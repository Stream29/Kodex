package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayFailure
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.openai.ProviderTarget

/** Target-side checks for replaying the current window through the normal Responses request. */
internal class ResponsesSwitchCodec(
    private val providerResolver: (suspend (providerId: String) -> ProviderExecutionTarget?)?,
    private val contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long?,
    private val estimateRequestInput: suspend (KodexAgentSettings, List<AgentCommit>) -> Long,
) : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ContinuationCursor,
        target: SwitchLlmRequest,
    ): Boolean {
        return continuation is ContinuationCursor.Responses &&
            continuation.matchesResponsesBinding(source.runner.providerConfig, source.cwd) &&
            continuation.matchesResponsesBinding(target.providerConfig, target.cwd)
    }

    override suspend fun validateReplay(
        window: List<AgentCommit>,
        target: SwitchLlmRequest,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ): SwitchReplayRejection? {
        val config = targetSettings.runner.providerConfig as? AgentProviderConfig.Responses
            ?: return SwitchReplayRejection(
                SwitchReplayFailure.IncompatibleHistory,
                "A Responses replay requires a Responses target.",
            )
        val resolved = providerResolver?.let { it(config.providerId) ?: throw ProviderUnavailableException(config.providerId) }
        val checkpoints = window.filterIsInstance<StableContextCompaction>()
        if (checkpoints.isNotEmpty() && (checkpoints.any { it.encryptedContent.isBlank() } ||
                !canReadNativeCheckpoint(nativeCheckpointProviderId, config.providerId, resolved?.target))
        ) {
            return SwitchReplayRejection(
                SwitchReplayFailure.UnreadableNativeCheckpoint,
                "Provider '${config.providerId}' cannot replay this window's encrypted native checkpoint.",
            )
        }
        val budget = contextBudgetTokens(config, targetSettings.autoCompactionTokenLimit) ?: return null
        val estimated = estimateRequestInput(targetSettings, window)
        if (estimated > budget) {
            return SwitchReplayRejection(
                SwitchReplayFailure.ContextBudgetExceeded,
                "The projected replay input is estimated at $estimated tokens; the target context budget is $budget tokens.",
            )
        }
        return null
    }

    private suspend fun canReadNativeCheckpoint(
        originProviderId: String?,
        targetProviderId: String,
        target: ProviderTarget?,
    ): Boolean {
        if (originProviderId == targetProviderId) return true
        if (originProviderId == null || target == null) return false
        val origin = providerResolver?.invoke(originProviderId)?.target ?: return false
        // A second provider alias may use the same upstream and encryption scope, even
        // though it must not inherit the original binding's continuation cursor.
        return origin.baseUrl.trimEnd('/') == target.baseUrl.trimEnd('/') &&
            if (origin.chatGptAccountId != null) origin.chatGptAccountId == target.chatGptAccountId
            else target.chatGptAccountId == null && origin.bearerToken == target.bearerToken
    }
}

internal fun ContinuationCursor.Responses.matchesResponsesBinding(
    config: AgentProviderConfig,
    cwd: AgentCwd,
): Boolean = config is AgentProviderConfig.Responses &&
    providerId == config.providerId && model == config.model && this.cwd == cwd
