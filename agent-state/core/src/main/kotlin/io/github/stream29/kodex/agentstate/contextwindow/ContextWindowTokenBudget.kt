package io.github.stream29.kodex.agentstate.contextwindow

import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.openai.DefaultEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.ModelContextWindowTokenStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.contextWindowTokenStatus
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore

/**
 * Calculates model-context status at one captured timeline head. Usage is on the observation
 * track, so this reads the timeline head rather than a phase-bearing history index.
 *
 * - For `Responses` runners: resolves the configured model against [modelResolver] (defaulting to [modelCatalog]).
 * - For `Acp` runners: uses [LlmRequestMeta.contextWindowTokens] when present and leaves
 *   auto-compaction to the external agent.
 */
public suspend fun KodexAgentState.contextWindowTokenStatus(
    modelCatalog: OpenAiModelCatalogStore,
    modelResolver: ((providerId: String, model: OpenAiModelId) -> ModelInfo)? = null,
): ModelContextWindowTokenStatus? {
    val (revertClock, index) = storage.currentHead()
    if (index < 0) return null
    val range = 0..index
    val meta = storage.getLastCommitsIn(range, AgentCommitType.LlmRequestMetaTypes, 1, revertClock)
        .lastOrNull()?.commit as? LlmRequestMeta ?: return null
    val settings = storage.getLastCommitsIn(range, AgentCommitType.SettingsTypes, 1, revertClock)
        .lastOrNull()?.commit as? KodexAgentSettings ?: return null
    val activeContextTokens = meta.totalTokens
    return when (val runner = settings.runner) {
        is AgentRunnerSettings.Responses -> {
            val config = runner.providerConfig
            val info = modelResolver?.invoke(config.providerId, config.model)
                ?: modelCatalog.resolve(config.model)
            info.contextWindowTokenStatus(
                activeContextTokens = activeContextTokens,
                configuredAutoCompactionTokenLimit = settings.autoCompactionTokenLimit,
            )
        }

        is AgentRunnerSettings.Acp -> {
            val reportedWindow = meta.contextWindowTokens
            val effectiveWindow = reportedWindow?.let { it * DefaultEffectiveContextWindowPercent / 100L }
            ModelContextWindowTokenStatus(
                activeContextTokens = activeContextTokens,
                autoCompactionTokenLimit = null,
                effectiveContextWindow = effectiveWindow,
                tokensUntilCompaction = null,
            )
        }
    }
}

/**
 * Returns the remaining token budget before host-managed compaction, or `null` when unavailable
 * or for an ACP runner.
 */
public suspend fun KodexAgentState.tokensUntilCompaction(
    modelCatalog: OpenAiModelCatalogStore,
    modelResolver: ((providerId: String, model: OpenAiModelId) -> ModelInfo)? = null,
): Long? =
    contextWindowTokenStatus(modelCatalog, modelResolver)?.tokensUntilCompaction
