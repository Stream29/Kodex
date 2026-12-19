@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.provider

import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.builtInModels
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.models
import io.github.stream29.kodex.app.settings.contract.resolveModel
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.availableReasoningEfforts
import io.github.stream29.kodex.openai.builtInCatalog
import io.github.stream29.kodex.openai.exactModelOrNull
import io.github.stream29.kodex.openai.resolveModelInfo
import kotlinx.coroutines.sync.withLock

// Alpha Search support is verified independently of membership in the Responses catalog.
private val DeepSeekSearchModels = listOf(OpenAiModelId("deepseek-flash"), OpenAiModelId("deepseek-v4-pro"))

public class ProviderExecutionResolver internal constructor(private val manager: ProviderManager) {
    /** Resolves only the bound ID, even if another provider is available. */
    public suspend fun resolveLlmExecutionTarget(providerId: String): ProviderExecutionTarget? = manager.writes.withLock {
        val target = manager.loadedRecords[providerId]?.toLlmExecutionTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl)
            ?: return@withLock null
        val catalog = manager.catalogManager.snapshots.value[providerId] ?: return@withLock null
        target.copy(baseModels = catalog.models)
    }

    public suspend fun resolveGeminiExecutionTarget(providerId: String): GeminiExecutionTarget? = manager.writes.withLock {
        val record = manager.loadedRecords[providerId]
            ?.takeIf { it.protocol == ProviderProtocol.GeminiInteractions && ProviderCapability.Llm in it.capabilities }
            ?: return@withLock null
        val key = record.apiKey?.takeIf(String::isNotBlank) ?: return@withLock null
        GeminiExecutionTarget(
            providerId = record.id,
            apiKey = key,
            store = checkNotNull(record.geminiStore),
            baseModels = record.protocol.builtInModels(),
            modelOverrides = record.modelOverrides,
        )
    }

    public suspend fun resolveCreationCatalog(providerId: String?): ProviderCatalogEntry? = manager.writes.withLock {
        creationCatalog(providerId, responsesOnly = providerId == null)
    }

    private fun creationCatalog(providerId: String?, responsesOnly: Boolean = false): ProviderCatalogEntry? {
        fun StoredProvider.isUsable(): Boolean = if (protocol == ProviderProtocol.GeminiInteractions) {
            !responsesOnly && ProviderCapability.Llm in capabilities && !apiKey.isNullOrBlank()
        } else toLlmExecutionTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl) != null
        val record = (if (providerId != null) manager.loadedRecords[providerId]?.takeIf { it.isUsable() }
            else manager.loadedRecords.values.firstOrNull { it.isUsable() }) ?: return null
        if (record.protocol == ProviderProtocol.GeminiInteractions) {
            return manager.providerCatalogs.value.firstOrNull { it.provider.id == record.id }
        }
        val snapshot = manager.catalogManager.snapshots.value[record.id] ?: return null
        return ProviderCatalogEntry(record.toSummary(), snapshot.models, snapshot.status)
    }

    public suspend fun resolveResponses(
        previous: AgentProviderConfig.Responses?,
        patch: ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch,
    ): AgentProviderConfig.Responses? = manager.writes.withLock {
        val old = previous?.toSelection()
            ?: manager.settingsStore.settings.value.newSession.providerConfig as? AgentProviderSelection.Responses
        val entry = creationCatalog(patch.providerId ?: old?.providerId, responsesOnly = true) ?: return@withLock null
        entry.chooseResponses(
            old = old,
            model = patch.model ?: previous?.takeIf { it.providerId == entry.provider.id }?.model,
            reasoningEffort = patch.reasoningEffort,
            serviceTier = patch.serviceTier,
        )?.bind(entry.provider.id)
    }

    public suspend fun resolveGemini(config: AgentProviderConfig.Gemini): AgentProviderConfig.Gemini? = manager.writes.withLock {
        creationCatalog(config.providerId)?.chooseGemini(config.model)
    }

    public suspend fun resolveDefaultExecutionLlmProviderId(): String? = manager.writes.withLock {
        val preferred = (manager.settingsStore.settings.value.newSession.providerConfig as? AgentProviderSelection.Responses)?.providerId
        creationCatalog(preferred, responsesOnly = true)?.provider?.id
    }

    public suspend fun resolveWebSearchClient(onIncompatible: (String) -> Nothing): WebSearchTarget? = manager.writes.withLock {
        val id = manager.settingsStore.settings.value.toolRouting.webSearchProviderId ?: return@withLock null
        val record = manager.loadedRecords[id] ?: return@withLock null
        if (ProviderCapability.WebSearch !in record.capabilities) return@withLock null
        val target = record.toProviderTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl) ?: return@withLock null
        when (record.protocol) {
            ProviderProtocol.ChatGptOAuth -> WebSearchTarget(target, DefaultWebSearchModel, ReasoningEffort.Medium)
            ProviderProtocol.CodexApi, ProviderProtocol.GeminiInteractions -> null
            ProviderProtocol.DeepSeekResponses -> {
                val models = if (ProviderCapability.Llm in record.capabilities) {
                    manager.catalogManager.snapshots.value[id]?.models.orEmpty()
                } else target.protocol.builtInCatalog
                DeepSeekSearchModels.firstNotNullOfOrNull { model ->
                    val row = exactModelOrNull(models, model) ?: return@firstNotNullOfOrNull null
                    val effort = row.defaultReasoningLevel
                    if (effort is ReasoningEffort.Known && effort in row.availableReasoningEfforts(target.protocol)) {
                        WebSearchTarget(target, model, effort)
                    } else null
                } ?: onIncompatible("Web Search provider '$id' has no compatible model with a valid default reasoning effort.")
            }
        }
    }

    public suspend fun resolveImageClient(): Pair<ProviderTarget, String?>? = manager.writes.withLock {
        val id = manager.settingsStore.settings.value.toolRouting.imageProviderId ?: return@withLock null
        val record = manager.loadedRecords[id] ?: return@withLock null
        if (ProviderCapability.Image !in record.capabilities) return@withLock null
        val target = record.toProviderTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl) ?: return@withLock null
        target to record.imageModel
    }

    public suspend fun resolveSessionTitleTarget(): SessionTitleTarget? = manager.writes.withLock {
        val title = manager.settingsStore.settings.value.sessionTitle
        val id = title.providerId ?: return@withLock null
        val entry = creationCatalog(id) ?: return@withLock null
        val selection = entry.chooseResponses(
            model = title.model, reasoningEffort = title.reasoningEffort, forTitle = true,
        ) ?: return@withLock null
        val target = manager.loadedRecords[id]?.toProviderTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl)
            ?: return@withLock null
        SessionTitleTarget(target, selection)
    }

    public fun modelsForProvider(providerId: String?): List<ModelInfo> {
        val targetId = providerId ?: defaultCatalogProviderId() ?: return emptyList()
        return manager.providerCatalogs.value.firstOrNull { it.provider.id == targetId }?.models.orEmpty()
    }

    public fun resolveModel(providerId: String?, model: OpenAiModelId): ModelInfo {
        val targetId = providerId ?: defaultCatalogProviderId()
        if (targetId != null) {
            return manager.providerCatalogs.value.firstOrNull { it.provider.id == targetId }?.resolveModel(model)
                ?: resolveModelInfo(emptyList(), model)
        }
        return resolveModelInfo(BuiltInModelCatalog, model)
    }

    private fun defaultCatalogProviderId(): String? {
        val preferred = manager.settingsStore.settings.value.preferredLlmProviderId
        val entries = manager.providersFlow.value
        return entries.firstOrNull { it.id == preferred && ProviderCapability.Llm in it.capabilities }?.id
            ?: entries.firstOrNull { ProviderCapability.Llm in it.capabilities }?.id
    }
}
