package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.ProviderContinuation
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayFailure
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.openai.ProviderTarget

/** Target-side checks for replaying the current window through the normal Responses request. */
internal class ResponsesSwitchCodec(
    private val providerResolver: (suspend (providerId: String) -> ProviderExecutionTarget?)?,
    private val contextBudgetTokens: (AgentProviderConfig.Responses) -> Long?,
    private val estimateRequestInput: suspend (KodexAgentSettings, List<AgentCommit>) -> Long,
) : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ProviderContinuation,
        target: SwitchLlmRequest,
    ): Boolean {
        val sourceConfig = (source.runner as? AgentRunnerSettings.Responses)?.providerConfig ?: return false
        val targetConfig = target.providerConfig as? AgentProviderConfig.Responses ?: return false
        return continuation is ProviderContinuation.Responses &&
            (!continuation.turnState.isNullOrBlank() || !continuation.previousResponseId.isNullOrBlank()) &&
            source.cwd == target.cwd &&
            sourceConfig.providerId == targetConfig.providerId &&
            sourceConfig.model == targetConfig.model
    }

    override suspend fun validateReplay(
        window: List<AgentCommit>,
        target: SwitchLlmRequest,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ): SwitchReplayRejection? {
        val config = targetSettings.runner.providerConfig as AgentProviderConfig.Responses
        val resolved = providerResolver?.let { it(config.providerId) ?: throw ProviderUnavailableException(config.providerId) }
        val checkpoint = window.filterIsInstance<StableContextCompaction>().firstOrNull()
        if (checkpoint != null && (checkpoint.encryptedContent.isBlank() ||
                !canReadNativeCheckpoint(nativeCheckpointProviderId, config.providerId, resolved?.target))
        ) {
            return SwitchReplayRejection(
                SwitchReplayFailure.UnreadableNativeCheckpoint,
                "Provider '${config.providerId}' cannot replay this window's encrypted native checkpoint.",
            )
        }
        val budget = contextBudgetTokens(config) ?: return null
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
