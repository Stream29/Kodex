package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.effectiveContextWindow

internal fun agentPageStatusMetrics(
    usedTokens: Long?,
    model: OpenAiModelId,
    models: List<ModelInfo>,
    sample: ResponseTpsSample?,
): AgentStatusMetrics? =
    if (usedTokens == null && sample == null) null
    else AgentStatusMetrics(usedTokens, models.firstOrNull { it.slug == model }?.effectiveContextWindow(), sample)
