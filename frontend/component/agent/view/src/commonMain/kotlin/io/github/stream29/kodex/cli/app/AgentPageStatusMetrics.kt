package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.frontend.component.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.exactCatalogRow
import io.github.stream29.kodex.app.settings.contract.llmProviderFor
import io.github.stream29.kodex.app.settings.contract.responsesProviderFor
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
            providerCatalog.responsesProviderFor(config.providerId)
                ?.takeIf {
                    it.chooseResponses(
                        model = config.model,
                        reasoningEffort = config.reasoningEffort,
                        serviceTier = config.serviceTier,
                    ) != null
                }
                ?.exactCatalogRow(config.model, applyOverrides = true)?.model
                ?.effectiveContextWindow()?.takeIf { it > 0L }
        }
        is AgentRunnerSettings.Gemini -> {
            val config = runner.providerConfig
            providerCatalog.llmProviderFor(config.providerId)
                ?.takeIf { it.chooseGemini(config.model, config.reasoningEffort) != null }
                ?.exactCatalogRow(config.model, applyOverrides = true)?.model
                ?.effectiveContextWindow()?.takeIf { it > 0L }
        }
        is AgentRunnerSettings.Acp -> llmRequestMeta?.contextWindowTokens
    }
    return AgentStatusMetrics(effectiveUsed, window, sample)
}
