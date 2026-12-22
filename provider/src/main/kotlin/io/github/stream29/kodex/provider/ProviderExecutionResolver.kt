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
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.geminiInteractionModels
import io.github.stream29.kodex.app.settings.contract.llmProviderFor
import io.github.stream29.kodex.app.settings.contract.resolveModel
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.availableReasoningEfforts
import io.github.stream29.kodex.openai.builtInCatalog
import io.github.stream29.kodex.openai.exactModelOrNull
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.resolveModelInfo
import io.github.stream29.kodex.rpc.models.BackendSettings
import kotlinx.coroutines.sync.withLock

// Alpha Search support is verified independently of membership in the Responses catalog.
private val DeepSeekSearchModels = listOf(OpenAiModelId("deepseek-flash"), OpenAiModelId("deepseek-v4-pro"))

/** No preferred LLM for ACP or automatic Responses selection. */
private val BackendSettings.preferredLlmProviderId: String?
    get() = when (val config = newSession.providerConfig) {
        is AgentProviderSelection.Responses -> config.providerId
        is AgentProviderConfig.Gemini -> config.providerId
        is AgentProviderConfig.Acp -> null
    }

public class ProviderExecutionResolver internal constructor(private val manager: ProviderManager) {
    /** Resolves only the bound ID, even if another provider is available. */
    public suspend fun resolveLlmExecutionTarget(providerId: String): ProviderExecutionTarget? = manager.writes.withLock {
        val target = manager.loadedRecords[providerId]?.toLlmExecutionTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl)
            ?: return@withLock null
        val catalog = manager.catalogManager.snapshots.value[providerId] ?: return@withLock null
        target.copy(baseModels = catalog.models)
    }

    public suspend fun resolveGeminiExecutionTarget(providerId: String): GeminiExecutionTarget? = manager.writes.withLock {
        geminiTargetLocked(providerId)
    }

    private fun geminiTargetLocked(
        providerId: String,
        expectedStore: OpenAiModelCatalogStore? = null,
    ): GeminiExecutionTarget? {
        val record = manager.loadedRecords[providerId] ?: return null
        if (record.protocol != ProviderProtocol.GeminiInteractions) return null
        val entry = creationCatalog(providerId) ?: return null
        val catalog = manager.catalogManager.storeOrNull(providerId) ?: return null
        if (expectedStore != null && catalog !== expectedStore) return null
        val status = entry.catalogStatus
        val initialPending = status.source == ModelCatalogSource.BuiltIn && status.lastAttempt == null
        return GeminiExecutionTarget(
            providerId = record.id,
            apiKey = record.apiKey ?: return null,
            store = record.geminiStore ?: return null,
            baseModels = entry.baseModels,
            modelOverrides = record.modelOverrides,
            catalogIdentity = catalog,
            initialModels = if (initialPending) geminiInteractionModels.values else emptyList(),
            awaitInitial = if (initialPending) {
                suspend {
                    manager.catalogManager.awaitInitial(providerId, catalog)
                    manager.writes.withLock { geminiTargetLocked(providerId, catalog) }
                }
            } else null,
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
            manager.publishCatalogsLocked()
            if (manager.catalogManager.storeOrNull(record.id) == null) return null
            return manager.providerCatalogs.value.llmProviderFor(record.id)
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
        creationCatalog(config.providerId)?.chooseGemini(config.model, config.reasoningEffort)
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

    /** @param providerId Exact provider ID, or null to select the preferred or first LLM provider. */
    public fun resolveModel(providerId: String?, model: OpenAiModelId): ModelInfo {
        val catalogs = manager.providerCatalogs.value
        if (providerId != null) {
            return catalogs.firstOrNull { it.provider.id == providerId }?.resolveModel(model)
                ?: resolveModelInfo(emptyList(), model)
        }
        val preferred = manager.settingsStore.settings.value.preferredLlmProviderId
        val entry = preferred?.let(catalogs::llmProviderFor) ?: catalogs.llmProviderFor(null)
        return entry?.resolveModel(model) ?: resolveModelInfo(BuiltInModelCatalog, model)
    }
}
