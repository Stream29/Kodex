@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.provider

import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.exactCatalogRow
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.app.settings.contract.remoteModels
import io.github.stream29.kodex.app.settings.contract.resolveModel
import io.github.stream29.kodex.app.settings.contract.webSearchUnavailableReason
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.rpc.models.BoundSetting
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedRunnerDefault
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock

private val <T> BoundSetting<T>.resolved: T? get() = (this as? BoundSetting.Resolved)?.value

internal val BoundSharedResources.responsesDefault: SharedRunnerDefault.Responses?
    get() = (defaultRunner.resolved as? SharedRunnerDefault.Responses)?.takeUnless {
        it.reasoningEffort == SettingChoice.Unset || it.serviceTier == SettingChoice.Unset
    }

/** Creation catalog paired with its process-local store identity for post-suspend revalidation. */
public data class CreationCatalogResolution(
    public val entry: ProviderCatalogEntry,
    public val store: OpenAiModelCatalogStore,
)

public class ProviderExecutionResolver internal constructor(
    private val manager: ProviderManager,
    private val caller: UserContext,
) {
    private fun visibleLocked(id: String): StoredProvider? =
        manager.loadedRecords[id]?.takeIf { it.owner.isVisibleTo(caller) }

    // Notifications can trail a committed deletion or rotation. Never hold the cache mutex over JDBC.
    private suspend fun <T> withCurrentProvider(id: String, resolve: (StoredProvider) -> T?): T? {
        val record = manager.writes.withLock { visibleLocked(id) } ?: return null
        if (!manager.repository.isCurrent(caller, record.owner, id, record.generation)) return null
        return manager.writes.withLock {
            if (visibleLocked(id) != record) null else resolve(record)
        }
    }

    private suspend fun defaultRunner(): SharedRunnerDefault.Responses? = manager.bindSettings(caller).responsesDefault

    /** Resolves only the bound ID, pairing the current record, live store, and latest atomic snapshot. */
    public suspend fun resolveLlmExecutionTarget(providerId: String): ProviderExecutionTarget? = withCurrentProvider(providerId) {
        llmTargetLocked(it)
    }

    private fun llmTargetLocked(
        record: StoredProvider,
        expectedStore: OpenAiModelCatalogStore? = null,
    ): ProviderExecutionTarget? {
        val providerId = record.id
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
                    withCurrentProvider(providerId) {
                        manager.publishCatalogsLocked()
                        llmTargetLocked(it, store)
                    }
                }
            } else null,
        )
    }

    public suspend fun resolveGeminiExecutionTarget(providerId: String): GeminiExecutionTarget? = withCurrentProvider(providerId) {
        geminiTargetLocked(it)
    }

    private fun geminiTargetLocked(
        record: StoredProvider,
        expectedStore: OpenAiModelCatalogStore? = null,
    ): GeminiExecutionTarget? {
        val providerId = record.id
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
                    withCurrentProvider(providerId) {
                        manager.publishCatalogsLocked()
                        geminiTargetLocked(it, catalog)
                    }
                }
            } else null,
        )
    }

    public suspend fun resolveCreationCatalog(providerId: String?): ProviderCatalogEntry? =
        resolveCreationCatalogWithStore(providerId)?.entry

    public suspend fun resolveCreationCatalogWithStore(
        providerId: String?,
        responsesOnly: Boolean = providerId == null,
    ): CreationCatalogResolution? {
        val id = providerId ?: defaultRunner()?.providerId ?: return null
        return manager.writes.withLock { creationCatalogResolutionLocked(id, responsesOnly) }
    }

    public suspend fun revalidateCreationCatalog(
        providerId: String,
        expectedStore: OpenAiModelCatalogStore,
    ): ProviderCatalogEntry? = manager.writes.withLock {
        val record = visibleLocked(providerId) ?: return@withLock null
        if (!manager.isRecordLlmUsable(record)) return@withLock null
        val snapshot = manager.catalogManager.currentSnapshot(providerId, expectedStore) ?: return@withLock null
        manager.catalogEntry(record, snapshot, hasLiveStore = true).forCaller(caller)
    }

    private fun creationCatalogResolutionLocked(
        providerId: String,
        responsesOnly: Boolean = false,
    ): CreationCatalogResolution? {
        val record = visibleLocked(providerId) ?: return null
        if (responsesOnly && record.protocol == ProviderProtocol.GeminiInteractions) return null
        if (!manager.isRecordLlmUsable(record)) return null
        val (store, snapshot) = manager.catalogManager.currentStoreAndSnapshot(record.id) ?: return null
        val entry = manager.catalogEntry(record, snapshot, hasLiveStore = true).forCaller(caller) ?: return null
        return CreationCatalogResolution(entry = entry, store = store)
    }

    public suspend fun resolveResponses(
        previous: AgentProviderConfig.Responses?,
        patch: ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch,
    ): AgentProviderConfig.Responses? {
        val defaults = if (previous == null && patch.providerId == null) defaultRunner() else null
        val id = patch.providerId ?: previous?.providerId ?: defaults?.providerId ?: return null
        val inherited = defaults?.takeIf { patch.model == null || patch.model == it.model }
        return manager.writes.withLock {
            val entry = creationCatalogResolutionLocked(id, responsesOnly = true)?.entry ?: return@withLock null
            entry.chooseResponses(
                old = previous?.toSelection(),
                model = patch.model ?: previous?.takeIf { it.providerId == id }?.model ?: inherited?.model,
                reasoningEffort = patch.reasoningEffort ?: inherited?.reasoningEffort?.selectedValue,
                serviceTier = patch.serviceTier ?: inherited?.serviceTier?.selectedValue,
            )?.bind(id)
        }
    }

    public suspend fun resolveGemini(config: AgentProviderConfig.Gemini): AgentProviderConfig.Gemini? = manager.writes.withLock {
        creationCatalogResolutionLocked(config.providerId)?.entry?.chooseGemini(config.model, config.reasoningEffort)
    }

    public suspend fun resolveDefaultExecutionLlmProviderId(): String? =
        resolveCreationCatalog(null)?.provider?.id

    public suspend fun resolveWebSearchClient(onIncompatible: (String) -> Nothing): WebSearchTarget? {
        val context = currentCoroutineContext()
        fun reject(id: String, reason: String): Nothing {
            context.ensureActive()
            onIncompatible("No search request was sent. Web Search provider '$id': $reason")
        }
        fun targetLocked(id: String): Pair<StoredProvider, ProviderTarget> {
            val record = visibleLocked(id) ?: reject(id, "Provider unavailable.")
            if (ProviderCapability.WebSearch !in record.capabilities ||
                ProviderCapability.WebSearch !in record.protocol.maxCapabilities()
            ) reject(id, "Web search is disabled or unsupported.")
            val target = record.toProviderTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl)
                ?: reject(id, "Provider credentials are unavailable.")
            return record to target
        }
        val id = manager.bindSettings(caller).webSearchProvider.resolved ?: return null
        val store = withCurrentProvider(id) {
            context.ensureActive()
            targetLocked(id)
            manager.catalogManager.storeOrNull(id) ?: reject(id, "No active model catalog.")
        } ?: return null
        val current = manager.catalogManager.awaitForSearch(id, store)
        if (!current || manager.bindSettings(caller).webSearchProvider.resolved != id) {
            reject(id, "The route, connection or catalog refresh changed while waiting.")
        }
        return withCurrentProvider(id) {
            manager.publishCatalogsLocked()
            val (record, target) = targetLocked(id)
            val snapshot = manager.catalogManager.currentSnapshot(id, store)
                ?: reject(id, "The model catalog was replaced or retired.")
            val choice = snapshot.selectWebSearchModel(record.protocol, record.capabilities)
                ?: reject(id, "${snapshot.status.webSearchUnavailableReason()} Check 'provider models refresh $id'.")
            context.ensureActive()
            WebSearchTarget(target, choice.model, choice.effort)
        }
    }

    public suspend fun resolveImageClient(): Pair<ProviderTarget, String?>? {
        val id = manager.bindSettings(caller).imageProvider.resolved ?: return null
        val record = withCurrentProvider(id) { it } ?: return null
        if (ProviderCapability.Image !in record.capabilities) return null
        val target = record.toProviderTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl) ?: return null
        return target to record.imageModel
    }

    public suspend fun resolveSessionTitleTarget(): SessionTitleTarget? {
        val title = manager.bindSettings(caller).sessionTitle.resolved ?: return null
        if (title.reasoningEffort == SettingChoice.Unset) return null
        val (resolved, record) = withCurrentProvider(title.providerId) { record ->
            creationCatalogResolutionLocked(title.providerId, responsesOnly = true)?.let { it to record }
        } ?: return null
        val selection = resolved.entry.chooseResponses(
            model = title.model, reasoningEffort = title.reasoningEffort.selectedValue, forTitle = true,
        ) ?: return null
        val rowSource = resolved.entry.exactCatalogRow(selection.model)?.source ?: return null
        val target = record.toProviderTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl) ?: return null
        return SessionTitleTarget(
            target = target,
            selection = selection,
            catalogIdentity = resolved.store,
            rowSource = rowSource,
        )
    }

    /** A synchronous display lookup cannot choose another provider for a missing binding. */
    public fun resolveModel(providerId: String?, model: OpenAiModelId): ModelInfo {
        val entry = manager.providerCatalogs.value.firstOrNull { it.provider.id == providerId }
        return entry?.forCaller(caller)?.resolveModel(model) ?: ModelInfo(model, model.value)
    }
}
