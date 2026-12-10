package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.effectiveContextWindow

public actual fun agentPageStatusMetrics(
    usedTokens: Long?,
    runner: AgentRunnerSettings,
    models: List<ModelInfo>,
    sample: ResponseTpsSample?,
    llmRequestMeta: LlmRequestMeta?,
): AgentStatusMetrics? {
    val effectiveUsed = usedTokens ?: llmRequestMeta?.totalTokens
    if (effectiveUsed == null && sample == null) return null
    val window = llmRequestMeta?.contextWindowTokens ?: (runner as? AgentRunnerSettings.Responses)?.let { responses ->
        models.contextWindow(responses.providerConfig.model)
    }
    return AgentStatusMetrics(effectiveUsed, window, sample)
}

internal fun agentPageStatusMetrics(
    usedTokens: Long?,
    model: OpenAiModelId,
    models: List<ModelInfo>,
    sample: ResponseTpsSample?,
): AgentStatusMetrics? = if (usedTokens == null && sample == null) null
    else AgentStatusMetrics(usedTokens, models.contextWindow(model), sample)

private fun List<ModelInfo>.contextWindow(model: OpenAiModelId): Long? =
    firstOrNull { it.slug == model }?.effectiveContextWindow()
