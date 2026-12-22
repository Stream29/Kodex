@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.provider

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.builtInModels
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.models
import io.github.stream29.kodex.app.settings.contract.responsesProviderFor
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.backend.http.providerDenial
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageStore
import io.github.stream29.kodex.openai.accountusage.ownedCodexAccountUsageStore
import io.github.stream29.kodex.openai.accountusage.sameCodexUsageAccount
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.enrichModelCatalog
import io.github.stream29.kodex.openai.modelcatalog.MultiProviderModelCatalogManager
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedMultiProviderModelCatalogManager
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The settings owner applies the pure merge against the current durable revision. */
public interface ToolRoutingConfigPort {
    public val settings: StateFlow<BackendSettings>
    public suspend fun update(
        transform: (current: BackendSettings, persisted: Boolean) -> BackendSettings,
    ): BackendSettings
}

internal val BackendSettings.preferredLlmProviderId: String?
    get() = when (val config = newSession.providerConfig) {
        is AgentProviderSelection.Responses -> config.providerId
        is AgentProviderConfig.Gemini -> config.providerId
        is AgentProviderConfig.Acp -> null
    }

private val ProviderStoreLogger = KotlinLogging.logger {}
public const val DefaultChatGptBaseUrl: String = "https://chatgpt.com/backend-api/codex"
public const val DefaultChatGptAccountBaseUrl: String = "https://chatgpt.com/backend-api"

/**
 * Unified multi-provider registry, OAuth token refresh manager, per-provider model catalog owner,
 * per-provider account usage owner, and atomic settings reference closure coordinator.
 */
public class ProviderManager(
    owner: CoroutineScope,
    private val repository: ProviderStore,
    internal val settingsStore: ToolRoutingConfigPort,
    private val loginClient: OpenAiLoginClient,
    private val openAiClient: OpenAiClient,
    private val clock: Clock = Clock.System,
    internal val defaultChatGptBaseUrl: String = DefaultChatGptBaseUrl,
    internal val defaultChatGptAccountBaseUrl: String = DefaultChatGptAccountBaseUrl,
    private val waitMaintenance: suspend () -> Unit = { delay(1.minutes) },
) : AutoCloseable {
    internal val childScope = owner.supervisorChildScope()
    internal val writes = Mutex()
    private val providerMutations = Mutex()
    internal val usageResetMutex = Mutex()
    internal val loadedRecords = linkedMapOf<String, StoredProvider>()
    private data class ReconciledRemoteCatalog(
        val store: OpenAiModelCatalogStore,
        val baseModels: List<ModelInfo>,
    )

    private enum class PendingRemoteReconcile {
        None,
        TitleOnly,
        Full,
    }

    private val reconciledRemoteCatalogByProvider = mutableMapOf<String, ReconciledRemoteCatalog>()

    private val mutableProviders = MutableStateFlow<List<ProviderSummary>>(emptyList())
    public val providersFlow: StateFlow<List<ProviderSummary>> = mutableProviders.asStateFlow()

    internal val mutableDefaultModels = MutableStateFlow<List<ModelInfo>>(emptyList())
    internal val mutableDefaultCatalogStatus = MutableStateFlow(
        ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = 0),
    )

    internal val catalogManager: MultiProviderModelCatalogManager =
        childScope.ownedMultiProviderModelCatalogManager(openAiClient)

    internal class ManagedUsage(
        val targetFlow: MutableStateFlow<ProviderTarget>,
        val store: CodexAccountUsageStore,
    )

    internal val usageStores = ConcurrentHashMap<String, ManagedUsage>()

    private val mutableProviderCatalogs = MutableStateFlow<List<ProviderCatalogEntry>>(emptyList())
    internal val providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = mutableProviderCatalogs.asStateFlow()

    public val execution: ProviderExecutionResolver = ProviderExecutionResolver(this)
    public val catalog: ProviderCatalogAndUsage = ProviderCatalogAndUsage(this)
    public fun list(): List<ProviderSummary> = providersFlow.value

    public suspend fun start() {
        providerMutations.withLock {
            loadAndSyncProviders()
            reconcileSettingsReferences()
        }
        childScope.launch {
            combine(catalogManager.snapshots, settingsStore.settings) { _, _ -> Unit }.collect {
                // Re-read both sources under the same lock: a queued emission may predate a key rotation.
                val pending = writes.withLock {
                    publishCatalogsLocked()
                    pendingRemoteCatalogReconcileLocked()
                }
                if (pending != PendingRemoteReconcile.None) {
                    try {
                        providerMutations.withLock {
                            val stillPending = writes.withLock {
                                publishCatalogsLocked()
                                pendingRemoteCatalogReconcileLocked()
                            }
                            when (stillPending) {
                                PendingRemoteReconcile.Full -> reconcileSettingsReferences()
                                PendingRemoteReconcile.TitleOnly -> reconcileSettingsReferences(titleOnly = true)
                                PendingRemoteReconcile.None -> Unit
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        ProviderStoreLogger.warn(
                            credentialFailure("Reconciling settings after remote model catalog load", failure),
                        ) {
                            "Keeping catalog listener active; remote catalog reconcile will retry on the next update."
                        }
                    }
                }
            }
        }
        childScope.launch {
            while (currentCoroutineContext().isActive) {
                try {
                    refreshAllDueOAuth()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    ProviderStoreLogger.warn(credentialFailure("Provider OAuth maintenance sweep failed", failure)) {
                        "Retrying provider maintenance next cycle."
                    }
                }
                waitMaintenance()
            }
        }
    }

    internal fun publishCatalogsLocked() {
        val snapshots = catalogManager.snapshots.value
        val entries = loadedRecords.values.map { record ->
            val snapshot = snapshots[record.id]
            val base = snapshot?.models ?: if (ProviderCapability.Llm in record.capabilities) {
                enrichModelCatalog(
                    record.protocol.builtInModels(), record.extraModelIds,
                    enrichWithBuiltIn = record.protocol != ProviderProtocol.DeepSeekResponses &&
                        record.protocol != ProviderProtocol.GeminiInteractions,
                )
            } else emptyList()
            ProviderCatalogEntry(
                record.toSummary(), base,
                snapshot?.status ?: ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = base.size),
            )
        }
        mutableProviderCatalogs.value = entries
        val preferred = settingsStore.settings.value.preferredLlmProviderId
        val llms = entries.filter { ProviderCapability.Llm in it.provider.capabilities }
        val chosen = llms.firstOrNull { it.provider.id == preferred } ?: llms.firstOrNull()
        mutableDefaultModels.value = chosen?.models.orEmpty()
        mutableDefaultCatalogStatus.value = chosen?.catalogStatus
            ?: ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = 0)
    }

    private fun pendingRemoteCatalogReconcileLocked(): PendingRemoteReconcile {
        val entries = mutableProviderCatalogs.value
        val needsFull = entries.any { entry ->
            if (entry.catalogStatus.source != ModelCatalogSource.Remote) return@any false
            val store = catalogManager.storeOrNull(entry.provider.id) ?: return@any false
            reconciledRemoteCatalogByProvider[entry.provider.id]?.store !== store
        }
        if (needsFull) return PendingRemoteReconcile.Full

        val title = settingsStore.settings.value.sessionTitle
        val titleProviderId = title.providerId
        if (titleProviderId != null) {
            val titleEntry = entries.firstOrNull { it.provider.id == titleProviderId }
            if (titleEntry != null && titleEntry.catalogStatus.source == ModelCatalogSource.Remote) {
                val store = catalogManager.storeOrNull(titleProviderId)
                val recorded = reconciledRemoteCatalogByProvider[titleProviderId]
                if (
                    store != null &&
                    (recorded == null || recorded.store !== store || recorded.baseModels != titleEntry.baseModels) &&
                    reconcileSessionTitle(entries, title, bindFirstTitle = false) != title
                ) {
                    return PendingRemoteReconcile.TitleOnly
                }
            }
        }

        for (entry in entries) {
            if (entry.catalogStatus.source != ModelCatalogSource.Remote) continue
            val store = catalogManager.storeOrNull(entry.provider.id) ?: continue
            val recorded = reconciledRemoteCatalogByProvider[entry.provider.id] ?: continue
            if (recorded.store === store && recorded.baseModels != entry.baseModels) {
                reconciledRemoteCatalogByProvider[entry.provider.id] = ReconciledRemoteCatalog(store, entry.baseModels)
            }
        }
        return PendingRemoteReconcile.None
    }

    public suspend fun getProviderRecord(providerId: String): StoredProvider? = writes.withLock {
        loadedRecords[providerId]
    }

    public suspend fun defaultLlmProviderId(): String? = writes.withLock {
        val configured = settingsStore.settings.value.preferredLlmProviderId
        if (configured != null && loadedRecords[configured]?.let { ProviderCapability.Llm in it.capabilities } == true) {
            return@withLock configured
        }
        loadedRecords.values.firstOrNull { ProviderCapability.Llm in it.capabilities }?.id
    }

    public suspend fun validateSettingsChange(
        before: BackendSettings,
        settings: BackendSettings,
        acpEnvironment: suspend (String) -> String?,
    ): BackendSettings {
        val catalogs = providerCatalogs.value
        val entries = catalogs.associateBy { it.provider.id }
        fun invalid(message: String): Nothing = throw globalRejection(BusinessErrorCode.INVALID_SETTINGS, message)
        fun checkRoute(old: String?, id: String?, capability: ProviderCapability) {
            if (old != id && id != null && entries[id]?.provider?.capabilities?.contains(capability) != true) {
                invalid("Provider '$id' does not have $capability enabled.")
            }
        }
        checkRoute(before.toolRouting.webSearchProviderId, settings.toolRouting.webSearchProviderId, ProviderCapability.WebSearch)
        checkRoute(before.toolRouting.imageProviderId, settings.toolRouting.imageProviderId, ProviderCapability.Image)
        var selection = settings.newSession.providerConfig
        val changed = selection != before.newSession.providerConfig
        when (val candidate = selection) {
            is AgentProviderConfig.Acp -> if (changed || settings.newSession.defaultEnvironmentId != before.newSession.defaultEnvironmentId) {
                val environment = acpEnvironment(candidate.clientConfigId)
                if (environment == null || environment != settings.newSession.defaultEnvironmentId) {
                    invalid("The default session environment must match the environment of ACP client profile '${candidate.clientConfigId}'.")
                }
            }
            is AgentProviderSelection.Responses -> if (changed) {
                val target = catalogs.responsesProviderFor(candidate.providerId)
                if (target != null) {
                    val chosen = target.chooseResponses(
                        model = candidate.model,
                        reasoningEffort = candidate.reasoningEffort,
                        serviceTier = candidate.serviceTier,
                    ) ?: invalid("Invalid new session provider, model, reasoning effort or service tier.")
                    selection = if (candidate.providerId == null) chosen.copy(providerId = null) else chosen
                } else if (candidate.providerId != null) {
                    invalid("Invalid new session provider, model, reasoning effort or service tier.")
                }
            }
            is AgentProviderConfig.Gemini -> if (changed) {
                selection = entries[candidate.providerId]?.chooseGemini(candidate.model)
                    ?: invalid("Invalid Gemini Interactions provider or model.")
            }
        }
        val title = settings.sessionTitle
        val normalizedTitle = if (title != before.sessionTitle && title.providerId != null) {
            val choice = entries[title.providerId]?.chooseResponses(
                model = title.model, reasoningEffort = title.reasoningEffort, forTitle = true,
            ) ?: invalid("Invalid session title provider, model or reasoning effort.")
            title.copy(reasoningEffort = choice.reasoningEffort)
        } else title
        return settings.copy(newSession = settings.newSession.copy(providerConfig = selection), sessionTitle = normalizedTitle)
    }

    // --- OAuth Lifecycle ---

    public suspend fun validateLoginTarget(target: OpenAiOAuthTarget) {
        childScope.ensureActive()
        when (target) {
            is OpenAiOAuthTarget.CreateNew -> {
                val explicitLabel = target.label?.trim()
                if (explicitLabel != null && repository.findByLabel(explicitLabel) != null) {
                    throw globalRejection(
                        BusinessErrorCode.CREDENTIAL_LABEL_CONFLICT,
                        "A provider named '$explicitLabel' already exists.",
                    )
                }
            }
            is OpenAiOAuthTarget.Relogin -> {
                val existing = repository.findById(target.credentialId)
                if (existing == null || existing.protocol != ProviderProtocol.ChatGptOAuth) {
                    throw globalRejection(
                        BusinessErrorCode.CREDENTIAL_NOT_FOUND,
                        "ChatGPT OAuth provider '${target.credentialId}' does not exist.",
                    )
                }
            }
        }
    }

    public suspend fun commitOAuthLogin(
        target: OpenAiOAuthTarget,
        tokens: OpenAiSubscriptionTokens,
    ): StoredProvider = providerMutations.withLock {
        childScope.ensureActive()
        currentCoroutineContext().ensureActive()
        val hadResponsesLlmBefore = repository.hasResponsesLlmProvider()
        val now = clock.now()
        val payload = CredentialWritePayload.fromTokens(tokens, now)
        val committed = when (target) {
            is OpenAiOAuthTarget.CreateNew -> createOAuthWithResolvedLabel(target.label?.trim(), payload, now)
            is OpenAiOAuthTarget.Relogin -> repository.commitOAuthRelogin(target.credentialId, payload, now)
                ?: throw IllegalStateException("The target OAuth provider no longer exists.")
        }
        loadAndSyncProviders()
        reconcileSettingsReferences(bindFirstTitle = !hadResponsesLlmBefore)
        committed
    }

    // --- CRUD & Connection Testing ---

    /** One discriminated request covers Codex API, DeepSeek Responses and Gemini Interactions. */
    public suspend fun upsertApiKey(request: UpsertApiKeyProviderRequest): ProviderSummary = providerMutations.withLock {
        childScope.ensureActive()
        val hadResponsesLlmBefore = repository.hasResponsesLlmProvider()
        val result = repository.upsertApiKey(request, clock.now())
        val record = unwrapMutation(result, request.id ?: request.label)
        loadAndSyncProviders()
        reconcileSettingsReferences(bindFirstTitle = !hadResponsesLlmBefore)
        record.toSummary()
    }

    public suspend fun update(request: UpdateProviderRequest): ProviderSummary = providerMutations.withLock {
        childScope.ensureActive()
        val hadResponsesLlmBefore = repository.hasResponsesLlmProvider()
        val result = repository.updateProvider(request, clock.now())
        val record = unwrapMutation(result, request.id)
        loadAndSyncProviders()
        reconcileSettingsReferences(bindFirstTitle = !hadResponsesLlmBefore)
        record.toSummary()
    }

    public suspend fun delete(providerId: String): Boolean = providerMutations.withLock {
        childScope.ensureActive()
        if (providerId.isBlank()) return false
        val deleted = repository.delete(providerId)
        loadAndSyncProviders()
        reconcileSettingsReferences()
        deleted
    }

    private suspend fun ProviderStore.hasResponsesLlmProvider(): Boolean =
        listAll().any { ProviderCapability.Llm in it.capabilities && it.protocol.responsesProtocol != null }

    public suspend fun testConnection(providerId: String): TestProviderConnectionResult {
        childScope.ensureActive()
        val record = writes.withLock { loadedRecords[providerId] }
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
        if (record.protocol == ProviderProtocol.GeminiInteractions) {
            return TestProviderConnectionResult(
                ok = false,
                message = "Gemini Interactions uses a built-in model catalog. Start a Gemini session to verify the key.",
            )
        }
        val target = record.toProviderTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl)
            ?: return TestProviderConnectionResult(
                ok = false,
                message = "Provider credentials are unavailable or need re-authentication.",
            )
        val started = TimeSource.Monotonic.markNow()
        val response = try {
            openAiClient.fetchModelCatalog(target = target)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw credentialFailure("Contacting provider /models endpoint", failure)
        }
        return when (val result = response) {
            is OpenAiModelCatalogFetchResult.Success -> {
                TestProviderConnectionResult(
                    ok = true,
                    modelCount = result.response.models.size,
                    latencyMs = started.elapsedNow().inWholeMilliseconds,
                    message = "Connected (${result.response.models.size} models).",
                )
            }
            is OpenAiModelCatalogFetchResult.HttpFailure -> {
                TestProviderConnectionResult(
                    ok = false,
                    latencyMs = started.elapsedNow().inWholeMilliseconds,
                    message = requireNotNull(providerDenial(
                        "Provider /models ${result.diagnostic?.reason ?: "request rejected"}", result.statusCode,
                        result.diagnostic?.errorCode, result.diagnostic?.errorType, result.diagnostic?.errorMessage,
                    ).message),
                )
            }
            is OpenAiModelCatalogFetchResult.TransportFailure -> {
                TestProviderConnectionResult(
                    ok = false,
                    latencyMs = started.elapsedNow().inWholeMilliseconds,
                    message = requireNotNull(providerDenial(
                        if (result.timedOut) "Connection timed out." else "Transport error contacting provider.",
                        null, null, null, result.detail,
                    ).message),
                )
            }
            OpenAiModelCatalogFetchResult.DecodeFailure -> {
                TestProviderConnectionResult(
                    ok = false,
                    latencyMs = started.elapsedNow().inWholeMilliseconds,
                    message = "Provider /models response could not be decoded.",
                )
            }
        }
    }

    // --- Sync, OAuth Refresh & Settings Closure ---

    public suspend fun syncFromRepository() {
        providerMutations.withLock { loadAndSyncProviders() }
    }

    // Hold providerMutations from the read through publication so an older sweep cannot undo a login.
    private suspend fun loadAndSyncProviders(): List<StoredProvider> {
        childScope.ensureActive()
        val rows = repository.listAll()
        val catalogConfigs = mutableListOf<ProviderCatalogConfig>()
        val removedUsageStores = mutableListOf<CodexAccountUsageStore>()
        writes.withLock {
            childScope.ensureActive()
            if (rows == loadedRecords.values.toList()) {
                return rows
            }
            loadedRecords.clear()
            rows.forEach { loadedRecords[it.id] = it }

            val targets = rows.associate { record ->
                record.id to record.toProviderTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl)
            }
            for (existingId in usageStores.keys.toList()) {
                if (targets[existingId] == null || loadedRecords[existingId]?.protocol != ProviderProtocol.ChatGptOAuth) {
                    usageStores.remove(existingId)?.store?.let(removedUsageStores::add)
                }
            }

            for (record in rows) {
                val target = targets[record.id] ?: continue
                if (ProviderCapability.Llm in record.capabilities) {
                    catalogConfigs += ProviderCatalogConfig(
                        providerId = record.id,
                        target = target,
                        extraModelIds = record.extraModelIds,
                        enrichWithBuiltIn = record.protocol != ProviderProtocol.DeepSeekResponses,
                        fallbackModels = record.protocol.builtInModels(),
                    )
                }
                if (record.protocol == ProviderProtocol.ChatGptOAuth) {
                    val existing = usageStores[record.id]
                    if (existing != null && existing.targetFlow.value.sameCodexUsageAccount(target)) {
                        existing.targetFlow.value = target
                    } else {
                        existing?.store?.let(removedUsageStores::add)
                        val targetFlow = MutableStateFlow(target)
                        val store = childScope.ownedCodexAccountUsageStore(openAiClient, targetFlow)
                        usageStores[record.id] = ManagedUsage(targetFlow, store)
                    }
                }
            }
            // Synchronize usageStores and model catalogs before publishing provider summaries so
            // downstream readers never observe a newly added provider before its stores exist.
            catalogManager.syncProviders(catalogConfigs)
            reconciledRemoteCatalogByProvider.entries.removeAll { (id, catalog) ->
                catalogManager.storeOrNull(id) !== catalog.store
            }
            publishCatalogsLocked()
            mutableProviders.value = mutableProviderCatalogs.value.map { it.provider }
        }
        removedUsageStores.forEach { runCatching { it.close() } }
        return rows
    }

    /**
     * Enforces Section 2.1 reference closure atomically:
     * - `toolRouting.webSearchProviderId` / `imageProviderId` -> `null` when provider deleted or capability disabled
     * - Title provider ID -> `null` when deleted, LLM capability disabled, or authoritative remote catalog removes the bound model/effort
     * - Responses new-session provider ID -> preserves persisted Automatic (`null`), initializes only when unpersisted (`revision == 0`), and falls back on broken explicit bindings
     * - Deleted Gemini defaults -> another Gemini if available, otherwise normal Responses defaults
     */
    private suspend fun reconcileSettingsReferences(
        bindFirstTitle: Boolean = false,
        titleOnly: Boolean = false,
    ) {
        val (entries, readyRemoteCatalogs) = writes.withLock {
            val currentEntries = mutableProviderCatalogs.value
            val remoteCatalogs = buildMap<String, ReconciledRemoteCatalog> {
                for (entry in currentEntries) {
                    if (entry.catalogStatus.source != ModelCatalogSource.Remote) continue
                    val store = catalogManager.storeOrNull(entry.provider.id) ?: continue
                    put(entry.provider.id, ReconciledRemoteCatalog(store, entry.baseModels))
                }
            }
            currentEntries to remoteCatalogs
        }
        val snapshot = if (titleOnly) emptyMap() else entries.associate { it.provider.id to it.provider }
        val llms = if (titleOnly) emptyList() else entries.filter { ProviderCapability.Llm in it.provider.capabilities }

        settingsStore.update { current, persisted ->
            val validSessionTitle = reconcileSessionTitle(entries, current.sessionTitle, bindFirstTitle)
            if (titleOnly) {
                return@update current.copy(sessionTitle = validSessionTitle)
            }
            val validWebSearch = current.toolRouting.webSearchProviderId?.takeIf { id ->
                snapshot[id]?.let { ProviderCapability.WebSearch in it.capabilities } == true
            }
            val validImage = current.toolRouting.imageProviderId?.takeIf { id ->
                snapshot[id]?.let { ProviderCapability.Image in it.capabilities } == true
            }
            val currentProvider = current.newSession.providerConfig
            val validNewSession = when (currentProvider) {
                is AgentProviderSelection.Responses -> reconcileResponsesSelection(
                    entries = entries,
                    current = currentProvider,
                    persisted = persisted,
                )
                is AgentProviderConfig.Gemini -> llms.firstOrNull { it.provider.id == currentProvider.providerId }
                    ?.chooseGemini(currentProvider.model) ?: llms.firstNotNullOfOrNull { it.chooseGemini() }
                    ?: llms.firstNotNullOfOrNull { it.chooseResponses() }
                    ?: KodexNewSessionSettings().providerConfig
                is AgentProviderConfig.Acp -> currentProvider
            }

            current.copy(
                toolRouting = current.toolRouting.copy(
                    webSearchProviderId = validWebSearch,
                    imageProviderId = validImage,
                ),
                newSession = current.newSession.copy(providerConfig = validNewSession),
                sessionTitle = validSessionTitle,
            )
        }

        if (readyRemoteCatalogs.isNotEmpty()) {
            writes.withLock {
                for ((id, catalog) in readyRemoteCatalogs) {
                    if (
                        catalogManager.storeOrNull(id) === catalog.store &&
                        (!titleOnly || reconciledRemoteCatalogByProvider[id]?.store === catalog.store)
                    ) {
                        reconciledRemoteCatalogByProvider[id] = catalog
                    }
                }
            }
        }
    }

    private fun reconcileSessionTitle(
        entries: List<ProviderCatalogEntry>,
        current: SessionTitleSettings,
        bindFirstTitle: Boolean,
    ): SessionTitleSettings {
        val providerId = current.providerId
        if (providerId == null) {
            if (!bindFirstTitle) return current
            val choice = entries.firstNotNullOfOrNull { it.chooseResponses(forTitle = true) } ?: return current
            return current.copy(
                providerId = choice.providerId,
                model = choice.model,
                reasoningEffort = choice.reasoningEffort,
            )
        }
        val entry = entries.responsesProviderFor(providerId) ?: return current.copy(providerId = null)
        val choice = entry.chooseResponses(
            model = current.model,
            reasoningEffort = current.reasoningEffort,
            forTitle = true,
        )
        if (choice != null) {
            return current.copy(model = choice.model, reasoningEffort = choice.reasoningEffort)
        }
        return if (entry.catalogStatus.source == ModelCatalogSource.Remote) {
            current.copy(providerId = null)
        } else {
            current
        }
    }

    private fun reconcileResponsesSelection(
        entries: List<ProviderCatalogEntry>,
        current: AgentProviderSelection.Responses,
        persisted: Boolean,
    ): AgentProviderSelection.Responses {
        if (current.providerId == null && !persisted) {
            return entries.firstNotNullOfOrNull { it.chooseResponses() } ?: current
        }
        val target = entries.responsesProviderFor(current.providerId)
        if (target == null) {
            return if (current.providerId == null) current
            else entries.firstNotNullOfOrNull { it.chooseResponses() } ?: current.copy(providerId = null)
        }
        val inherited = if (current.providerId == null) current.copy(providerId = target.provider.id) else current
        val exact = target.chooseResponses(
            old = inherited,
            model = current.model,
            reasoningEffort = current.reasoningEffort,
            serviceTier = current.serviceTier,
        )
        if (exact != null) return if (current.providerId == null) exact.copy(providerId = null) else exact
        if (target.catalogStatus.source != ModelCatalogSource.Remote) return current
        val fallback = target.chooseResponses(old = inherited) ?: return current
        return if (current.providerId == null) fallback.copy(providerId = null) else fallback
    }

    public suspend fun refreshAllDueOAuth() {
        val rows = providerMutations.withLock { loadAndSyncProviders() }
        val now = clock.now()
        var mutated = false
        for (record in rows) {
            if (record.protocol != ProviderProtocol.ChatGptOAuth) continue
            currentCoroutineContext().ensureActive()
            try {
                val tokens = record.tokens ?: continue
                val lastRefresh = record.lastRefreshAt ?: record.createdAt
                val refreshAt = subscriptionRefreshAt(tokens, lastRefresh)
                if (record.health == ProviderHealth.Active && refreshAt > now) continue

                when (val claimResult = repository.tryClaimOAuthRefresh(record.id, clock.now())) {
                    is OAuthRefreshClaimResult.Skip -> {
                        if (claimResult.providerUpdated) mutated = true
                    }
                    is OAuthRefreshClaimResult.Claimed -> {
                        if (executeClaimedOAuthRefresh(claimResult.record, claimResult.claim)) {
                            mutated = true
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ProviderStoreLogger.warn(
                    credentialFailure("OAuth refresh maintenance failed for provider '${record.id}'", failure),
                ) {
                    "Continuing OAuth maintenance for remaining providers."
                }
            }
        }
        if (mutated) syncFromRepository()
    }

    private suspend fun executeClaimedOAuthRefresh(
        claimedRecord: StoredProvider,
        claim: OAuthRefreshClaim,
    ): Boolean {
        val claimedTokens = claimedRecord.tokens ?: return false
        val activeAuth = claimedRecord.toActiveSubscriptionAuth() ?: return false
        val refreshedResponse = try {
            loginClient.refreshSubscriptionTokens(claimedTokens.refreshToken)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val failedAt = clock.now()
            val (outcome, diagnostic) = when (val kind = classifyOAuthRefreshException(failure)) {
                is OAuthRefreshFailureKind.Retryable -> {
                    val backoff = computeOAuthRefreshBackoff(
                        failureCount = claim.previousFailureCount + 1,
                        now = failedAt,
                        retryAfterDelaySeconds = kind.retryAfterDelaySeconds,
                        retryAfterUntil = kind.retryAfterUntil,
                    )
                    OAuthRefreshFailureRecord.Retryable(backoff) to oauthRefreshTransportRetryableDiagnostic(failure)
                }
                OAuthRefreshFailureKind.TerminalCredentialInvalid ->
                    OAuthRefreshFailureRecord.TerminalCredentialInvalid to oauthRefreshOutcomeUnknownDiagnostic(failure)
                OAuthRefreshFailureKind.OutcomeUnknown ->
                    OAuthRefreshFailureRecord.OutcomeUnknown to oauthRefreshOutcomeUnknownDiagnostic(failure)
            }
            ProviderStoreLogger.warn(
                credentialFailure("OAuth refresh failed for provider '${claimedRecord.id}'", failure),
            ) {
                "OAuth refresh failure (${outcome::class.simpleName}) for provider '${claimedRecord.id}': $diagnostic"
            }
            return recordOAuthRefreshFailureWithRecovery(claim, outcome, diagnostic, failedAt)
        }

        return when (refreshedResponse) {
            is OpenAiResult.Success -> {
                val refreshedAt = clock.now()
                val rotatedAccessToken = refreshedResponse.value.accessToken?.takeIf(String::isNotBlank)
                if (rotatedAccessToken == null) {
                    ProviderStoreLogger.warn {
                        "OAuth refresh returned 2xx without non-blank access_token for provider '${claimedRecord.id}'."
                    }
                    recordOAuthRefreshFailureWithRecovery(
                        claim = claim,
                        outcome = OAuthRefreshFailureRecord.OutcomeUnknown,
                        error = OAuthRefreshMissingAccessTokenDiagnostic,
                        failedAt = refreshedAt,
                    )
                } else {
                    val rotated = activeAuth.refreshed(refreshedResponse.value, refreshedAt)
                    val payload = CredentialWritePayload.fromTokens(rotated.tokens, refreshedAt)
                    commitOAuthRefreshWithRecovery(claim, payload, refreshedAt)
                }
            }
            is OpenAiResult.Failure -> {
                val failedAt = clock.now()
                val diagnostic = oauthRefreshHttpFailureDiagnostic(refreshedResponse.error)
                val outcome = when (val kind = classifyOAuthRefreshHttpError(refreshedResponse.error)) {
                    OAuthRefreshFailureKind.TerminalCredentialInvalid ->
                        OAuthRefreshFailureRecord.TerminalCredentialInvalid
                    is OAuthRefreshFailureKind.Retryable -> {
                        val backoff = computeOAuthRefreshBackoff(
                            failureCount = claim.previousFailureCount + 1,
                            now = failedAt,
                            retryAfterDelaySeconds = kind.retryAfterDelaySeconds,
                            retryAfterUntil = kind.retryAfterUntil,
                        )
                        OAuthRefreshFailureRecord.Retryable(backoff)
                    }
                    OAuthRefreshFailureKind.OutcomeUnknown ->
                        OAuthRefreshFailureRecord.OutcomeUnknown
                }
                ProviderStoreLogger.warn {
                    "OAuth refresh rejected for provider '${claimedRecord.id}' (${outcome::class.simpleName}): $diagnostic"
                }
                recordOAuthRefreshFailureWithRecovery(claim, outcome, diagnostic, failedAt)
            }
        }
    }

    private suspend fun commitOAuthRefreshWithRecovery(
        claim: OAuthRefreshClaim,
        payload: CredentialWritePayload,
        refreshedAt: Instant,
    ): Boolean {
        val writeResult = try {
            repository.commitOAuthRefresh(claim, payload, refreshedAt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ProviderStoreLogger.warn(
                credentialFailure("Committing OAuth refresh for provider '${claim.providerId}' had unknown DB outcome", failure),
            ) {
                "Inspecting persisted provider refresh state without resending upstream token refresh."
            }
            return recoverUnknownCommitOutcome(claim, payload, refreshedAt)
        }
        return when (writeResult) {
            is OAuthRefreshWriteResult.Updated -> true
            is OAuthRefreshWriteResult.Unchanged -> false
            OAuthRefreshWriteResult.Superseded, OAuthRefreshWriteResult.NotFound -> true
        }
    }

    private suspend fun recoverUnknownCommitOutcome(
        claim: OAuthRefreshClaim,
        payload: CredentialWritePayload,
        refreshedAt: Instant,
    ): Boolean {
        val inspection = try {
            repository.inspectOAuthRefreshState(claim.providerId, claim.claimToken)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ProviderStoreLogger.warn(
                credentialFailure("Inspecting OAuth refresh commit state for provider '${claim.providerId}' failed", failure),
            ) {
                "Deferring convergence to next maintenance cycle without resending upstream token refresh."
            }
            return false
        }
        val targetFingerprint = payload.oauthCredentialFingerprint(claim.providerId)
        return when (inspection) {
            OAuthRefreshInspection.NotFound -> true
            is OAuthRefreshInspection.Present -> when {
                inspection.currentFingerprint == targetFingerprint -> true
                inspection.currentFingerprint == claim.credentialFingerprint &&
                    inspection.coordinationStatus == OAuthRefreshCoordinationStatus.Exchanging &&
                    inspection.claimMatches -> {
                    when (repository.commitOAuthRefresh(claim, payload, refreshedAt)) {
                        is OAuthRefreshWriteResult.Updated -> true
                        is OAuthRefreshWriteResult.Unchanged -> false
                        OAuthRefreshWriteResult.Superseded, OAuthRefreshWriteResult.NotFound -> true
                    }
                }
                else -> true
            }
        }
    }

    private suspend fun recordOAuthRefreshFailureWithRecovery(
        claim: OAuthRefreshClaim,
        outcome: OAuthRefreshFailureRecord,
        error: String,
        failedAt: Instant,
    ): Boolean {
        val writeResult = try {
            repository.recordOAuthRefreshFailure(claim, outcome, error, failedAt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ProviderStoreLogger.warn(
                credentialFailure("Recording OAuth refresh failure for provider '${claim.providerId}' had unknown DB outcome", failure),
            ) {
                "Inspecting persisted provider refresh state without resending upstream token refresh."
            }
            return recoverUnknownFailureWriteOutcome(claim, outcome, error, failedAt)
        }
        return when (writeResult) {
            is OAuthRefreshWriteResult.Updated -> true
            is OAuthRefreshWriteResult.Unchanged -> false
            OAuthRefreshWriteResult.Superseded, OAuthRefreshWriteResult.NotFound -> true
        }
    }

    private suspend fun recoverUnknownFailureWriteOutcome(
        claim: OAuthRefreshClaim,
        outcome: OAuthRefreshFailureRecord,
        error: String,
        failedAt: Instant,
    ): Boolean {
        val inspection = try {
            repository.inspectOAuthRefreshState(claim.providerId, claim.claimToken)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ProviderStoreLogger.warn(
                credentialFailure("Inspecting OAuth refresh failure state for provider '${claim.providerId}' failed", failure),
            ) {
                "Deferring convergence to next maintenance cycle without resending upstream token refresh."
            }
            return false
        }
        return when (inspection) {
            OAuthRefreshInspection.NotFound -> true
            is OAuthRefreshInspection.Present -> when {
                inspection.currentFingerprint != claim.credentialFingerprint -> true
                inspection.coordinationStatus == OAuthRefreshCoordinationStatus.Exchanging &&
                    inspection.claimMatches -> {
                    when (repository.recordOAuthRefreshFailure(claim, outcome, error, failedAt)) {
                        is OAuthRefreshWriteResult.Updated -> true
                        is OAuthRefreshWriteResult.Unchanged -> false
                        OAuthRefreshWriteResult.Superseded, OAuthRefreshWriteResult.NotFound -> true
                    }
                }
                else -> inspection.record.generation != claim.expectedGeneration
            }
        }
    }

    override fun close() {
        usageStores.values.forEach { runCatching { it.store.close() } }
        usageStores.clear()
        runCatching { catalogManager.close() }
        childScope.cancel()
    }

    private suspend fun createOAuthWithResolvedLabel(
        explicitLabel: String?,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider {
        val id = Uuid.random().toString()
        if (explicitLabel != null) {
            return when (val result = repository.createOAuth(id, explicitLabel, payload, now)) {
                is ProviderMutationResult.Success -> result.record
                ProviderMutationResult.LabelConflict ->
                    throw IllegalStateException("A provider named '$explicitLabel' already exists.")
                ProviderMutationResult.GenerationConflict ->
                    throw IllegalStateException("Concurrent conflict creating provider '$explicitLabel'.")
                is ProviderMutationResult.Invalid -> throw IllegalArgumentException(result.message)
                ProviderMutationResult.NotFound -> throw IllegalStateException("Provider creation failed.")
            }
        }
        val base = payload.email?.takeIf(String::isNotBlank)
            ?: payload.accountId?.takeIf(String::isNotBlank)
            ?: "ChatGPT OAuth"
        val candidates = sequenceOf(
            base,
            "$base (${id.take(4)})",
            "$base (${id.take(8)})",
            "$base-$id",
        )
        for (candidate in candidates) {
            when (val result = repository.createOAuth(id, candidate, payload, now)) {
                is ProviderMutationResult.Success -> return result.record
                ProviderMutationResult.LabelConflict -> continue
                ProviderMutationResult.GenerationConflict -> continue
                is ProviderMutationResult.Invalid -> throw IllegalArgumentException(result.message)
                ProviderMutationResult.NotFound -> continue
            }
        }
        throw IllegalStateException("Could not allocate a unique label for the new OAuth provider.")
    }

    private fun unwrapMutation(result: ProviderMutationResult, identifier: String): StoredProvider = when (result) {
        is ProviderMutationResult.Success -> result.record
        ProviderMutationResult.NotFound ->
            throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$identifier' does not exist.")
        ProviderMutationResult.LabelConflict ->
            throw globalRejection(BusinessErrorCode.CREDENTIAL_LABEL_CONFLICT, "A provider with that label already exists.")
        ProviderMutationResult.GenerationConflict ->
            throw globalRejection(
                BusinessErrorCode.PROVIDER_GENERATION_CONFLICT,
                "Provider '$identifier' was modified concurrently; reload and retry.",
            )
        is ProviderMutationResult.Invalid ->
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, result.message)
    }
}
