package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstate.contract.ResponsesExecutionOptions
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Patch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget

/** Resolve patches against the settings at dequeue, not the producer's cached settings. */
internal fun KodexAgentSettings.resolveIntent(
    intent: ExecutionConfigurationIntent,
    epoch: RevertClock,
    defaultProviderId: String?,
): SwitchLlmRequest? {
    val responses = runner as? AgentRunnerSettings.Responses
    val acp = runner as? AgentRunnerSettings.Acp
    val providerId = responses?.providerConfig?.providerId ?: defaultProviderId
    val next = when (intent) {
        is ExecutionConfigurationIntent.Target -> intent.runner.bind(providerId)
        is Patch.Runner -> intent.value.bind(providerId)
        is Patch.Model -> responses?.copy(providerConfig = responses.providerConfig.copy(model = intent.value))
        is Patch.Provider -> responses?.let {
            intent.value?.takeIf(String::isNotBlank)?.let { id -> it.copy(providerConfig = it.providerConfig.copy(providerId = id)) }
                ?: it.takeIf { intent.value == null }
        }
        is Patch.ReasoningOptions -> responses?.copy(
            providerConfig = responses.providerConfig.copy(reasoningEffort = intent.value.effort),
            reasoningSummary = intent.value.summary,
            reasoningContext = intent.value.context,
        )
        is Patch.Tier -> responses?.copy(providerConfig = responses.providerConfig.copy(serviceTier = intent.value))
        is Patch.Tools -> responses?.copy(toolChoice = intent.value)
        is Patch.ParallelToolCalls -> responses?.copy(parallelToolCalls = intent.value)
        is Patch.Includes -> responses?.copy(include = intent.value)
        is Patch.Text -> responses?.copy(text = intent.value)
        is Patch.PromptCacheKey -> responses?.copy(promptCacheKey = intent.value)
        is Patch.AcpOption -> acp?.let {
            val config = it.providerConfig
            val overrides = intent.value?.let { value -> config.configOverrides + (intent.id to value) }
                ?: (config.configOverrides - intent.id)
            it.copy(providerConfig = config.copy(configOverrides = overrides))
        }
        is Patch.Environment, is Patch.WorkingDirectory -> runner
    } ?: return null
    val targetCwd = when (intent) {
        is ExecutionConfigurationIntent.Target -> intent.cwd
        is Patch.Environment -> cwd.copy(environmentId = intent.value.takeIf(String::isNotBlank) ?: return null)
        is Patch.WorkingDirectory -> cwd.copy(path = intent.value.takeIf(String::isNotBlank) ?: return null)
        else -> cwd
    }
    return SwitchLlmRequest(
        targetCwd, next.providerConfig, epoch,
        (next as? AgentRunnerSettings.Responses)?.let {
            ResponsesExecutionOptions(
                it.reasoningSummary, it.reasoningContext, it.toolChoice, it.parallelToolCalls,
                it.include, it.text, it.promptCacheKey,
            )
        },
    )
}

private fun ExecutionRunnerTarget.bind(providerIdFallback: String?): AgentRunnerSettings? = when (this) {
    is ExecutionRunnerTarget.Responses -> (providerId ?: providerIdFallback)?.takeIf(String::isNotBlank)?.let {
        AgentRunnerSettings.Responses(
            AgentProviderConfig.Responses(it, model, reasoning.effort, serviceTier),
            reasoningSummary = reasoning.summary, reasoningContext = reasoning.context,
            toolChoice = toolChoice, parallelToolCalls = parallelToolCalls, include = include,
            text = text, promptCacheKey = promptCacheKey,
        )
    }
    is ExecutionRunnerTarget.Acp -> clientConfigId.takeIf(String::isNotBlank)?.let {
        AgentRunnerSettings.Acp(AgentProviderConfig.Acp(it, configOverrides))
    }
}

internal class RejectedControl(val code: String, message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)
