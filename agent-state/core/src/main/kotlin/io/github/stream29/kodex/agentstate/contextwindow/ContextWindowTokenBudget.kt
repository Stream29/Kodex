package io.github.stream29.kodex.agentstate.contextwindow

import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.openai.DefaultEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.ModelContextWindowTokenStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.contextWindowTokenStatus
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore

/**
 * Calculates the current model-context status from one storage snapshot.
 *
 * - For `Responses` runners: resolves `runner.model` against [modelResolver] (defaulting to [modelCatalog]).
 * - For `Acp` runners: uses [LlmRequestMeta.Usage.contextWindowTokens] when present; auto-compaction
 *   limit is populated ONLY when `settings.autoCompactionTokenLimit != null` so Kodex never hijacks
 *   an external ACP agent's native context management.
 */
public suspend fun KodexAgentState.contextWindowTokenStatus(
    modelCatalog: OpenAiModelCatalogStore,
    modelResolver: ((providerId: String?, model: OpenAiModelId) -> ModelInfo)? = null,
): ModelContextWindowTokenStatus? {
    val snapshotIndex = storage.latestIndex()
    if (snapshotIndex < 0) {
        return null
    }
    val meta = storage.getLlmRequestMetaAtOrNull(snapshotIndex) ?: return null
    val settings = storage.getSettingsAt(snapshotIndex)
    val activeContextTokens = meta.totalTokens
    return when (val runner = settings.runner) {
        is AgentRunnerSettings.Responses -> {
            val info = modelResolver?.invoke(runner.providerId, runner.model)
                ?: modelCatalog.resolve(runner.model)
            info.contextWindowTokenStatus(
                activeContextTokens = activeContextTokens,
                configuredAutoCompactionTokenLimit = settings.autoCompactionTokenLimit,
            )
        }

        is AgentRunnerSettings.Acp -> {
            val reportedWindow = (meta as? LlmRequestMeta.Usage)?.contextWindowTokens
            val effectiveWindow = reportedWindow?.let { it * DefaultEffectiveContextWindowPercent / 100L }
            val explicitLimit = settings.autoCompactionTokenLimit
            val tokensUntilCompaction = explicitLimit?.let { limit ->
                (limit - activeContextTokens).coerceAtLeast(0L)
            }
            ModelContextWindowTokenStatus(
                activeContextTokens = activeContextTokens,
                autoCompactionTokenLimit = explicitLimit,
                effectiveContextWindow = effectiveWindow,
                tokensUntilCompaction = tokensUntilCompaction,
            )
        }
    }
}

/**
 * Returns the remaining token budget before automatic compaction, or `null` when unavailable
 * or (for ACP) when no explicit `autoCompactionTokenLimit` is configured.
 */
public suspend fun KodexAgentState.tokensUntilCompaction(
    modelCatalog: OpenAiModelCatalogStore,
    modelResolver: ((providerId: String?, model: OpenAiModelId) -> ModelInfo)? = null,
): Long? =
    contextWindowTokenStatus(modelCatalog, modelResolver)?.tokensUntilCompaction
