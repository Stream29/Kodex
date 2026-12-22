package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.resolveModel
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.effectiveContextWindow
import io.github.stream29.kodex.openai.resolveModelInfo

public actual fun agentPageStatusMetrics(
    usedTokens: Long?,
    runner: AgentRunnerSettings,
    models: List<ModelInfo>,
    sample: ResponseTpsSample?,
    llmRequestMeta: LlmRequestMeta?,
    providerCatalog: List<ProviderCatalogEntry>,
): AgentStatusMetrics? {
    val effectiveUsed = usedTokens ?: llmRequestMeta?.totalTokens
    if (effectiveUsed == null && sample == null) return null
    val window = when (runner) {
        is AgentRunnerSettings.Responses -> {
            val config = runner.providerConfig
            val entry = providerCatalog.firstOrNull { it.provider.id == config.providerId }
            val catalogWindow = if (entry != null) {
                entry.resolveModel(config.model).effectiveContextWindow()
            } else {
                models.contextWindow(config.model)
            }
            catalogWindow?.takeIf { it > 0L } ?: llmRequestMeta?.contextWindowTokens
        }
        is AgentRunnerSettings.Gemini -> {
            val config = runner.providerConfig
            val entry = providerCatalog.firstOrNull { it.provider.id == config.providerId }
            val catalogWindow = entry?.resolveModel(config.model)?.effectiveContextWindow()
            catalogWindow?.takeIf { it > 0L } ?: llmRequestMeta?.contextWindowTokens
        }
        is AgentRunnerSettings.Acp -> llmRequestMeta?.contextWindowTokens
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
    if (isEmpty()) null else resolveModelInfo(this, model).effectiveContextWindow()
