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
import io.github.stream29.kodex.app.settings.contract.exactCatalogRow
import io.github.stream29.kodex.app.settings.contract.llmProviderFor
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.app.settings.contract.remoteModels
import io.github.stream29.kodex.app.settings.contract.resolveModel
import io.github.stream29.kodex.app.settings.contract.webSearchUnavailableReason
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.rpc.models.BackendSettings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock

/** No preferred LLM for ACP or automatic Responses selection. */
private val BackendSettings.preferredLlmProviderId: String?
    get() = when (val config = newSession.providerConfig) {
        is AgentProviderSelection.Responses -> config.providerId
        is AgentProviderConfig.Gemini -> config.providerId
        is AgentProviderConfig.Acp -> null
    }

/** Creation catalog paired with its process-local store identity for post-suspend revalidation. */
public data class CreationCatalogResolution(
    public val entry: ProviderCatalogEntry,
    public val store: OpenAiModelCatalogStore,
)

public class ProviderExecutionResolver internal constructor(private val manager: ProviderManager) {
    /** Resolves only the bound ID, pairing the current record, live store, and latest atomic snapshot. */
    public suspend fun resolveLlmExecutionTarget(providerId: String): ProviderExecutionTarget? = manager.writes.withLock {
        llmTargetLocked(providerId)
    }

    private fun llmTargetLocked(
        providerId: String,
        expectedStore: OpenAiModelCatalogStore? = null,
    ): ProviderExecutionTarget? {
        val record = manager.loadedRecords[providerId] ?: return null
        val target = record.toLlmExecutionTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl)
            ?: return null
        val (store, snapshot) = manager.catalogManager.currentStoreAndSnapshot(providerId) ?: return null
        if (expectedStore != null && store !== expectedStore) return null
        val entry = manager.catalogEntry(record, snapshot, hasLiveStore = true)
        val status = entry.catalogStatus
        val initialPending = status.source == ModelCatalogSource.BuiltIn && status.lastAttempt == null
        return target.copy(
            baseModels = entry.remoteModels,
            effectiveExtraModelIds = entry.effectiveExtraModelIds,
            extraModelMetadata = entry.extraModelMetadata,
            catalogIdentity = store,
            awaitInitial = if (initialPending) {
                suspend {
                    manager.catalogManager.awaitInitial(providerId, store)
                    manager.writes.withLock {
                        manager.publishCatalogsLocked()
                        llmTargetLocked(providerId, store)
                    }
                }
            } else null,
        )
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
        if (ProviderCapability.Llm !in record.capabilities) return null
        val apiKey = record.apiKey?.takeIf(String::isNotBlank) ?: return null
        val storeFlag = record.geminiStore ?: return null
        val (catalog, snapshot) = manager.catalogManager.currentStoreAndSnapshot(providerId) ?: return null
        if (expectedStore != null && catalog !== expectedStore) return null
        val entry = manager.catalogEntry(record, snapshot, hasLiveStore = true)
        val status = entry.catalogStatus
        val initialPending = status.source == ModelCatalogSource.BuiltIn && status.lastAttempt == null
        return GeminiExecutionTarget(
            providerId = record.id,
            apiKey = apiKey,
            store = storeFlag,
            baseModels = entry.remoteModels,
            modelOverrides = record.modelOverrides,
            effectiveExtraModelIds = entry.effectiveExtraModelIds,
            extraModelMetadata = entry.extraModelMetadata,
            catalogIdentity = catalog,
            awaitInitial = if (initialPending) {
                suspend {
                    manager.catalogManager.awaitInitial(providerId, catalog)
                    manager.writes.withLock {
                        manager.publishCatalogsLocked()
                        geminiTargetLocked(providerId, catalog)
                    }
                }
            } else null,
        )
    }

    public suspend fun resolveCreationCatalog(providerId: String?): ProviderCatalogEntry? = manager.writes.withLock {
        creationCatalogResolutionLocked(providerId, responsesOnly = providerId == null)?.entry
    }

    public suspend fun resolveCreationCatalogWithStore(
        providerId: String?,
        responsesOnly: Boolean = providerId == null,
    ): CreationCatalogResolution? = manager.writes.withLock {
        creationCatalogResolutionLocked(providerId, responsesOnly = responsesOnly)
    }

    public suspend fun revalidateCreationCatalog(
        providerId: String,
        expectedStore: OpenAiModelCatalogStore,
    ): ProviderCatalogEntry? = manager.writes.withLock {
        val record = manager.loadedRecords[providerId] ?: return@withLock null
        if (!manager.isRecordLlmUsable(record)) return@withLock null
        val snapshot = manager.catalogManager.currentSnapshot(providerId, expectedStore) ?: return@withLock null
        manager.catalogEntry(record, snapshot, hasLiveStore = true)
    }

    private fun creationCatalogResolutionLocked(
        providerId: String?,
        responsesOnly: Boolean = false,
    ): CreationCatalogResolution? {
        fun StoredProvider.isUsable(): Boolean =
            (!responsesOnly || protocol != ProviderProtocol.GeminiInteractions) && manager.isRecordLlmUsable(this)
        val record = (if (providerId != null) manager.loadedRecords[providerId]?.takeIf { it.isUsable() }
            else manager.loadedRecords.values.firstOrNull { it.isUsable() }) ?: return null
        val (store, snapshot) = manager.catalogManager.currentStoreAndSnapshot(record.id) ?: return null
        val entry = manager.catalogEntry(record, snapshot, hasLiveStore = true)
        return CreationCatalogResolution(entry = entry, store = store)
    }

    public suspend fun resolveResponses(
        previous: AgentProviderConfig.Responses?,
        patch: ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch,
    ): AgentProviderConfig.Responses? = manager.writes.withLock {
        val old = previous?.toSelection()
            ?: manager.settingsStore.settings.value.newSession.providerConfig as? AgentProviderSelection.Responses
        val entry = creationCatalogResolutionLocked(patch.providerId ?: old?.providerId, responsesOnly = true)?.entry
            ?: return@withLock null
        val effectiveOld = if (previous == null && patch.providerId == null && old?.providerId == null) {
            old?.copy(providerId = entry.provider.id)
        } else {
            old
        }
        entry.chooseResponses(
            old = effectiveOld,
            model = patch.model ?: previous?.takeIf { it.providerId == entry.provider.id }?.model,
            reasoningEffort = patch.reasoningEffort,
            serviceTier = patch.serviceTier,
        )?.bind(entry.provider.id)
    }

    public suspend fun resolveGemini(config: AgentProviderConfig.Gemini): AgentProviderConfig.Gemini? = manager.writes.withLock {
        creationCatalogResolutionLocked(config.providerId)?.entry?.chooseGemini(config.model, config.reasoningEffort)
    }

    public suspend fun resolveDefaultExecutionLlmProviderId(): String? = manager.writes.withLock {
        val preferred = (manager.settingsStore.settings.value.newSession.providerConfig as? AgentProviderSelection.Responses)?.providerId
        creationCatalogResolutionLocked(preferred, responsesOnly = true)?.entry?.provider?.id
    }

    public suspend fun resolveWebSearchClient(onIncompatible: (String) -> Nothing): WebSearchTarget? {
        val context = currentCoroutineContext()
        fun reject(id: String, reason: String): Nothing {
            context.ensureActive()
            onIncompatible("No search request was sent. Web Search provider '$id': $reason")
        }
        fun targetLocked(id: String): Pair<StoredProvider, ProviderTarget> {
            val record = manager.loadedRecords[id] ?: reject(id, "Provider no longer exists.")
            if (ProviderCapability.WebSearch !in record.capabilities ||
                ProviderCapability.WebSearch !in record.protocol.maxCapabilities()
            ) reject(id, "Web search is disabled or unsupported.")
            val target = record.toProviderTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl)
                ?: reject(id, "Provider credentials are unavailable.")
            return record to target
        }
        val (id, store) = manager.writes.withLock {
            context.ensureActive()
            val routed = manager.settingsStore.settings.value.toolRouting.webSearchProviderId ?: return null
            targetLocked(routed)
            routed to (manager.catalogManager.storeOrNull(routed) ?: reject(routed, "No active model catalog."))
        }
        val current = manager.catalogManager.awaitForSearch(id, store)
        return manager.writes.withLock {
            manager.publishCatalogsLocked()
            if (!current || manager.settingsStore.settings.value.toolRouting.webSearchProviderId != id) {
                reject(id, "The route, connection or catalog refresh changed while waiting.")
            }
            val (record, target) = targetLocked(id)
            val snapshot = manager.catalogManager.currentSnapshot(id, store)
                ?: reject(id, "The model catalog was replaced or retired.")
            val choice = snapshot.selectWebSearchModel(record.protocol, record.capabilities)
                ?: reject(id, "${snapshot.status.webSearchUnavailableReason()} Check 'provider models refresh $id'.")
            context.ensureActive()
            WebSearchTarget(target, choice.model, choice.effort)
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
        val resolved = creationCatalogResolutionLocked(id, responsesOnly = true) ?: return@withLock null
        val selection = resolved.entry.chooseResponses(
            model = title.model, reasoningEffort = title.reasoningEffort, forTitle = true,
        ) ?: return@withLock null
        val rowSource = resolved.entry.exactCatalogRow(selection.model)?.source ?: return@withLock null
        val target = manager.loadedRecords[id]?.toProviderTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl)
            ?: return@withLock null
        SessionTitleTarget(
            target = target,
            selection = selection,
            catalogIdentity = resolved.store,
            rowSource = rowSource,
        )
    }

    /** @param providerId Exact provider ID, or null to select the preferred or first LLM provider. */
    public fun resolveModel(providerId: String?, model: OpenAiModelId): ModelInfo {
        val catalogs = manager.providerCatalogs.value
        if (providerId != null) {
            return catalogs.firstOrNull { it.provider.id == providerId }?.resolveModel(model)
                ?: ModelInfo(model, model.value)
        }
        val preferred = manager.settingsStore.settings.value.preferredLlmProviderId
        val entry = preferred?.let(catalogs::llmProviderFor) ?: catalogs.llmProviderFor(null)
        return entry?.resolveModel(model) ?: ModelInfo(model, model.value)
    }
}
