@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.provider

import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.admit
import io.github.stream29.kodex.app.settings.contract.admitLegacyResponses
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
import io.github.stream29.kodex.rpc.models.admit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock

private val <T> BoundSetting<T>.resolved: T? get() = (this as? BoundSetting.Resolved)?.value

internal val BoundSharedResources.defaultLlmProviderId: String?
    get() = when (val recorded = defaultRunner.resolved) {
        is Recorded.Current -> (recorded.value as? LlmConfig.Structured)?.providerId
        is Recorded.Legacy -> recorded.value.takeUnless { it.hasUnsetNestedChoice }?.providerId
        null -> null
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
        if (!manager.repository.isCurrent(caller, record)) return null
        return manager.writes.withLock {
            visibleLocked(id)?.takeIf(record::matchesForAdmission)?.let(resolve)
        }
    }

    private suspend fun defaultLlmProviderId(): String? = manager.bindSettings(caller).defaultLlmProviderId

    /** Resolves only the bound ID, pairing the current record, live store, and latest atomic snapshot. */
    public suspend fun resolveLlmExecutionTarget(providerId: String): ProviderExecutionTarget? = withCurrentProvider(providerId) {
        llmTargetLocked(it)
    }

    private fun llmTargetLocked(
        record: StoredProvider,
        expectedStore: OpenAiModelCatalogStore? = null,
        allowAwaitInitial: Boolean = expectedStore == null,
    ): ProviderExecutionTarget? {
        val providerId = record.id
        val target = record.toLlmExecutionTarget(manager.defaultChatGptBaseUrl, manager.defaultChatGptAccountBaseUrl)
            ?: return null
        val (store, snapshot) = manager.catalogManager.currentStoreAndSnapshot(providerId) ?: return null
        if (expectedStore != null && store !== expectedStore) return null
        val entry = manager.catalogEntry(record, snapshot, hasLiveStore = true)
        val status = entry.catalogStatus
        val initialPending = allowAwaitInitial && status.source == ModelCatalogSource.BuiltIn && status.lastAttempt == null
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
        allowAwaitInitial: Boolean = expectedStore == null,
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
        val initialPending = allowAwaitInitial && status.source == ModelCatalogSource.BuiltIn && status.lastAttempt == null
        return GeminiExecutionTarget(
            providerId = record.id,
            apiKey = apiKey,
            store = storeFlag,
            baseModels = entry.remoteModels,
            modelOverrides = record.modelOverrides,
            effectiveExtraModelIds = entry.effectiveExtraModelIds,
            extraModelMetadata = entry.extraModelMetadata,
            catalogIdentity = catalog,
            privateBindingGeneration = record.bindingGeneration,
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
        responsesOnly: Boolean = false,
    ): CreationCatalogResolution? {
        val id = providerId ?: defaultLlmProviderId() ?: return null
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
        recorded: Recorded<LlmConfig.Responses, FixedLegacyResponses>,
    ): LlmConfig.Responses? {
        val id = when (recorded) {
            is Recorded.Current -> recorded.value.providerId
            is Recorded.Legacy -> recorded.value.providerId
        }
        return manager.writes.withLock {
            val entry = creationCatalogResolutionLocked(id, responsesOnly = true)?.entry ?: return@withLock null
            when (recorded) {
                is Recorded.Current -> when (val admission = entry.admit(recorded.value)) {
                    is LlmAdmission.Ready -> admission.config as? LlmConfig.Responses
                    else -> null
                }
                is Recorded.Legacy -> when (val admission = entry.admitLegacyResponses(recorded.value)) {
                    is LlmAdmission.Ready -> admission.config
                    else -> null
                }
            }
        }
    }

    public suspend fun resolveGemini(config: LlmConfig.Gemini): LlmConfig.Gemini? = manager.writes.withLock {
        val entry = creationCatalogResolutionLocked(config.providerId)?.entry ?: return@withLock null
        when (val admission = entry.admit(config)) {
            is LlmAdmission.Ready -> admission.config as? LlmConfig.Gemini
            else -> null
        }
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
        val recorded = manager.bindSettings(caller).sessionTitle.resolved ?: return null
        val providerId = when (recorded) {
            is Recorded.Current -> recorded.value.providerId
            is Recorded.Legacy -> {
                if (recorded.value.reasoningEffort == SettingChoice.Unset) return null
                recorded.value.providerId
            }
        }
        return withCurrentProvider(providerId) { record ->
            val resolved = creationCatalogResolutionLocked(providerId, responsesOnly = false)
                ?: return@withCurrentProvider null
            val admission = when (recorded) {
                is Recorded.Current -> resolved.entry.admit(recorded.value)
                is Recorded.Legacy -> recorded.value.admit(resolved.entry)
            }
            val ready = when (admission) {
                is LlmAdmission.Ready -> admission
                else -> return@withCurrentProvider null
            }
            val config: LlmConfig.Structured = ready.config
            val rowSource = ready.row.source
            val executionTarget: SessionTitleExecutionTarget = when (config) {
                is LlmConfig.Responses ->
                    llmTargetLocked(record, resolved.store)?.let(SessionTitleExecutionTarget::Responses)
                is LlmConfig.Gemini ->
                    geminiTargetLocked(record, resolved.store)?.let(SessionTitleExecutionTarget::Gemini)
            } ?: return@withCurrentProvider null
            SessionTitleTarget(
                config = config,
                executionTarget = executionTarget,
                catalogIdentity = resolved.store,
                rowSource = rowSource,
            )
        }
    }

    /** A synchronous display lookup cannot choose another provider for a missing binding. */
    public fun resolveModel(providerId: String?, model: OpenAiModelId): ModelInfo {
        val entry = manager.providerCatalogs.value.firstOrNull { it.provider.id == providerId }
        return entry?.forCaller(caller)?.resolveModel(model) ?: ModelInfo(model, model.value)
    }
}
