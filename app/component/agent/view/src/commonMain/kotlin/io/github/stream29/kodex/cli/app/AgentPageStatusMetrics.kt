package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.effectiveContextWindow

internal fun agentPageStatusMetrics(
    usedTokens: Long?,
    runner: AgentRunnerSettings,
    models: List<ModelInfo>,
    sample: ResponseTpsSample?,
    llmRequestMeta: LlmRequestMeta? = null,
): AgentStatusMetrics? {
    val effectiveUsed = usedTokens ?: llmRequestMeta?.totalTokens
    if (effectiveUsed == null && sample == null) return null
    val metaWindow = (llmRequestMeta as? LlmRequestMeta.Usage)?.contextWindowTokens
    val catalogWindow = (runner as? AgentRunnerSettings.Responses)?.let { responses ->
        models.firstOrNull { it.slug == responses.model }?.effectiveContextWindow()
    }
    return AgentStatusMetrics(effectiveUsed, metaWindow ?: catalogWindow, sample)
}

internal fun agentPageStatusMetrics(
    usedTokens: Long?,
    model: OpenAiModelId,
    models: List<ModelInfo>,
    sample: ResponseTpsSample?,
): AgentStatusMetrics? = agentPageStatusMetrics(
    usedTokens = usedTokens,
    runner = AgentRunnerSettings.Responses(model = model),
    models = models,
    sample = sample,
)
