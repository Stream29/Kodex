@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.provider

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.admit
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.provider.catalog.ProviderRejectionReason
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.provider.catalog.providerRejection
import io.github.stream29.kodex.backend.http.providerDenial
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelOverrideMemberAction
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.validateModelOverrideRulesForProtocol
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageStore
import io.github.stream29.kodex.openai.accountusage.ownedCodexAccountUsageStore
import io.github.stream29.kodex.openai.accountusage.sameCodexUsageAccount
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.modelcatalog.MultiProviderModelCatalogManager
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogSnapshot
import io.github.stream29.kodex.openai.modelcatalog.ownedMultiProviderModelCatalogManager
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private val ProviderStoreLogger = KotlinLogging.logger {}
public const val DefaultChatGptBaseUrl: String = "https://chatgpt.com/backend-api/codex"
public const val DefaultChatGptAccountBaseUrl: String = "https://chatgpt.com/backend-api"
public val DefaultProviderChangeFallbackInterval: Duration = 30.seconds

/**
 * Process-wide refresh and catalog cache. All outward projections are scoped to one principal.
 */
public class ProviderManager(
    owner: CoroutineScope,
    internal val repository: ProviderStore,
    internal val bindSettings: suspend (UserContext) -> BoundSharedResources,
    private val loginClient: OpenAiLoginClient,
    private val openAiClient: OpenAiClient,
    private val listModels: (
        String, OpenAiResponsesProtocol?, List<OpenAiModelId>, ProviderCatalogSnapshot?,
    ) -> ProviderCatalogSnapshot,
    private val clock: Clock = Clock.System,
    internal val defaultChatGptBaseUrl: String = DefaultChatGptBaseUrl,
    internal val defaultChatGptAccountBaseUrl: String = DefaultChatGptAccountBaseUrl,
    private val waitMaintenance: suspend () -> Unit = { delay(1.minutes) },
    private val changeWakeups: Flow<Unit> = repository.changes,
    private val changeFallbackInterval: Duration = DefaultProviderChangeFallbackInterval,
    private val enableOAuthRefreshLoop: Boolean = true,
    private val onStorageHandoff: () -> Unit = {},
) : AutoCloseable {
    init {
        require(changeFallbackInterval.isPositive()) {
            "changeFallbackInterval must be positive: $changeFallbackInterval"
        }
    }

    internal val childScope = owner.supervisorChildScope()
    internal val writes = Mutex()
    private val providerMutations = Mutex()
    internal val usageResetMutex = Mutex()
    internal val loadedRecords = linkedMapOf<String, StoredProvider>()
    private var loadedRecordsRevision = 0L
    private var lastPublishedRecordsRevision = -1L
    private var lastPublishedSnapshots: Map<String, ProviderCatalogSnapshot> = emptyMap()
    private val oauthRefreshLock = Any()
    private var oauthRefreshJob: Job? = null
    @Volatile private var oauthRefreshDraining = false
    private val oauthDrainSignal = MutableStateFlow(false)
    @Volatile private var closed = false

    internal val catalogManager: MultiProviderModelCatalogManager =
        childScope.ownedMultiProviderModelCatalogManager(openAiClient)

    internal class ManagedUsage(
        val targetFlow: MutableStateFlow<ProviderTarget>,
        val store: CodexAccountUsageStore,
    )

    internal val usageStores = ConcurrentHashMap<String, ManagedUsage>()

    private val mutableProviderCatalogs = MutableStateFlow<List<ProviderCatalogEntry>>(emptyList())
    internal val providerCatalogs: StateFlow<List<ProviderCatalogEntry>> = mutableProviderCatalogs.asStateFlow()

    public fun execution(caller: UserContext): ProviderExecutionResolver = ProviderExecutionResolver(this, caller)
    public fun catalog(caller: UserContext): ProviderCatalogAndUsage = ProviderCatalogAndUsage(this, caller)
    public fun list(caller: UserContext): List<ProviderSummary> =
        providerCatalogs.value.mapNotNull { it.provider.forCaller(caller) }

    public fun providersFlow(caller: UserContext): Flow<List<ProviderSummary>> = providerCatalogs
        .map { entries -> entries.mapNotNull { it.provider.forCaller(caller) } }.distinctUntilChanged()

    /**
     * Prepare before the settings transaction. Invoke only for a new search binding after its CAS
     * succeeds, with the locked provider. The check reads this replica's
     * latest snapshot synchronously, without refreshing or following a replacement store.
     */
    public suspend fun prepareWebSearchCheck(
        caller: UserContext,
        providerId: String,
    ): ((StoredProvider) -> Unit)? = writes.withLock {
        val record = loadedRecords[providerId]?.takeIf { it.owner.isVisibleTo(caller) }
            ?: return@withLock null
        val store = catalogManager.storeOrNull(providerId)
        return@withLock { locked: StoredProvider ->
            require(record.matchesForAdmission(locked))
            val snapshot = if (store == null) {
                require(catalogManager.storeOrNull(providerId) == null)
                null
            } else {
                requireNotNull(catalogManager.currentSnapshot(providerId, store))
            }
            // Shutdown can remove a store or clear its remote rows before the other signal arrives.
            require(!closed && childScope.isActive)
            if (snapshot != null) snapshot.requireWebSearchCandidateIfKnown(record.protocol, record.capabilities)
        }
    }

    /**
     * Prepare before the settings transaction. Invoke only for a new or changed LLM binding after
     * its CAS succeeds, with the locked provider. The check reads this replica's latest snapshot
     * synchronously, without refreshing or following a replacement store.
     */
    public suspend fun prepareLlmCheck(
        caller: UserContext,
        config: LlmConfig.Structured,
    ): ((StoredProvider) -> Unit)? = writes.withLock {
        if (closed || !childScope.isActive) return@withLock null
        val record = loadedRecords[config.providerId]?.takeIf { it.owner.isVisibleTo(caller) }
            ?: return@withLock null
        if (!record.protocol.matchesStructured(config) || !isRecordLlmUsable(record)) return@withLock null
        val store = catalogManager.storeOrNull(config.providerId) ?: return@withLock null
        val initialSnapshot = catalogManager.currentSnapshot(config.providerId, store) ?: return@withLock null
        if (catalogEntry(record, initialSnapshot, hasLiveStore = true).admit(config) !is LlmAdmission.Ready) {
            return@withLock null
        }
        return@withLock { locked: StoredProvider ->
            require(record.matchesForAdmission(locked))
            require(!closed && childScope.isActive)
            val snapshot = requireNotNull(catalogManager.currentSnapshot(config.providerId, store))
            require(catalogEntry(locked, snapshot, hasLiveStore = true).admit(config) is LlmAdmission.Ready)
        }
    }

    /**
     * Loads providers, starts local catalog reconciliation and cross-replica change sync, and
     * optionally starts the periodic OAuth refresh loop (controlled by [enableOAuthRefreshLoop],
     * defaulting to the constructor's setting / `true`).
     */
    public suspend fun start(
        enableOAuthRefreshLoop: Boolean = this.enableOAuthRefreshLoop,
    ) {
        providerMutations.withLock {
            loadAndSyncProviders()
        }
        launchCatalogReconcileLoop()
        launchChangeSyncLoop()
        if (enableOAuthRefreshLoop) {
            startOAuthRefreshLoop()
        }
    }

    /**
     * Starts the periodic OAuth token refresh loop if not already running and returns its [Job],
     * or `null` if this manager has been closed or has begun draining OAuth refreshes.
     * Intended for `worker` / `all` roles.
     */
    public fun startOAuthRefreshLoop(): Job? = synchronized(oauthRefreshLock) {
        if (closed || oauthRefreshDraining) return null
        val existing = oauthRefreshJob
        if (existing != null && existing.isActive) return existing
        childScope.launch {
            while (currentCoroutineContext().isActive && !oauthRefreshDraining && !closed) {
                try {
                    refreshAllDueOAuth()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: StorageHandoff) {
                    handleStorageHandoff()
                    break
                } catch (failure: Exception) {
                    ProviderStoreLogger.warn(credentialFailure("Provider OAuth maintenance sweep failed", failure)) {
                        "Retrying provider maintenance next cycle."
                    }
                }
                awaitNextMaintenanceOrDrain()
            }
        }.also { oauthRefreshJob = it }
    }

    /**
     * Signals the periodic OAuth refresh loop to stop claiming new credentials and wakes any idle
     * maintenance delay without cancelling an already-claimed token exchange.
     */
    public fun beginOAuthRefreshDrain() {
        synchronized(oauthRefreshLock) {
            oauthRefreshDraining = true
        }
        oauthDrainSignal.value = true
    }

    private fun handleStorageHandoff() {
        beginOAuthRefreshDrain()
        runCatching { onStorageHandoff() }
    }

    /**
     * Begins OAuth refresh drain and waits naturally for the periodic loop (and any already-claimed
     * exchange settling via its `claimToken`) to exit without cancellation.
     */
    public suspend fun awaitOAuthRefreshDrain() {
        val job = synchronized(oauthRefreshLock) {
            oauthRefreshDraining = true
            oauthRefreshJob
        }
        oauthDrainSignal.value = true
        job?.join()
    }

    /** Cancels and joins the periodic OAuth refresh loop (used on drain timeout fallback). */
    public suspend fun cancelOAuthRefreshLoop() {
        val job = synchronized(oauthRefreshLock) {
            oauthRefreshDraining = true
            oauthRefreshJob
        }
        oauthDrainSignal.value = true
        job?.cancel()
        job?.join()
    }

    private suspend fun awaitNextMaintenanceOrDrain() {
        if (oauthRefreshDraining || closed) return
        coroutineScope {
            val waiter = launch { waitMaintenance() }
            val drainWatcher = launch {
                oauthDrainSignal.first { it }
                waiter.cancel()
            }
            try {
                waiter.join()
            } finally {
                drainWatcher.cancel()
            }
        }
    }

    private fun launchCatalogReconcileLoop() {
        childScope.launch {
            catalogManager.snapshots.collect {
                // Re-read snapshots under the lock: a queued emission may predate a key rotation.
                writes.withLock { publishCatalogsLocked() }
            }
        }
    }

    private fun launchChangeSyncLoop() {
        childScope.launch {
            val signals = Channel<Unit>(Channel.CONFLATED)
            val forwarder = launch {
                try {
                    changeWakeups
                        .retryWhen { failure, _ ->
                            if (failure is CancellationException || failure is StorageHandoff) return@retryWhen false
                            currentCoroutineContext().ensureActive()
                            ProviderStoreLogger.warn(
                                credentialFailure("Provider change notification stream interrupted", failure),
                            ) {
                                "Reconnecting provider change listener."
                            }
                            signals.trySend(Unit)
                            delay(1.seconds)
                            true
                        }
                        .collect { signals.trySend(Unit) }
                } finally {
                    signals.close()
                }
            }
            try {
                while (currentCoroutineContext().isActive) {
                    val received = if (changeFallbackInterval.isFinite()) {
                        withTimeoutOrNull(changeFallbackInterval) { signals.receiveCatching() }
                    } else {
                        signals.receiveCatching()
                    }
                    if (received != null && received.isClosed) {
                        break
                    }
                    try {
                        syncFromRepositoryWithRetry()
                    } catch (_: StorageHandoff) {
                        handleStorageHandoff()
                        break
                    }
                }
            } finally {
                forwarder.cancel()
                signals.close()
            }
        }
    }

    private suspend fun syncFromRepositoryWithRetry() {
        var backoff = 1.seconds
        while (currentCoroutineContext().isActive) {
            try {
                syncFromRepository()
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                ProviderStoreLogger.warn(
                    credentialFailure("Synchronizing providers after repository change notification", failure),
                ) {
                    "Keeping provider change listener active; retrying sync in $backoff."
                }
                delay(backoff)
                backoff = minOf(backoff * 2, 30.seconds)
            }
        }
    }

    // close() is non-suspending and cannot take writes. Serialize it with publication.
    @Synchronized
    internal fun publishCatalogsLocked(reusableEntryIndices: Map<String, Int> = emptyMap()) {
        if (closed) return
        val snapshots = catalogManager.snapshots.value
        val previousSnapshots = lastPublishedSnapshots
        val recordsChanged = loadedRecordsRevision != lastPublishedRecordsRevision
        if (recordsChanged || snapshots !== previousSnapshots) {
            val previousEntries = mutableProviderCatalogs.value
            val nextEntries = loadedRecords.values.mapIndexed { index, record ->
                val snapshot = snapshots[record.id]
                val liveStore = catalogManager.storeOrNull(record.id)
                // Equal record revisions share row order; across revisions require a verified ID index.
                val previousIndex = if (!recordsChanged) index else reusableEntryIndices[record.id]
                if (
                    previousIndex != null &&
                    previousIndex in previousEntries.indices &&
                    snapshot === previousSnapshots[record.id] &&
                    (snapshot != null) == (liveStore != null)
                ) {
                    return@mapIndexed previousEntries[previousIndex]
                }
                catalogEntry(record, snapshot, hasLiveStore = liveStore != null)
            }
            mutableProviderCatalogs.value = nextEntries
            lastPublishedRecordsRevision = loadedRecordsRevision
            lastPublishedSnapshots = snapshots
        }
    }

    internal fun isRecordLlmUsable(record: StoredProvider): Boolean {
        if (ProviderCapability.Llm !in record.capabilities) return false
        return if (record.protocol == ProviderProtocol.GeminiInteractions) {
            !record.apiKey.isNullOrBlank() && record.geminiStore != null
        } else {
            record.toLlmExecutionTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl) != null
        }
    }

    internal fun catalogEntry(
        record: StoredProvider,
        snapshot: ProviderCatalogSnapshot?,
        hasLiveStore: Boolean = catalogManager.storeOrNull(record.id) != null,
    ): ProviderCatalogEntry {
        val provider = record.summary()
        val connected = hasLiveStore && snapshot != null && isRecordLlmUsable(record)
        val catalog = if (connected) {
            listModels(provider.id, provider.protocol.responsesProtocol, emptyList(), snapshot)
        } else snapshot
        return liveEntryForSummary(provider, catalog, hasLiveStore, connected)
    }

    internal fun liveEntryForSummary(
        summary: ProviderSummary,
        snapshot: ProviderCatalogSnapshot?,
        hasLiveStore: Boolean,
        llmUsable: Boolean = ProviderCapability.Llm in summary.capabilities,
    ): ProviderCatalogEntry {
        val connected = hasLiveStore && snapshot != null && llmUsable
        val remoteModels = if (connected && snapshot.status.source == ModelCatalogSource.Remote) snapshot.models else emptyList()
        return ProviderCatalogEntry(
            provider = summary,
            baseModels = remoteModels,
            catalogStatus = snapshot?.status ?: ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = 0),
            effectiveExtraModelIds = if (connected) snapshot.effectiveExtraModelIds else null,
            extraModelMetadata = if (connected) snapshot.extraModelMetadata else emptyMap(),
            webSearchModel = if (hasLiveStore) snapshot?.selectWebSearchModel(summary.protocol, summary.capabilities)?.model else null,
        )
    }

    // --- OAuth Lifecycle ---

    internal suspend fun validateLoginTarget(caller: UserContext, owner: ResourceOwner, target: OpenAiOAuthTarget) {
        childScope.ensureActive()
        owner.requireProviderWriter(caller)
        when (target) {
            is OpenAiOAuthTarget.CreateNew -> {
                val explicitLabel = target.label?.trim()
                if (explicitLabel != null && repository.labelTaken(caller, explicitLabel)) {
                    throw providerRejection(
                        ProviderRejectionReason.CREDENTIAL_LABEL_CONFLICT,
                        "A provider named '$explicitLabel' already exists.",
                    )
                }
            }
            is OpenAiOAuthTarget.Relogin -> {
                val existing = writes.withLock { loadedRecords[target.credentialId] }
                if (existing == null || existing.owner != owner || existing.protocol != ProviderProtocol.ChatGptOAuth) {
                    throw providerRejection(
                        ProviderRejectionReason.CREDENTIAL_NOT_FOUND,
                        "ChatGPT OAuth provider '${target.credentialId}' does not exist.",
                    )
                }
            }
        }
    }

    internal suspend fun commitOAuthLogin(
        caller: UserContext,
        owner: ResourceOwner,
        target: OpenAiOAuthTarget,
        tokens: OpenAiSubscriptionTokens,
    ): StoredProvider = providerMutations.withLock {
        childScope.ensureActive()
        currentCoroutineContext().ensureActive()
        owner.requireProviderWriter(caller)
        val now = clock.now()
        val payload = CredentialWritePayload.fromTokens(tokens, now)
        val committed = when (target) {
            is OpenAiOAuthTarget.CreateNew -> createOAuthWithResolvedLabel(caller, owner, target.label?.trim(), payload, now)
            is OpenAiOAuthTarget.Relogin -> repository.commitOAuthRelogin(caller, owner, target.credentialId, payload, now)
                ?: throw IllegalStateException("The target OAuth provider no longer exists.")
        }
        loadAndSyncProviders()
        committed
    }

    // --- CRUD & Connection Testing ---

    /** One discriminated request covers Codex API, DeepSeek Responses and Gemini Interactions. */
    public suspend fun upsertApiKey(
        caller: UserContext, request: UpsertApiKeyProviderRequest,
    ): ProviderSummary = providerMutations.withLock {
        childScope.ensureActive()
        caller.providerOwner(request.scope).requireProviderWriter(caller)
        val result = repository.upsertApiKey(caller, request, clock.now())
        val record = unwrapMutation(result, request.id ?: request.label)
        loadAndSyncProviders()
        record.summary()
    }

    public suspend fun update(caller: UserContext, request: UpdateProviderRequest): ProviderSummary = providerMutations.withLock {
        childScope.ensureActive()
        caller.providerOwner(request.scope).requireProviderWriter(caller)
        val result = repository.updateProvider(caller, request, clock.now())
        val record = unwrapMutation(result, request.id)
        loadAndSyncProviders()
        record.summary()
    }

    public suspend fun delete(
        caller: UserContext,
        expectedOwner: ResourceOwner,
        providerId: String,
    ): Boolean = providerMutations.withLock {
        childScope.ensureActive()
        if (providerId.isBlank()) return false
        writes.withLock { catalog(caller).requireProviderLocked(providerId, expectedOwner) }
        expectedOwner.requireProviderWriter(caller)
        val deleted = repository.delete(caller, expectedOwner, providerId)
        loadAndSyncProviders()
        deleted
    }

    public suspend fun transferScope(
        caller: UserContext,
        providerId: String,
        targetScope: ResourceScope,
    ): ResourceOwner = providerMutations.withLock {
        childScope.ensureActive()
        val id = providerId.trim()
        if (id.isEmpty()) {
            throw providerRejection(ProviderRejectionReason.INVALID_REQUEST, "Provider ID must not be blank.")
        }
        val result = repository.transferScope(caller, id, targetScope, clock.now())
        val record = unwrapMutation(result, id)
        loadAndSyncProviders()
        record.owner
    }

    public suspend fun testConnection(
        caller: UserContext,
        expectedOwner: ResourceOwner,
        providerId: String,
    ): TestProviderConnectionResult {
        val catalog = catalog(caller)
        val (record, store) = writes.withLock {
            catalog.requireProviderLocked(providerId, expectedOwner) to catalogManager.storeOrNull(providerId)
        }
        record.owner.requireProviderWriter(caller)
        repository.requireWritableProvider(caller, record)
        if (record.protocol == ProviderProtocol.GeminiInteractions) {
            val started = TimeSource.Monotonic.markNow()
            val result = catalog.refreshModelCatalog(providerId, store)
            val ok = result.outcome == ModelCatalogRefreshOutcome.Succeeded
            val count = result.status.modelCount
            val message = when (result.outcome) {
                ModelCatalogRefreshOutcome.Succeeded -> if (count == 0) {
                    "Connected. No model candidates were listed."
                } else "Connected. Model candidates: $count."
                ModelCatalogRefreshOutcome.Failed -> "Model list refresh failed: ${result.status.lastAttempt?.failureReason ?: "unknown cause"}."
                ModelCatalogRefreshOutcome.Cooldown -> "Check skipped: model list refresh is on cooldown."
                ModelCatalogRefreshOutcome.Superseded -> "Check superseded: the provider connection changed."
                ModelCatalogRefreshOutcome.Unavailable -> "Check unavailable: no active model catalog."
            }
            return TestProviderConnectionResult(
                ok = ok,
                modelCount = if (ok) count else 0,
                latencyMs = started.elapsedNow().inWholeMilliseconds,
                message = "$message This check only verifies model listing, not inference access, tool calls or continuation.",
                catalogOutcome = result.outcome,
            )
        }
        childScope.ensureActive()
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
                    modelCount = result.rawModelCount,
                    latencyMs = started.elapsedNow().inWholeMilliseconds,
                    message = "Connected (${result.rawModelCount} models).",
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

    public suspend fun syncFromRepository() {
        providerMutations.withLock { loadAndSyncProviders() }
    }

    // Hold providerMutations from the read through publication so an older sweep cannot undo a login.
    private suspend fun loadAndSyncProviders(): List<StoredProvider> {
        childScope.ensureActive()
        val rows = repository.listForMaintenance()
        val catalogConfigs = mutableListOf<ProviderCatalogConfig>()
        val removedUsageStores = mutableListOf<CodexAccountUsageStore>()
        writes.withLock {
            childScope.ensureActive()
            val previousRecords = loadedRecords.values.toList()
            if (rows == previousRecords) {
                return rows
            }
            val previousRevisionPublished = loadedRecordsRevision == lastPublishedRecordsRevision
            loadedRecords.clear()
            rows.forEach { loadedRecords[it.id] = it }
            loadedRecordsRevision++
            val reusableEntryIndices = if (previousRevisionPublished && previousRecords.isNotEmpty()) {
                buildMap(previousRecords.size) {
                    previousRecords.forEachIndexed { index, oldRecord ->
                        if (loadedRecords[oldRecord.id] == oldRecord) {
                            put(oldRecord.id, index)
                        }
                    }
                }
            } else {
                emptyMap()
            }

            val targets = rows.associate { record ->
                record.id to record.toProviderTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl)
            }
            for (existingId in usageStores.keys.toList()) {
                if (targets[existingId] == null || loadedRecords[existingId]?.protocol != ProviderProtocol.ChatGptOAuth ||
                    loadedRecords[existingId]?.owner == ResourceOwner.Platform
                ) {
                    usageStores.remove(existingId)?.store?.let(removedUsageStores::add)
                }
            }

            for (record in rows) {
                if (record.protocol == ProviderProtocol.GeminiInteractions) {
                    val key = record.apiKey
                    if (ProviderCapability.Llm in record.capabilities && !key.isNullOrBlank() && record.geminiStore != null) {
                        val allowedFilteredModelIds = extractGeminiAllowedFilteredModelIds(record.modelOverrides)
                        catalogConfigs += ProviderCatalogConfig.gemini(
                            providerId = record.id,
                            apiKey = key,
                            extraModelIds = record.extraModelIds,
                            allowedFilteredModelIds = allowedFilteredModelIds,
                        )
                    }
                    continue
                }
                val target = targets[record.id] ?: continue
                val llm = ProviderCapability.Llm in record.capabilities
                val search = ProviderCapability.WebSearch in record.capabilities &&
                    ProviderCapability.WebSearch in record.protocol.maxCapabilities()
                if (llm || search) {
                    catalogConfigs += ProviderCatalogConfig(
                        providerId = record.id,
                        target = target,
                        autoRefresh = llm,
                        extraModelIds = record.extraModelIds,
                    )
                }
                if (record.protocol == ProviderProtocol.ChatGptOAuth && record.owner != ResourceOwner.Platform) {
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
            publishCatalogsLocked(reusableEntryIndices)
        }
        removedUsageStores.forEach { runCatching { it.close() } }
        return rows
    }

    public suspend fun refreshAllDueOAuth() {
        if (oauthRefreshDraining || closed) return
        val rows = providerMutations.withLock { loadAndSyncProviders() }
        val now = clock.now()
        var mutated = false
        for (record in rows) {
            if (oauthRefreshDraining || closed) break
            if (record.protocol != ProviderProtocol.ChatGptOAuth) continue
            currentCoroutineContext().ensureActive()
            try {
                val tokens = record.tokens ?: continue
                val lastRefresh = record.lastRefreshAt ?: record.createdAt
                val refreshAt = subscriptionRefreshAt(tokens, lastRefresh)
                if (record.health == ProviderHealth.Active && refreshAt > now) continue
                if (oauthRefreshDraining || closed) break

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
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                ProviderStoreLogger.warn(
                    credentialFailure("OAuth refresh maintenance failed for provider '${record.id}'", failure),
                ) {
                    "Continuing OAuth maintenance for remaining providers."
                }
            }
        }
        if (mutated && !closed) syncFromRepository()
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
        } catch (handoff: StorageHandoff) {
            throw handoff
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
        } catch (handoff: StorageHandoff) {
            throw handoff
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
        } catch (handoff: StorageHandoff) {
            throw handoff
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
        } catch (handoff: StorageHandoff) {
            throw handoff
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
                else -> true
            }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        synchronized(oauthRefreshLock) {
            oauthRefreshDraining = true
            oauthRefreshJob = null
        }
        oauthDrainSignal.value = true
        usageStores.values.forEach { runCatching { it.store.close() } }
        usageStores.clear()
        runCatching { catalogManager.close() }
        lastPublishedSnapshots = emptyMap()
        mutableProviderCatalogs.value = emptyList()
        childScope.cancel()
    }

    private suspend fun createOAuthWithResolvedLabel(
        caller: UserContext,
        owner: ResourceOwner,
        explicitLabel: String?,
        payload: CredentialWritePayload,
        now: Instant,
    ): StoredProvider {
        val id = Uuid.random().toString()
        if (explicitLabel != null) {
            return when (val result = repository.createOAuth(caller, owner, id, explicitLabel, payload, now)) {
                is ProviderMutationResult.Success -> result.record
                ProviderMutationResult.LabelConflict ->
                    throw IllegalStateException("A provider named '$explicitLabel' already exists.")
                is ProviderMutationResult.Invalid -> throw IllegalArgumentException(result.message)
                ProviderMutationResult.NotFound -> throw IllegalStateException("Provider creation failed.")
                ProviderMutationResult.Forbidden -> throw IllegalStateException("Provider creation forbidden.")
            }
        }
        val base = if (owner is ResourceOwner.Tenant) "ChatGPT OAuth" else payload.email?.takeIf(String::isNotBlank)
            ?: payload.accountId?.takeIf(String::isNotBlank)
            ?: "ChatGPT OAuth"
        val candidates = sequenceOf(
            base,
            "$base (${id.take(4)})",
            "$base (${id.take(8)})",
            "$base-$id",
        )
        for (candidate in candidates) {
            when (val result = repository.createOAuth(caller, owner, id, candidate, payload, now)) {
                is ProviderMutationResult.Success -> return result.record
                ProviderMutationResult.LabelConflict -> continue
                is ProviderMutationResult.Invalid -> throw IllegalArgumentException(result.message)
                ProviderMutationResult.NotFound -> continue
                ProviderMutationResult.Forbidden -> throw providerRejection(ProviderRejectionReason.FORBIDDEN, "Provider is not writable.")
            }
        }
        throw IllegalStateException("Could not allocate a unique label for the new OAuth provider.")
    }

    private fun extractGeminiAllowedFilteredModelIds(
        rules: List<ProviderModelOverrideRule>,
    ): List<OpenAiModelId> {
        validateModelOverrideRulesForProtocol(rules, protocol = null)
        return rules.asSequence()
            .filter { it.member == ModelOverrideMemberAction.Allow }
            .map { OpenAiModelId(it.pattern) }
            .distinct()
            .toList()
    }

    private fun unwrapMutation(result: ProviderMutationResult, identifier: String): StoredProvider = when (result) {
        is ProviderMutationResult.Success -> result.record
        ProviderMutationResult.NotFound ->
            throw providerRejection(ProviderRejectionReason.CREDENTIAL_NOT_FOUND, "Provider '$identifier' does not exist.")
        ProviderMutationResult.Forbidden ->
            throw providerRejection(ProviderRejectionReason.FORBIDDEN, "Forbidden to modify provider ownership.")
        ProviderMutationResult.LabelConflict ->
            throw providerRejection(ProviderRejectionReason.CREDENTIAL_LABEL_CONFLICT, "A provider with that label already exists.")
        is ProviderMutationResult.Invalid ->
            throw providerRejection(ProviderRejectionReason.INVALID_REQUEST, result.message)
    }
}
