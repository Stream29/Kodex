@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.auth

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.rpc.models.BackendSettings

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.models
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.BackendSettingsStore
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.applyModelOverrides
import io.github.stream29.kodex.openai.enrichModelCatalog
import io.github.stream29.kodex.openai.resolveModelInfo
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageState
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageStore
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.openai.accountusage.ownedCodexAccountUsageStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.modelcatalog.MultiProviderModelCatalogManager
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedMultiProviderModelCatalogManager
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.server.globalRejection
import io.github.stream29.kodex.rpc.server.credentialFailure
import io.github.stream29.kodex.rpc.server.diagnostic
import io.github.stream29.kodex.rpc.server.providerDenial
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private val BackendSettings.preferredLlmProviderId: String?
    get() = (newSession.providerConfig as? AgentProviderSelection.Responses)?.providerId

private val ProviderStoreLogger = KotlinLogging.logger {}
internal const val DefaultChatGptBaseUrl: String = "https://chatgpt.com/backend-api/codex"
internal const val DefaultChatGptAccountBaseUrl: String = "https://chatgpt.com/backend-api"

/**
 * Unified multi-provider registry, OAuth token refresh manager, per-provider model catalog owner,
 * per-provider account usage owner, and atomic settings reference closure coordinator.
 */
public class BackendProviderStore(
    owner: CoroutineScope,
    private val repository: ProviderRepository,
    private val settingsStore: BackendSettingsStore,
    private val loginClient: OpenAiLoginClient,
    private val openAiClient: OpenAiClient,
    private val clock: Clock = Clock.System,
    private val defaultChatGptBaseUrl: String = DefaultChatGptBaseUrl,
    private val defaultChatGptAccountBaseUrl: String = DefaultChatGptAccountBaseUrl,
    private val fallbackAuthStateSink: MutableStateFlow<OpenAiAuthState>? = null,
    private val waitMaintenance: suspend () -> Unit = { delay(1.minutes) },
) : AutoCloseable {
    private val childScope = owner.supervisorChildScope()
    private val writes = Mutex()
    private val providerMutations = Mutex()
    private val usageResetMutex = Mutex()
    private val loadedRecords = linkedMapOf<String, StoredProvider>()

    private val mutableProviders = MutableStateFlow<List<ProviderSummary>>(emptyList())
    public val providers: StateFlow<List<ProviderSummary>> = mutableProviders.asStateFlow()

    private val mutableDefaultAuthState = MutableStateFlow<OpenAiAuthState>(OpenAiAuthState.Unavailable.NotSelected)
    public val defaultAuthState: StateFlow<OpenAiAuthState> = mutableDefaultAuthState.asStateFlow()

    private val mutableDefaultModels = MutableStateFlow<List<ModelInfo>>(emptyList())
    private val mutableDefaultCatalogStatus = MutableStateFlow(
        ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = 0),
    )

    public val catalogManager: MultiProviderModelCatalogManager =
        childScope.ownedMultiProviderModelCatalogManager(openAiClient)

    private class ManagedUsage(
        val targetFlow: MutableStateFlow<ProviderTarget?>,
        val store: CodexAccountUsageStore,
    )

    private val usageStores = ConcurrentHashMap<String, ManagedUsage>()

    private val mutableProviderCatalogs = MutableStateFlow<List<ProviderCatalogEntry>>(emptyList())
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = mutableProviderCatalogs.asStateFlow()

    public suspend fun start() {
        syncFromRepository()
        reconcileSettingsReferences()
        childScope.launch {
            combine(providers, catalogManager.snapshots) { summaries, snapshots ->
                summaries.map { summary ->
                    val snap = snapshots[summary.id]
                    ProviderCatalogEntry(
                        provider = summary,
                        baseModels = snap?.models.orEmpty(),
                        catalogStatus = snap?.status ?: ModelCatalogStatus(
                            source = ModelCatalogSource.BuiltIn,
                            modelCount = 0,
                        ),
                    )
                }
            }.collect { entries ->
                mutableProviderCatalogs.value = entries
                val preferredId = settingsStore.settings.value.preferredLlmProviderId
                val chosen = preferredId?.let { id -> entries.firstOrNull { it.provider.id == id } }
                    ?: entries.firstOrNull { ProviderCapability.Llm in it.provider.capabilities }
                    ?: entries.firstOrNull()
                if (chosen != null) {
                    mutableDefaultModels.value = chosen.models
                    mutableDefaultCatalogStatus.value = chosen.catalogStatus
                } else {
                    mutableDefaultModels.value = emptyList()
                    mutableDefaultCatalogStatus.value = ModelCatalogStatus(
                        source = ModelCatalogSource.BuiltIn,
                        modelCount = 0,
                    )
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

    // --- Resolution for Execution, Tools & Titles ---

    /** Resolves only the bound ID, even if another provider is available. */
    public suspend fun resolveLlmExecutionTarget(providerId: String): ProviderExecutionTarget? = writes.withLock {
        loadedRecords[providerId]?.toLlmExecutionTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl)
    }

    internal suspend fun resolveCreationLlmProviderId(providerId: String?): String? = writes.withLock {
        fun StoredProvider.isUsable(): Boolean =
            toLlmExecutionTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl) != null
        if (providerId != null) loadedRecords[providerId]?.takeIf { it.isUsable() }?.id
        else loadedRecords.values.firstOrNull { it.isUsable() }?.id
    }

    internal suspend fun resolveDefaultExecutionLlmProviderId(): String? =
        resolveCreationLlmProviderId(settingsStore.settings.value.preferredLlmProviderId)

    public suspend fun resolveWebSearchTarget(): ProviderTarget? = writes.withLock {
        val id = settingsStore.settings.value.toolRouting.webSearchProviderId ?: return@withLock null
        val record = loadedRecords[id] ?: return@withLock null
        if (ProviderCapability.WebSearch !in record.capabilities) return@withLock null
        record.toProviderTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl)
    }

    public suspend fun resolveImageTarget(): Pair<ProviderTarget, String?>? = writes.withLock {
        val id = settingsStore.settings.value.toolRouting.imageProviderId ?: return@withLock null
        val record = loadedRecords[id] ?: return@withLock null
        if (ProviderCapability.Image !in record.capabilities) return@withLock null
        val target = record.toProviderTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl) ?: return@withLock null
        target to record.imageModel
    }

    public suspend fun resolveSessionTitleTarget(): ProviderTarget? = writes.withLock {
        val explicitId = settingsStore.settings.value.sessionTitle.providerId ?: return@withLock null
        val record = loadedRecords[explicitId]?.takeIf { ProviderCapability.Llm in it.capabilities }
            ?: return@withLock null
        record.toProviderTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl)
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

    internal suspend fun validateNewSessionProvider(settings: BackendSettings, acpService: AcpClientConfigService?) {
        val acp = settings.newSession.providerConfig as? AgentProviderConfig.Acp ?: return
        val config = acpService?.getClientConfig(acp.clientConfigId)
        if (config == null || config.environmentId != settings.newSession.defaultEnvironmentId) {
            throw globalRejection(
                BusinessErrorCode.INVALID_SETTINGS,
                "The default session environment must match the environment of ACP client profile '${acp.clientConfigId}'.",
            )
        }
    }

    public fun defaultOAuthProviderIdOrNull(): String? {
        val preferred = settingsStore.settings.value.preferredLlmProviderId
        val entries = mutableProviders.value
        val matchPreferred = preferred?.let { id ->
            entries.firstOrNull { it.id == id && it.protocol == ProviderProtocol.ChatGptOAuth }
        }
        return matchPreferred?.id ?: entries.firstOrNull { it.protocol == ProviderProtocol.ChatGptOAuth }?.id
    }

    public fun modelsForProvider(providerId: String?): List<ModelInfo> {
        val targetId = providerId ?: defaultCatalogProviderId() ?: return emptyList()
        val summary = mutableProviders.value.firstOrNull { it.id == targetId }
        val base = catalogManager.snapshots.value[targetId]?.models.orEmpty()
        val rules = summary?.modelOverrides.orEmpty()
        return base.map { applyModelOverrides(rules, it) }
    }

    public fun resolveModelInfo(providerId: String?, model: OpenAiModelId): ModelInfo {
        val targetId = providerId ?: defaultCatalogProviderId()
        if (targetId != null) {
            val summary = mutableProviders.value.firstOrNull { it.id == targetId }
            val rules = summary?.modelOverrides.orEmpty()
            val baseModels = catalogManager.snapshots.value[targetId]?.models
                ?: if (summary != null) {
                    enrichModelCatalog(BuiltInModelCatalog, summary.extraModelIds, enrichWithBuiltIn = true)
                } else {
                    BuiltInModelCatalog
                }
            return resolveModelInfo(baseModels, model, rules)
        }
        return resolveModelInfo(BuiltInModelCatalog, model)
    }

    private fun defaultCatalogProviderId(): String? {
        val preferred = settingsStore.settings.value.preferredLlmProviderId
        val entries = mutableProviders.value
        return entries.firstOrNull { it.id == preferred && ProviderCapability.Llm in it.capabilities }?.id
            ?: entries.firstOrNull { ProviderCapability.Llm in it.capabilities }?.id
    }

    public fun asDefaultModelCatalogStore(): OpenAiModelCatalogStore = object : OpenAiModelCatalogStore {
        override val models: StateFlow<List<ModelInfo>> = mutableDefaultModels.asStateFlow()
        override val status: StateFlow<ModelCatalogStatus> = mutableDefaultCatalogStatus.asStateFlow()
        override suspend fun refresh(): ModelCatalogRefreshResult {
            val id = defaultLlmProviderId()
                ?: return ModelCatalogRefreshResult(
                    outcome = ModelCatalogRefreshOutcome.Unavailable,
                    status = mutableDefaultCatalogStatus.value,
                )
            return catalogManager.refresh(id) ?: ModelCatalogRefreshResult(
                outcome = ModelCatalogRefreshOutcome.Unavailable,
                status = mutableDefaultCatalogStatus.value,
            )
        }
        override fun resolve(model: OpenAiModelId): ModelInfo = resolveModelInfo(null, model)
        override fun close() = Unit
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
        val hadAnyLlmBefore = repository.hasLlmProvider()
        val now = clock.now()
        val payload = CredentialWritePayload.fromTokens(tokens, now)
        val committed = when (target) {
            is OpenAiOAuthTarget.CreateNew -> createOAuthWithResolvedLabel(target.label?.trim(), payload, now)
            is OpenAiOAuthTarget.Relogin -> repository.commitOAuthRelogin(target.credentialId, payload, now)
                ?: throw IllegalStateException("The target OAuth provider no longer exists.")
        }
        loadAndSyncProviders()
        bindEmptyDefaultsIfNeeded(committed)
        if (target is OpenAiOAuthTarget.CreateNew) bindFirstTitleProvider(committed, hadAnyLlmBefore)
        committed
    }

    // --- CRUD & Connection Testing ---

    public suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary = providerMutations.withLock {
        childScope.ensureActive()
        val hadAnyLlmBefore = repository.hasLlmProvider()
        val result = repository.upsertCodexApi(request, clock.now())
        val record = unwrapMutation(result, request.id ?: request.label)
        loadAndSyncProviders()
        reconcileSettingsReferences()
        bindEmptyDefaultsIfNeeded(record)
        bindFirstTitleProvider(record, hadAnyLlmBefore)
        record.toSummary()
    }

    public suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary = providerMutations.withLock {
        childScope.ensureActive()
        val hadAnyLlmBefore = repository.hasLlmProvider()
        val result = repository.updateProvider(request, clock.now())
        val record = unwrapMutation(result, request.id)
        loadAndSyncProviders()
        reconcileSettingsReferences()
        bindFirstTitleProvider(record, hadAnyLlmBefore)
        record.toSummary()
    }

    public suspend fun deleteProvider(providerId: String): Boolean = providerMutations.withLock {
        childScope.ensureActive()
        if (providerId.isBlank()) return false
        val deleted = repository.delete(providerId)
        loadAndSyncProviders()
        reconcileSettingsReferences()
        deleted
    }

    private suspend fun ProviderRepository.hasLlmProvider(): Boolean =
        listAll().any { ProviderCapability.Llm in it.capabilities }

    public suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult {
        childScope.ensureActive()
        val record = writes.withLock { loadedRecords[providerId] }
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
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
            OpenAiModelCatalogFetchResult.AuthUnavailable -> {
                TestProviderConnectionResult(
                    ok = false,
                    latencyMs = started.elapsedNow().inWholeMilliseconds,
                    message = "Authentication credentials are unavailable.",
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
                        result.providerError?.httpStatus, result.providerError?.errorCode, result.providerError?.errorMessage, result.detail,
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

    public suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult {
        childScope.ensureActive()
        val record = writes.withLock { loadedRecords[providerId] }
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
        if (ProviderCapability.Llm !in record.capabilities) {
            return ModelCatalogRefreshResult(
                outcome = ModelCatalogRefreshOutcome.Unavailable,
                status = ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = 0),
            )
        }
        return catalogManager.refresh(providerId)
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
    }

    // --- Per-Provider Account Usage ---

    public suspend fun getAccountUsage(providerId: String): SettingsAccountUsageState {
        val record = writes.withLock { loadedRecords[providerId] }
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
        if (record.protocol != ProviderProtocol.ChatGptOAuth) return SettingsAccountUsageState.Unavailable
        return usageStores[providerId]?.store?.state?.value?.toSettingsUsageState()
            ?: SettingsAccountUsageState.Unavailable
    }

    public fun getAccountUsageFlow(providerId: String): Flow<SettingsAccountUsageState> {
        val managed = usageStores[providerId] ?: return flowOf(SettingsAccountUsageState.Unavailable)
        return managed.store.state.map { it.toSettingsUsageState() }
    }

    public suspend fun refreshAccountUsage(providerId: String) {
        val record = writes.withLock { loadedRecords[providerId] }
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
        if (record.protocol != ProviderProtocol.ChatGptOAuth) return
        usageStores[providerId]?.store?.refresh()
    }

    public suspend fun consumeUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome {
        val record = writes.withLock { loadedRecords[providerId] }
            ?: throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Provider '$providerId' does not exist.")
        if (record.protocol != ProviderProtocol.ChatGptOAuth) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Usage reset is only supported for ChatGPT OAuth providers.")
        }
        val store = usageStores[providerId]?.store
            ?: throw globalRejection(BusinessErrorCode.UNAVAILABLE, "Account usage store unavailable for '$providerId'.")
        if (creditId.isBlank()) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "A specific reset credit is required.")
        }
        return usageResetMutex.withLock {
            store.consumeResetAttempt(store.createResetAttempt(creditId))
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
                syncDefaultAuth()
                return rows
            }
            loadedRecords.clear()
            rows.forEach { loadedRecords[it.id] = it }

            val activeIds = rows.mapTo(HashSet()) { it.id }
            for (existingId in usageStores.keys.toList()) {
                if (existingId !in activeIds || loadedRecords[existingId]?.protocol != ProviderProtocol.ChatGptOAuth) {
                    usageStores.remove(existingId)?.store?.let(removedUsageStores::add)
                }
            }

            for (record in rows) {
                val target = record.toProviderTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl)
                if (ProviderCapability.Llm in record.capabilities) {
                    catalogConfigs += ProviderCatalogConfig(
                        providerId = record.id,
                        target = target,
                        extraModelIds = record.extraModelIds,
                        enrichWithBuiltIn = true,
                    )
                }
                if (record.protocol == ProviderProtocol.ChatGptOAuth) {
                    val existing = usageStores[record.id]
                    if (existing != null) {
                        existing.targetFlow.value = target
                    } else {
                        val targetFlow = MutableStateFlow(target)
                        val store = childScope.ownedCodexAccountUsageStore(openAiClient, targetFlow)
                        usageStores[record.id] = ManagedUsage(targetFlow, store)
                    }
                }
            }
            syncDefaultAuth()
            // Publish provider summaries only after usageStores and defaultAuthState are synchronized,
            // so eager collectors (e.g. providers.flatMapLatest { getAccountUsageFlow(...) }) never
            // observe a newly added OAuth provider before its usage store exists.
            mutableProviders.value = rows.map(StoredProvider::toSummary)
        }
        removedUsageStores.forEach { runCatching { it.close() } }
        catalogManager.syncProviders(catalogConfigs)
        return rows
    }

    private fun syncDefaultAuth() {
        val preferredId = settingsStore.settings.value.preferredLlmProviderId
        val preferredOAuth = preferredId?.let { loadedRecords[it] }?.takeIf { it.protocol == ProviderProtocol.ChatGptOAuth }
            ?: loadedRecords.values.firstOrNull { it.protocol == ProviderProtocol.ChatGptOAuth }
        val nextAuthState = preferredOAuth?.toOpenAiAuthState() ?: OpenAiAuthState.Unavailable.NotSelected
        mutableDefaultAuthState.value = nextAuthState
        fallbackAuthStateSink?.value = nextAuthState
    }

    /**
     * Enforces Section 2.1 reference closure atomically:
     * - `toolRouting.webSearchProviderId` / `imageProviderId` -> `null` when provider deleted or capability disabled
     * - Title provider ID -> `null` when deleted or LLM capability disabled
     * - Responses new-session provider ID -> first remaining LLM provider (or `null`)
     */
    private suspend fun reconcileSettingsReferences() {
        val snapshot = writes.withLock { loadedRecords.toMap() }
        val firstLlmId = snapshot.values.firstOrNull { ProviderCapability.Llm in it.capabilities }?.id

        settingsStore.update { current ->
            val validWebSearch = current.toolRouting.webSearchProviderId?.takeIf { id ->
                snapshot[id]?.let { ProviderCapability.WebSearch in it.capabilities } == true
            }
            val validImage = current.toolRouting.imageProviderId?.takeIf { id ->
                snapshot[id]?.let { ProviderCapability.Image in it.capabilities } == true
            }
            val currentProvider = current.newSession.providerConfig
            val validNewSession = if (currentProvider is AgentProviderSelection.Responses) {
                currentProvider.copy(providerId = currentProvider.providerId?.takeIf { id ->
                    snapshot[id]?.let { ProviderCapability.Llm in it.capabilities } == true
                } ?: firstLlmId)
            } else currentProvider
            val validSessionTitle = current.sessionTitle.providerId?.takeIf { id ->
                snapshot[id]?.let { ProviderCapability.Llm in it.capabilities } == true
            }

            val next = current.copy(
                toolRouting = current.toolRouting.copy(
                    webSearchProviderId = validWebSearch,
                    imageProviderId = validImage,
                ),
                newSession = current.newSession.copy(providerConfig = validNewSession),
                sessionTitle = current.sessionTitle.copy(providerId = validSessionTitle),
            )
            next
        }
    }

    private suspend fun bindEmptyDefaultsIfNeeded(record: StoredProvider) {
        settingsStore.update { current ->
            val nextWebSearch = current.toolRouting.webSearchProviderId
                ?: record.id.takeIf { ProviderCapability.WebSearch in record.capabilities }
            val nextImage = current.toolRouting.imageProviderId
                ?: record.id.takeIf { ProviderCapability.Image in record.capabilities }
            val currentProvider = current.newSession.providerConfig
            val nextNewSession = if (currentProvider is AgentProviderSelection.Responses && currentProvider.providerId == null &&
                ProviderCapability.Llm in record.capabilities
            ) currentProvider.copy(providerId = record.id) else currentProvider
            current.copy(
                toolRouting = current.toolRouting.copy(
                    webSearchProviderId = nextWebSearch,
                    imageProviderId = nextImage,
                ),
                newSession = current.newSession.copy(providerConfig = nextNewSession),
            )
        }
    }

    private suspend fun bindFirstTitleProvider(record: StoredProvider, hadAnyLlmBefore: Boolean) {
        if (hadAnyLlmBefore || ProviderCapability.Llm !in record.capabilities) return
        settingsStore.update { current ->
            if (current.sessionTitle.providerId != null) current
            else current.copy(sessionTitle = current.sessionTitle.copy(providerId = record.id))
        }
    }

    public suspend fun refreshAllDueOAuth() {
        val rows = providerMutations.withLock { loadAndSyncProviders() }
        val now = clock.now()
        var mutated = false
        for (record in rows) {
            if (record.protocol != ProviderProtocol.ChatGptOAuth) continue
            currentCoroutineContext().ensureActive()
            val tokens = record.tokens ?: continue
            val lastRefresh = record.lastRefreshAt ?: record.createdAt
            val refreshAt = subscriptionRefreshAt(tokens, lastRefresh)
            val isDue = record.health == ProviderHealth.RefreshFailed || refreshAt <= now
            if (!isDue) continue

            val activeAuth = record.toActiveSubscriptionAuth() ?: continue
            when (val refreshedResponse = loginClient.refreshSubscriptionTokens(tokens.refreshToken)) {
                is OpenAiResult.Success -> {
                    val refreshedAt = clock.now()
                    val rotated = activeAuth.refreshed(refreshedResponse.value, refreshedAt)
                    val payload = CredentialWritePayload.fromTokens(rotated.tokens, refreshedAt)
                    repository.commitOAuthRefresh(
                        id = record.id,
                        expectedGeneration = record.generation,
                        payload = payload,
                        now = refreshedAt,
                    )
                    mutated = true
                }
                is OpenAiResult.Failure -> {
                    val diagnostic = refreshedResponse.error.diagnostic("OAuth token refresh rejected")
                    ProviderStoreLogger.warn { "OAuth refresh failed for provider '${record.id}': ${diagnostic.message}" }
                    repository.markOAuthRefreshFailed(
                        id = record.id,
                        expectedGeneration = record.generation,
                        error = requireNotNull(diagnostic.message),
                        failedAt = clock.now(),
                    )
                    mutated = true
                }
            }
        }
        if (mutated) syncFromRepository()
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
        now: kotlin.time.Instant,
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

private fun CodexAccountUsageState.toSettingsUsageState(): SettingsAccountUsageState = when (this) {
    CodexAccountUsageState.Unavailable -> SettingsAccountUsageState.Unavailable
    is CodexAccountUsageState.Loading -> SettingsAccountUsageState.Loading(previous)
    is CodexAccountUsageState.Available -> SettingsAccountUsageState.Available(snapshot)
    is CodexAccountUsageState.Failed -> SettingsAccountUsageState.Failed(message, previous)
    is CodexAccountUsageState.Redeeming -> SettingsAccountUsageState.Redeeming(snapshot)
}
