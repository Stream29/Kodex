package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.resolveModel
import io.github.stream29.kodex.app.settings.contract.llmProviderFor
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.openai.exactModelOrNull
import io.github.stream29.kodex.openai.effectiveContextWindow

public actual fun agentPageStatusMetrics(
    usedTokens: Long?,
    runner: AgentRunnerSettings,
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
            val catalogWindow = entry?.resolveModel(config.model)?.effectiveContextWindow()
            catalogWindow?.takeIf { it > 0L } ?: llmRequestMeta?.contextWindowTokens
        }
        is AgentRunnerSettings.Gemini -> {
            val config = runner.providerConfig
            providerCatalog.llmProviderFor(config.providerId)
                ?.takeIf { it.chooseGemini(config.model, config.reasoningEffort) != null }
                ?.let { exactModelOrNull(it.baseModels, config.model, it.provider.modelOverrides) }
                ?.effectiveContextWindow()?.takeIf { it > 0L }
        }
        is AgentRunnerSettings.Acp -> llmRequestMeta?.contextWindowTokens
    }
    return AgentStatusMetrics(effectiveUsed, window, sample)
}
