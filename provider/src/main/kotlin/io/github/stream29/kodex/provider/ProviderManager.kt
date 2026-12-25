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
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.exactCatalogRow
import io.github.stream29.kodex.app.settings.contract.maxCapabilities
import io.github.stream29.kodex.app.settings.contract.responsesProviderFor
import io.github.stream29.kodex.app.settings.contract.webSearchUnavailableReason
import io.github.stream29.kodex.provider.catalog.ProviderRejectionReason
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.provider.catalog.providerRejection
import io.github.stream29.kodex.backend.http.providerDenial
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageStore
import io.github.stream29.kodex.openai.accountusage.ownedCodexAccountUsageStore
import io.github.stream29.kodex.openai.accountusage.sameCodexUsageAccount
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.modelcatalog.MultiProviderModelCatalogManager
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogSnapshot
import io.github.stream29.kodex.openai.modelcatalog.ownedMultiProviderModelCatalogManager
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** The settings owner applies the pure merge against the current durable revision. */
public interface ToolRoutingConfigPort {
    public val settings: StateFlow<BackendSettings>
    public suspend fun update(
        transform: (current: BackendSettings, persisted: Boolean) -> BackendSettings,
    ): BackendSettings
}

private val ProviderStoreLogger = KotlinLogging.logger {}
public const val DefaultChatGptBaseUrl: String = "https://chatgpt.com/backend-api/codex"
public const val DefaultChatGptAccountBaseUrl: String = "https://chatgpt.com/backend-api"
public val DefaultProviderChangeFallbackInterval: Duration = 30.seconds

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
    private var oauthRefreshJob: Job? = null
    private var closed = false

    private data class ReconciledRemoteCatalog(
        val store: OpenAiModelCatalogStore,
        val source: ModelCatalogSource,
        val baseModels: List<ModelInfo>,
        val effectiveExtraModelIds: List<OpenAiModelId>?,
        val extraEfforts: Map<OpenAiModelId, List<ReasoningEffort>>,
    )

    private fun ProviderCatalogEntry.reconcileBasis(store: OpenAiModelCatalogStore) = ReconciledRemoteCatalog(
        store, catalogStatus.source, baseModels, effectiveExtraModelIds,
        if (provider.protocol == ProviderProtocol.DeepSeekResponses) emptyMap() else buildMap {
            for ((id, metadata) in extraModelMetadata) {
                if (metadata.supportedReasoningLevels.isNotEmpty()) put(id, metadata.supportedReasoningLevels)
            }
        },
    )

    private class PendingTitleAutoBind(
        val providerId: String,
        val store: OpenAiModelCatalogStore,
        @Volatile var resolved: Boolean = false,
        @Volatile var fixedChoice: AgentProviderSelection.Responses? = null,
    )

    private val reconciledRemoteCatalogByProvider = mutableMapOf<String, ReconciledRemoteCatalog>()
    @Volatile
    private var pendingTitleAutoBind: PendingTitleAutoBind? = null

    private val mutableProviders = MutableStateFlow<List<ProviderSummary>>(emptyList())
    public val providersFlow: StateFlow<List<ProviderSummary>> = mutableProviders.asStateFlow()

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
            reconcileSettingsReferences()
        }
        launchCatalogReconcileLoop()
        launchChangeSyncLoop()
        if (enableOAuthRefreshLoop) {
            startOAuthRefreshLoop()
        }
    }

    /**
     * Starts the periodic OAuth token refresh loop if not already running and returns its [Job],
     * or `null` if this manager has been closed. Intended for `worker` / `all` roles.
     */
    @Synchronized
    public fun startOAuthRefreshLoop(): Job? {
        if (closed) return null
        val existing = oauthRefreshJob
        if (existing != null && existing.isActive) return existing
        return childScope.launch {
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
        }.also { oauthRefreshJob = it }
    }

    private fun launchCatalogReconcileLoop() {
        childScope.launch {
            catalogManager.snapshots.collect {
                // Re-read snapshots under the lock: a queued emission may predate a key rotation.
                val pending = writes.withLock {
                    publishCatalogsLocked()
                    hasPendingRemoteCatalogReconcileLocked()
                }
                if (pending) {
                    try {
                        providerMutations.withLock {
                            val stillPending = writes.withLock {
                                publishCatalogsLocked()
                                hasPendingRemoteCatalogReconcileLocked()
                            }
                            if (stillPending) reconcileSettingsReferences()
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
    }

    private fun launchChangeSyncLoop() {
        childScope.launch {
            val signals = Channel<Unit>(Channel.CONFLATED)
            val forwarder = launch {
                try {
                    changeWakeups
                        .retryWhen { failure, _ ->
                            if (failure is CancellationException) return@retryWhen false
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
                    syncFromRepositoryWithRetry()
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
    internal fun publishCatalogsLocked() {
        if (closed) return
        val snapshots = catalogManager.snapshots.value
        val previousSnapshots = lastPublishedSnapshots
        val recordsChanged = loadedRecordsRevision != lastPublishedRecordsRevision
        if (recordsChanged || snapshots !== previousSnapshots) {
            val previousEntries = mutableProviderCatalogs.value
            val nextEntries = loadedRecords.values.mapIndexed { index, record ->
                val snapshot = snapshots[record.id]
                // Equal record revisions guarantee identical row order, including providers without a store.
                if (!recordsChanged && snapshot === previousSnapshots[record.id]) {
                    return@mapIndexed previousEntries[index]
                }
                val liveStore = catalogManager.storeOrNull(record.id)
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
        val provider = record.toSummary()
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

    private fun hasPendingRemoteCatalogReconcileLocked(): Boolean {
        val pending = pendingTitleAutoBind
        if (pending != null) {
            val currentStore = catalogManager.storeOrNull(pending.providerId)
            if (currentStore !== pending.store) {
                pendingTitleAutoBind = null
            } else if (catalogManager.firstRemoteCatalogOrNull(pending.providerId, pending.store) != null) {
                return true
            }
        }
        return mutableProviderCatalogs.value.any { entry ->
            if (entry.provider.protocol == ProviderProtocol.GeminiInteractions ||
                ProviderCapability.Llm !in entry.provider.capabilities
            ) return@any false
            val store = catalogManager.storeOrNull(entry.provider.id) ?: return@any false
            reconciledRemoteCatalogByProvider[entry.provider.id] != entry.reconcileBasis(store)
        }
    }

    public data class ValidatedSettingsChange(
        public val settings: BackendSettings,
        /** Synchronous CAS-time revalidation callback; runs under settings lock without I/O or suspending. */
        public val revalidateAtCas: () -> Unit,
    )

    public suspend fun validateSettingsChange(
        before: BackendSettings,
        settings: BackendSettings,
        acpEnvironment: suspend (String) -> String?,
    ): BackendSettings = validateSettingsChangeWithRevalidation(before, settings, acpEnvironment).settings

    public suspend fun validateSettingsChangeWithRevalidation(
        before: BackendSettings,
        settings: BackendSettings,
        acpEnvironment: suspend (String) -> String?,
    ): ValidatedSettingsChange {
        val (catalogs, storesById) = writes.withLock {
            publishCatalogsLocked()
            val list = mutableProviderCatalogs.value
            val stores = list.associate { it.provider.id to catalogManager.storeOrNull(it.provider.id) }
            list to stores
        }
        val entries = catalogs.associateBy { it.provider.id }
        fun invalid(message: String): Nothing = throw providerRejection(ProviderRejectionReason.INVALID_SETTINGS, message)
        val imageId = settings.toolRouting.imageProviderId
        if (imageId != null && imageId != before.toolRouting.imageProviderId &&
            entries[imageId]?.provider?.capabilities?.contains(ProviderCapability.Image) != true
        ) {
            invalid("Provider '$imageId' does not have Image enabled.")
        }

        val checks = mutableListOf<() -> Unit>()
        val searchId = settings.toolRouting.webSearchProviderId
        if (searchId != null && searchId != before.toolRouting.webSearchProviderId) {
            val store = storesById[searchId]
            fun validateSearch(provider: ProviderSummary?) {
                fun unavailable(reason: String): Nothing = invalid(
                    "Web Search provider '$searchId': $reason Check the connection and run 'provider models refresh $searchId' before binding.",
                )
                if (provider == null || ProviderCapability.WebSearch !in provider.capabilities) {
                    unavailable("Provider is missing or Web search is disabled.")
                }
                if (store == null) unavailable("No active catalog connection.")
                val snapshot = catalogManager.currentSnapshot(searchId, store)
                    ?: unavailable("The catalog connection changed.")
                if (snapshot.selectWebSearchModel(provider.protocol, provider.capabilities) == null) {
                    unavailable(snapshot.status.webSearchUnavailableReason())
                }
            }
            validateSearch(entries[searchId]?.provider)
            checks += { validateSearch(mutableProviderCatalogs.value.firstOrNull { it.provider.id == searchId }?.provider) }
        }
        fun liveEntriesById(): Pair<List<ProviderCatalogEntry>, Map<String, OpenAiModelCatalogStore?>> {
            val summaries = mutableProviders.value
            val liveStores = LinkedHashMap<String, OpenAiModelCatalogStore?>(summaries.size)
            val liveList = summaries.map { summary ->
                val pair = catalogManager.currentStoreAndSnapshot(summary.id)
                liveStores[summary.id] = pair?.first
                liveEntryForSummary(summary, pair?.second, hasLiveStore = pair != null)
            }
            return liveList to liveStores
        }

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
                    val capturedId = target.provider.id
                    val capturedStore = storesById[capturedId]
                    val capturedSource = target.exactCatalogRow(chosen.model)?.source
                    val normalized = if (candidate.providerId == null) chosen.copy(providerId = null) else chosen
                    selection = normalized
                    checks += {
                        val (liveList, liveStores) = liveEntriesById()
                        val liveTarget = liveList.responsesProviderFor(candidate.providerId)
                        if (liveTarget == null ||
                            liveTarget.provider.id != capturedId ||
                            liveStores[capturedId] !== capturedStore ||
                            liveTarget.exactCatalogRow(chosen.model)?.source != capturedSource ||
                            liveTarget.chooseResponses(
                                model = chosen.model,
                                reasoningEffort = chosen.reasoningEffort,
                                serviceTier = chosen.serviceTier,
                            ) != chosen
                        ) {
                            invalid("New session model catalog changed while saving settings; retry the update.")
                        }
                    }
                } else if (candidate.providerId != null) {
                    invalid("Invalid new session provider, model, reasoning effort or service tier.")
                }
            }
            is AgentProviderConfig.Gemini -> if (changed) {
                val target = entries[candidate.providerId]
                val chosen = target?.chooseGemini(candidate.model, candidate.reasoningEffort)
                    ?: invalid("Gemini Interactions provider, model or reasoning effort unavailable. Refresh or select another model.")
                val capturedStore = storesById[candidate.providerId]
                val capturedSource = target.exactCatalogRow(chosen.model)?.source
                selection = chosen
                checks += {
                    val (liveList, liveStores) = liveEntriesById()
                    val liveTarget = liveList.firstOrNull { it.provider.id == candidate.providerId }
                    if (liveTarget == null ||
                        liveStores[candidate.providerId] !== capturedStore ||
                        liveTarget.exactCatalogRow(chosen.model)?.source != capturedSource ||
                        liveTarget.chooseGemini(chosen.model, chosen.reasoningEffort) != chosen
                    ) {
                        invalid("Gemini model catalog changed while saving settings; retry the update.")
                    }
                }
            }
        }

        val title = settings.sessionTitle
        if (!before.sessionTitle.autoBindFirstResponses && title.autoBindFirstResponses) {
            invalid("Session title auto-bind cannot be re-enabled once disabled.")
        }
        val normalizedTitle = if (title != before.sessionTitle && title.providerId != null) {
            val target = entries[title.providerId]
            val choice = target?.chooseResponses(
                model = title.model, reasoningEffort = title.reasoningEffort, forTitle = true,
            ) ?: invalid("Invalid session title provider, model or reasoning effort.")
            val capturedStore = storesById[title.providerId]
            val capturedSource = target.exactCatalogRow(choice.model)?.source
            val finalTitle = title.copy(reasoningEffort = choice.reasoningEffort, autoBindFirstResponses = false)
            checks += {
                val (liveList, liveStores) = liveEntriesById()
                val liveTarget = liveList.firstOrNull { it.provider.id == title.providerId }
                if (liveTarget == null ||
                    liveStores[title.providerId] !== capturedStore ||
                    liveTarget.exactCatalogRow(choice.model)?.source != capturedSource ||
                    liveTarget.chooseResponses(
                        model = choice.model,
                        reasoningEffort = choice.reasoningEffort,
                        forTitle = true,
                    ) != choice
                ) {
                    invalid("Session title model catalog changed while saving settings; retry the update.")
                }
            }
            finalTitle
        } else title

        return ValidatedSettingsChange(
            settings = settings.copy(
                newSession = settings.newSession.copy(providerConfig = selection),
                sessionTitle = normalizedTitle,
            ),
            revalidateAtCas = { checks.forEach { it() } },
        )
    }

    // --- OAuth Lifecycle ---

    public suspend fun validateLoginTarget(target: OpenAiOAuthTarget) {
        childScope.ensureActive()
        when (target) {
            is OpenAiOAuthTarget.CreateNew -> {
                val explicitLabel = target.label?.trim()
                if (explicitLabel != null && repository.findByLabel(explicitLabel) != null) {
                    throw providerRejection(
                        ProviderRejectionReason.CREDENTIAL_LABEL_CONFLICT,
                        "A provider named '$explicitLabel' already exists.",
                    )
                }
            }
            is OpenAiOAuthTarget.Relogin -> {
                val existing = repository.findById(target.credentialId)
                if (existing == null || existing.protocol != ProviderProtocol.ChatGptOAuth) {
                    throw providerRejection(
                        ProviderRejectionReason.CREDENTIAL_NOT_FOUND,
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
        loadAndSyncProviders(firstTitleCandidateId = if (!hadResponsesLlmBefore) committed.id else null)
        reconcileSettingsReferences()
        committed
    }

    // --- CRUD & Connection Testing ---

    /** One discriminated request covers Codex API, DeepSeek Responses and Gemini Interactions. */
    public suspend fun upsertApiKey(request: UpsertApiKeyProviderRequest): ProviderSummary = providerMutations.withLock {
        childScope.ensureActive()
        val hadResponsesLlmBefore = repository.hasResponsesLlmProvider()
        val result = repository.upsertApiKey(request, clock.now())
        val record = unwrapMutation(result, request.id ?: request.label)
        loadAndSyncProviders(firstTitleCandidateId = if (!hadResponsesLlmBefore) record.id else null)
        reconcileSettingsReferences()
        record.toSummary()
    }

    public suspend fun update(request: UpdateProviderRequest): ProviderSummary = providerMutations.withLock {
        childScope.ensureActive()
        val hadResponsesLlmBefore = repository.hasResponsesLlmProvider()
        val result = repository.updateProvider(request, clock.now())
        val record = unwrapMutation(result, request.id)
        loadAndSyncProviders(firstTitleCandidateId = if (!hadResponsesLlmBefore) record.id else null)
        reconcileSettingsReferences()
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
        val (record, store) = writes.withLock {
            catalog.requireProviderLocked(providerId) to catalogManager.storeOrNull(providerId)
        }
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

    public suspend fun getProviderRecord(providerId: String): StoredProvider? = writes.withLock {
        loadedRecords[providerId]
    }

    // --- Sync, OAuth Refresh & Settings Closure ---

    public suspend fun syncFromRepository() {
        val changed = providerMutations.withLock {
            val previous = writes.withLock { loadedRecords.values.toList() }
            val current = loadAndSyncProviders()
            if (current != previous) {
                reconcileSettingsReferences()
                true
            } else false
        }
        if (changed) Unit
    }

    // Hold providerMutations from the read through publication so an older sweep cannot undo a login.
    private suspend fun loadAndSyncProviders(firstTitleCandidateId: String? = null): List<StoredProvider> {
        childScope.ensureActive()
        val rows = repository.listAll()
        val catalogConfigs = mutableListOf<ProviderCatalogConfig>()
        val removedUsageStores = mutableListOf<CodexAccountUsageStore>()
        writes.withLock {
            childScope.ensureActive()
            if (rows == loadedRecords.values.toList()) {
                return rows
            }
            val hadResponsesBefore = loadedRecords.values.any {
                ProviderCapability.Llm in it.capabilities && it.protocol.responsesProtocol != null
            }
            loadedRecords.clear()
            rows.forEach { loadedRecords[it.id] = it }
            loadedRecordsRevision++

            val targets = rows.associate { record ->
                record.id to record.toProviderTarget(defaultChatGptBaseUrl, defaultChatGptAccountBaseUrl)
            }
            for (existingId in usageStores.keys.toList()) {
                if (targets[existingId] == null || loadedRecords[existingId]?.protocol != ProviderProtocol.ChatGptOAuth) {
                    usageStores.remove(existingId)?.store?.let(removedUsageStores::add)
                }
            }

            for (record in rows) {
                if (record.protocol == ProviderProtocol.GeminiInteractions) {
                    val key = record.apiKey
                    if (ProviderCapability.Llm in record.capabilities && !key.isNullOrBlank() && record.geminiStore != null) {
                        catalogConfigs += ProviderCatalogConfig.gemini(
                            record.id, key, record.extraModelIds,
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
            val existingPending = pendingTitleAutoBind
            if (existingPending != null && (catalogManager.storeOrNull(existingPending.providerId) !== existingPending.store ||
                    loadedRecords[existingPending.providerId]?.capabilities?.contains(ProviderCapability.Llm) != true)
            ) {
                pendingTitleAutoBind = null
            }
            val responsesLlmIds = rows.filter {
                ProviderCapability.Llm in it.capabilities && it.protocol.responsesProtocol != null
            }.map { it.id }
            if (firstTitleCandidateId != null &&
                !hadResponsesBefore &&
                responsesLlmIds == listOf(firstTitleCandidateId) &&
                settingsStore.settings.value.sessionTitle.let { it.providerId == null && it.autoBindFirstResponses }
            ) {
                val store = catalogManager.storeOrNull(firstTitleCandidateId)
                if (store != null) {
                    pendingTitleAutoBind = PendingTitleAutoBind(firstTitleCandidateId, store)
                }
            }
            reconciledRemoteCatalogByProvider.entries.removeAll { (id, catalog) ->
                catalogManager.storeOrNull(id) !== catalog.store ||
                    loadedRecords[id]?.capabilities?.contains(ProviderCapability.Llm) != true
            }
            publishCatalogsLocked()
            mutableProviders.value = mutableProviderCatalogs.value.map { it.provider }
        }
        removedUsageStores.forEach { runCatching { it.close() } }
        return rows
    }

    /**
     * Enforces Section 2.1 reference closure atomically using fresh live catalogs on every CAS merge attempt.
     */
    private suspend fun reconcileSettingsReferences() {
        writes.withLock { publishCatalogsLocked() }
        do {
            val changedDuringCas = reconcileCurrentCatalogs()
        } while (changedDuringCas)
    }

    private suspend fun reconcileCurrentCatalogs(): Boolean {
        var reconciledInWinningCas: Map<String, ReconciledRemoteCatalog> = emptyMap()
        var settledPending: PendingTitleAutoBind? = null

        settingsStore.update { current, persisted ->
            val summaries = mutableProviders.value
            val storesById = LinkedHashMap<String, OpenAiModelCatalogStore?>(summaries.size)
            val entries = summaries.map { summary ->
                val pair = catalogManager.currentStoreAndSnapshot(summary.id)
                storesById[summary.id] = pair?.first
                liveEntryForSummary(summary, pair?.second, hasLiveStore = pair != null)
            }
            val snapshot = entries.associate { it.provider.id to it.provider }
            val llms = entries.filter { ProviderCapability.Llm in it.provider.capabilities }
            val currentReconciled = buildMap<String, ReconciledRemoteCatalog> {
                for (entry in entries) {
                    if (entry.provider.protocol == ProviderProtocol.GeminiInteractions) continue
                    if (ProviderCapability.Llm !in entry.provider.capabilities) continue
                    val store = storesById[entry.provider.id] ?: continue
                    put(entry.provider.id, entry.reconcileBasis(store))
                }
            }

            val (validSessionTitle, settled) = reconcileSessionTitle(entries, storesById, current.sessionTitle)
            reconciledInWinningCas = currentReconciled
            settledPending = settled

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
                is AgentProviderConfig.Gemini -> llms.firstOrNull { it.provider.id == currentProvider.providerId && it.provider.protocol == ProviderProtocol.GeminiInteractions }
                    ?.let { currentProvider } ?: llms.firstNotNullOfOrNull { it.chooseGemini() }
                    ?: entries.responsesProviderFor(null)?.chooseResponses()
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

        return writes.withLock {
            if (settledPending != null && pendingTitleAutoBind === settledPending) {
                pendingTitleAutoBind = null
            }
            var changed = false
            for ((id, catalog) in reconciledInWinningCas) {
                val latest = catalogManager.currentSnapshot(id, catalog.store) ?: continue
                val record = loadedRecords[id] ?: continue
                reconciledRemoteCatalogByProvider[id] = catalog
                // A conflated listener can miss an intermediate version read by the winning CAS.
                if (catalogEntry(record, latest, hasLiveStore = true).reconcileBasis(catalog.store) != catalog) changed = true
            }
            changed
        }
    }

    private fun reconcileSessionTitle(
        entries: List<ProviderCatalogEntry>,
        storesById: Map<String, OpenAiModelCatalogStore?>,
        current: SessionTitleSettings,
    ): Pair<SessionTitleSettings, PendingTitleAutoBind?> {
        val providerId = current.providerId
        val pending = pendingTitleAutoBind
        if (providerId == null) {
            if (!current.autoBindFirstResponses) {
                return current to pending
            }
            if (pending == null) return current to null
            val liveStore = storesById[pending.providerId]
            if (liveStore !== pending.store) return current to pending
            val firstRemote = catalogManager.firstRemoteCatalogOrNull(pending.providerId, pending.store)
                ?: return current to null
            val liveEntry = entries.responsesProviderFor(pending.providerId) ?: return current to pending
            if (liveEntry.catalogStatus.source != ModelCatalogSource.Remote) return current to null
            if (!pending.resolved) {
                val firstRemoteEntry = ProviderCatalogEntry(
                    provider = liveEntry.provider,
                    baseModels = firstRemote,
                    catalogStatus = ModelCatalogStatus(source = ModelCatalogSource.Remote, modelCount = firstRemote.size),
                    effectiveExtraModelIds = emptyList(),
                )
                pending.fixedChoice = firstRemoteEntry.chooseResponses(forTitle = true)
                pending.resolved = true
            }
            val fixed = pending.fixedChoice
            val verified = fixed?.let { choice ->
                val remoteOnlyLive = liveEntry.copy(effectiveExtraModelIds = emptyList(), extraModelMetadata = emptyMap())
                remoteOnlyLive.chooseResponses(
                    model = choice.model,
                    reasoningEffort = choice.reasoningEffort,
                    forTitle = true,
                )
            }
            return if (verified != null) {
                SessionTitleSettings(
                    providerId = pending.providerId,
                    model = verified.model,
                    reasoningEffort = verified.reasoningEffort,
                    autoBindFirstResponses = false,
                ) to pending
            } else {
                current.copy(autoBindFirstResponses = false) to pending
            }
        }
        val entry = entries.responsesProviderFor(providerId)
            ?: return current.copy(providerId = null, autoBindFirstResponses = false) to pending
        val choice = entry.chooseResponses(
            model = current.model,
            reasoningEffort = current.reasoningEffort,
            forTitle = true,
        )
        if (choice != null) {
            return current.copy(
                model = choice.model,
                reasoningEffort = choice.reasoningEffort,
                autoBindFirstResponses = false,
            ) to pending
        }
        return if (entry.catalogStatus.source == ModelCatalogSource.Remote) {
            current.copy(providerId = null, autoBindFirstResponses = false) to pending
        } else {
            current to pending
        }
    }

    private fun reconcileResponsesSelection(
        entries: List<ProviderCatalogEntry>,
        current: AgentProviderSelection.Responses,
        persisted: Boolean,
    ): AgentProviderSelection.Responses {
        if (current.providerId == null && !persisted) {
            // Unpersisted initial default checks only the first ordered Responses LLM provider's remote recommendations.
            val first = entries.responsesProviderFor(null) ?: return current
            return first.chooseResponses() ?: current
        }
        if (current.providerId == null) {
            // Saved Automatic remains null; never rewrite saved preferences on catalog refresh or extra-model deletion.
            return current
        }
        // Explicit provider binding stays intact while the provider still exists with LLM enabled.
        if (entries.responsesProviderFor(current.providerId) != null) {
            return current
        }
        // Provider deleted or lost LLM: try only the first ordered Responses LLM remote default, else fall back to Automatic.
        return entries.responsesProviderFor(null)?.chooseResponses() ?: current.copy(providerId = null)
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

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        oauthRefreshJob = null
        usageStores.values.forEach { runCatching { it.store.close() } }
        usageStores.clear()
        runCatching { catalogManager.close() }
        lastPublishedSnapshots = emptyMap()
        mutableProviderCatalogs.value = emptyList()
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
            throw providerRejection(ProviderRejectionReason.CREDENTIAL_NOT_FOUND, "Provider '$identifier' does not exist.")
        ProviderMutationResult.LabelConflict ->
            throw providerRejection(ProviderRejectionReason.CREDENTIAL_LABEL_CONFLICT, "A provider with that label already exists.")
        ProviderMutationResult.GenerationConflict ->
            throw providerRejection(
                ProviderRejectionReason.PROVIDER_GENERATION_CONFLICT,
                "Provider '$identifier' was modified concurrently; reload and retry.",
            )
        is ProviderMutationResult.Invalid ->
            throw providerRejection(ProviderRejectionReason.INVALID_REQUEST, result.message)
    }
}
