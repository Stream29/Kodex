package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.accepts
import io.github.stream29.kodex.app.settings.contract.exactCatalogRow
import io.github.stream29.kodex.app.settings.contract.llmProviderFor
import io.github.stream29.kodex.app.settings.contract.resolveLegacyResponses
import io.github.stream29.kodex.app.settings.contract.responsesProviderFor
import io.github.stream29.kodex.frontend.component.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.openai.effectiveContextWindow

private data class UsageBudgetProjection(
    val effectiveContextWindow: Long?,
    val compactionThreshold: Long?,
    val policy: CompactionThresholdPolicy,
)

private val UnknownUsageBudget = UsageBudgetProjection(
    effectiveContextWindow = null,
    compactionThreshold = null,
    policy = CompactionThresholdPolicy.Unknown,
)

public actual fun agentPageStatusMetrics(
    usedTokens: Long?,
    runner: AgentRunnerSettings,
    sample: ResponseTpsSample?,
    llmRequestMeta: LlmRequestMeta?,
    providerCatalog: List<ProviderCatalogEntry>,
): AgentStatusMetrics? {
    val effectiveUsed = usedTokens ?: llmRequestMeta?.totalTokens
    if (effectiveUsed == null && sample == null) return null
    val budget = when (runner) {
        is AgentRunnerSettings.Responses -> {
            val recorded = runner.providerConfig
            val providerId = when (recorded) {
                is Recorded.Current -> recorded.value.providerId
                is Recorded.Legacy -> recorded.value.providerId
            }
            val entry = providerCatalog.responsesProviderFor(providerId)
            val resolved = when (recorded) {
                is Recorded.Current -> recorded.value.takeIf { entry?.accepts(it) == true }
                is Recorded.Legacy -> entry?.resolveLegacyResponses(recorded.value)
            }
            val model = resolved?.let { entry?.exactCatalogRow(it.model, applyOverrides = true)?.model }
            if (entry == null || model == null) {
                UnknownUsageBudget
            } else {
                val policy = if (entry.provider.compactionStrategy is ProviderCompactionStrategy.Disabled) {
                    CompactionThresholdPolicy.Disabled
                } else {
                    CompactionThresholdPolicy.Applicable
                }
                UsageBudgetProjection(
                    effectiveContextWindow = model.effectiveContextWindow(),
                    compactionThreshold = model.compactionThreshold(),
                    policy = policy,
                )
            }
        }
        is AgentRunnerSettings.Gemini -> {
            val config = runner.providerConfig.value
            val entry = providerCatalog.llmProviderFor(config.providerId)?.takeIf { it.accepts(config) }
            val model = entry?.exactCatalogRow(config.model, applyOverrides = true)?.model
            if (model == null) {
                UnknownUsageBudget
            } else {
                UsageBudgetProjection(
                    effectiveContextWindow = model.effectiveContextWindow(),
                    compactionThreshold = model.compactionThreshold(),
                    policy = CompactionThresholdPolicy.Applicable,
                )
            }
        }
        is AgentRunnerSettings.Acp -> UsageBudgetProjection(
            effectiveContextWindow = llmRequestMeta?.contextWindowTokens,
            compactionThreshold = null,
            policy = CompactionThresholdPolicy.NotApplicable,
        )
    }
    return AgentStatusMetrics(
        usedTokens = effectiveUsed,
        effectiveContextWindow = budget.effectiveContextWindow,
        latestResponseTpsSample = sample,
        compactionThreshold = budget.compactionThreshold,
        compactionThresholdPolicy = budget.policy,
    )
}
