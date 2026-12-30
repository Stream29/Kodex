package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.admit
import io.github.stream29.kodex.app.settings.contract.admitLegacyResponses
import io.github.stream29.kodex.app.settings.contract.llmProviderFor
import io.github.stream29.kodex.app.settings.contract.responsesProviderFor
import io.github.stream29.kodex.frontend.component.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.openai.projectCatalogModelRow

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
            val admission = when (recorded) {
                is Recorded.Current -> entry?.admit(recorded.value)
                is Recorded.Legacy -> entry?.admitLegacyResponses(recorded.value)
            }
            val ready = admission as? LlmAdmission.Ready
            if (entry == null || ready == null) {
                UnknownUsageBudget
            } else {
                val proj = ready.row.projection
                    ?: projectCatalogModelRow(
                        ready.row.model,
                        ready.row.source,
                        entry.provider.protocol.responsesProtocol,
                        emptyList(),
                    )
                val policy = if (entry.provider.compactionStrategy is ProviderCompactionStrategy.Disabled) {
                    CompactionThresholdPolicy.Disabled
                } else {
                    CompactionThresholdPolicy.Applicable
                }
                UsageBudgetProjection(
                    effectiveContextWindow = proj.effectiveContextWindow,
                    compactionThreshold = proj.compactionThreshold,
                    policy = policy,
                )
            }
        }
        is AgentRunnerSettings.Gemini -> {
            val config = runner.providerConfig.value
            val entry = providerCatalog.llmProviderFor(config.providerId)
            val ready = entry?.admit(config) as? LlmAdmission.Ready
            if (ready == null) {
                UnknownUsageBudget
            } else {
                val proj = ready.row.projection
                    ?: projectCatalogModelRow(ready.row.model, ready.row.source, null, emptyList())
                UsageBudgetProjection(
                    effectiveContextWindow = proj.effectiveContextWindow,
                    compactionThreshold = proj.compactionThreshold,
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
