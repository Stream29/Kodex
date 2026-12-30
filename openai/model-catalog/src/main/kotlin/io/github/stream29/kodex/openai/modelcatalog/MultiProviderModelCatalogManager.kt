package io.github.stream29.kodex.openai.modelcatalog

import io.github.stream29.kodex.openai.ExtraModelMetadata
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.ModelsDevCatalogClient
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateGeminiExtraModelIds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * Configuration for one provider-isolated model catalog managed by
 * [MultiProviderModelCatalogManager] or [ownedProviderModelCatalog].
 */
@ConsistentCopyVisibility
public data class ProviderCatalogConfig private constructor(
    public val providerId: String,
    public val target: ProviderTarget?,
    internal val google: GoogleConnection?,
    internal val autoRefresh: Boolean = true,
    internal val extraModelIds: List<OpenAiModelId> = emptyList(),
    internal val allowedFilteredModelIds: List<OpenAiModelId> = emptyList(),
) {
    public constructor(
        providerId: String,
        target: ProviderTarget,
        autoRefresh: Boolean = true,
        extraModelIds: List<OpenAiModelId> = emptyList(),
    ) : this(providerId, target, null, autoRefresh, extraModelIds.toList())

    internal data class GoogleConnection(
        val apiKey: String,
    ) {
        override fun toString(): String = "GoogleConnection(****)"
    }

    public companion object {
        public fun gemini(
            providerId: String,
            apiKey: String,
            extraModelIds: List<OpenAiModelId> = emptyList(),
            allowedFilteredModelIds: List<OpenAiModelId> = emptyList(),
        ): ProviderCatalogConfig {
            require(apiKey.isNotBlank())
            return ProviderCatalogConfig(
                providerId = providerId,
                target = null,
                google = GoogleConnection(apiKey),
                extraModelIds = extraModelIds.toList(),
                allowedFilteredModelIds = allowedFilteredModelIds.toList(),
            )
        }
    }

    init {
        require(providerId.isNotBlank()) { "ProviderCatalogConfig providerId must not be blank." }
        if (google == null) {
            validateExtraModelIds(extraModelIds)
            require(allowedFilteredModelIds.isEmpty()) {
                "Only Gemini catalogs may specify allowedFilteredModelIds."
            }
        } else {
            validateGeminiExtraModelIds(extraModelIds)
            validateGeminiAllowedModelIds(allowedFilteredModelIds)
        }
    }
}

/**
 * Latest atomically combined catalog snapshot for one provider.
 *
 * [models] contains only the latest complete remote projection (empty until a complete fetch succeeds).
 * [filteredOutModelIds] carries validated upstream names excluded from [models] (Google only).
 * [rawRemoteModels] is the same successful fetch before catalog projection, or null before first success.
 */
public data class ProviderCatalogSnapshot(
    public val providerId: String,
    public val models: List<ModelInfo>,
    public val status: ModelCatalogStatus,
    public val filteredOutModelIds: Set<OpenAiModelId> = emptySet(),
    public val rawRemoteModels: List<ModelInfo>? = null,
    /** Ordered configured difference from remote and occupied names. Null for search-only stores. */
    public val effectiveExtraModelIds: List<OpenAiModelId>? = null,
    public val extraModelMetadata: Map<OpenAiModelId, ExtraModelMetadata> = emptyMap(),
)

/**
 * Creates a live per-provider catalog backed by [configFlow] and owned by this scope.
 */
public fun CoroutineScope.ownedProviderModelCatalog(
    client: OpenAiClient,
    configFlow: StateFlow<ProviderCatalogConfig>,
): OpenAiModelCatalogStore = OpenAiModelCatalogStoreImpl(
    client = client,
    providerConfigFlow = configFlow,
    scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job])),
)

/**
 * Creates a live per-provider catalog for a fixed [config], owned by this scope.
 */
public fun CoroutineScope.ownedProviderModelCatalog(
    client: OpenAiClient,
    config: ProviderCatalogConfig,
): OpenAiModelCatalogStore = ownedProviderModelCatalog(
    client = client,
    configFlow = MutableStateFlow(config),
)

/**
 * Dynamically manages per-provider [OpenAiModelCatalogStore] instances keyed by
 * `providerId`, isolating remote base model snapshots, diagnostics, backoff, and
 * `extraModelIds` across providers. Model override rules are applied strictly at
 * read/projection boundaries rather than inside the catalog store.
 *
 * Closing this manager cancels and closes all managed per-provider catalogs
 * without closing the shared [client].
 */
public class MultiProviderModelCatalogManager(
    private val client: OpenAiClient,
    parentScope: CoroutineScope,
    private val wallClock: () -> Instant = { Clock.System.now() },
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val jitterFraction: () -> Double = { Random.nextDouble(0.0, 0.1) },
    private val refreshBudget: Duration = DefaultRefreshBudget,
    private val autoRefreshInterval: Duration = DefaultAutoRefreshInterval,
    private val manualRefreshCooldown: Duration = DefaultManualRefreshCooldown,
) : AutoCloseable {

    private class ManagedEntry(
        val configFlow: MutableStateFlow<ProviderCatalogConfig>,
        val store: OpenAiModelCatalogStoreImpl,
        var observerJob: Job? = null,
    ) {
        fun update(config: ProviderCatalogConfig, effects: MutableList<() -> Unit>) {
            if (configFlow.value == config) return
            effects += store.syncManagedConfig { configFlow.value = config }
        }
    }

    private val scope: CoroutineScope =
        CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val entriesLock = Any()
    private val referenceClient = lazy { ModelsDevCatalogClient() }
    private val entries = linkedMapOf<String, ManagedEntry>()
    private val snapshotsFlow = MutableStateFlow<Map<String, ProviderCatalogSnapshot>>(emptyMap())
    private var closed = false

    /** Observable map of per-provider model catalog snapshots keyed by `providerId`. */
    public val snapshots: StateFlow<Map<String, ProviderCatalogSnapshot>> = snapshotsFlow.asStateFlow()

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            close()
            if (referenceClient.isInitialized()) referenceClient.value.close()
        }
    }

    /**
     * Reconciles the managed catalog set to match [configs]: removes omitted
     * providers (closing their stores), updates existing providers in place, and
     * adds new providers in [configs] order.
     */
    public fun syncProviders(configs: List<ProviderCatalogConfig>) {
        val toClose = mutableListOf<ManagedEntry>()
        val effects = mutableListOf<() -> Unit>()
        synchronized(entriesLock) {
            if (closed) return
            val desiredById = linkedMapOf<String, ProviderCatalogConfig>()
            for (config in configs) {
                desiredById[config.providerId] = config
            }
            val removedIds = entries.keys.filter { it !in desiredById }
            for (removedId in removedIds) {
                entries.remove(removedId)?.let(toClose::add)
            }
            val reordered = linkedMapOf<String, ManagedEntry>()
            for ((providerId, config) in desiredById) {
                val existing = entries[providerId]
                if (existing != null && existing.configFlow.value.sameConnection(config)) {
                    existing.update(config, effects)
                    reordered[providerId] = existing
                } else {
                    existing?.let(toClose::add)
                    reordered[providerId] = createManagedEntryLocked(config, effects)
                }
            }
            entries.clear()
            entries.putAll(reordered)
            rebuildSnapshotsLocked()
        }
        toClose.forEach(::closeEntry)
        effects.forEach { it() }
    }

    /** Creates or updates the managed catalog for [config.providerId]. */
    public fun upsertProvider(config: ProviderCatalogConfig) {
        val effects = mutableListOf<() -> Unit>()
        val replaced = synchronized(entriesLock) {
            if (closed) return
            val existing = entries[config.providerId]
            if (existing != null && existing.configFlow.value.sameConnection(config)) {
                existing.update(config, effects)
                publishEntrySnapshotLocked(config.providerId, existing)
                return@synchronized null
            }
            val created = createManagedEntryLocked(config, effects)
            entries[config.providerId] = created
            publishEntrySnapshotLocked(config.providerId, created)
            existing
        }
        replaced?.let(::closeEntry)
        effects.forEach { it() }
    }

    /** Removes and closes the managed catalog for [providerId], if present. */
    public fun removeProvider(providerId: String) {
        val removed = synchronized(entriesLock) {
            val entry = entries.remove(providerId) ?: return
            val current = snapshotsFlow.value
            if (providerId in current) {
                snapshotsFlow.value = LinkedHashMap(current).apply { remove(providerId) }
            }
            entry
        }
        closeEntry(removed)
    }

    /** Returns the active [OpenAiModelCatalogStore] for [providerId], or `null` if unknown. */
    public fun storeOrNull(providerId: String): OpenAiModelCatalogStore? =
        synchronized(entriesLock) { entries[providerId]?.store }

    /** Synchronously pairs the live store and its latest atomic snapshot under the short entries lock. */
    public fun currentStoreAndSnapshot(providerId: String): Pair<OpenAiModelCatalogStore, ProviderCatalogSnapshot>? =
        synchronized(entriesLock) {
            val entry = entries[providerId] ?: return@synchronized null
            entry.store to entry.store.snapshotFor(entry.configFlow.value)
        }

    /** Synchronously reads the latest atomic snapshot only if [expected] is still the active store for [providerId]. */
    public fun currentSnapshot(providerId: String, expected: OpenAiModelCatalogStore): ProviderCatalogSnapshot? =
        synchronized(entriesLock) {
            val entry = entries[providerId]?.takeIf { it.store === expected } ?: return@synchronized null
            entry.store.snapshotFor(entry.configFlow.value)
        }

    /** Returns the first complete remote model list captured on [expected], or `null` if not yet succeeded or retired. */
    public fun firstRemoteCatalogOrNull(providerId: String, expected: OpenAiModelCatalogStore): List<ModelInfo>? =
        synchronized(entriesLock) {
            val entry = entries[providerId]?.takeIf { it.store === expected } ?: return@synchronized null
            entry.store.firstRemoteCatalogIfCompleted()
        }

    /** Returns the latest published models for [providerId], or empty if unknown. */
    public fun modelsFor(providerId: String): List<ModelInfo> =
        snapshotsFlow.value[providerId]?.models.orEmpty()

    /** Returns the latest diagnostic status for [providerId], or `null` if unknown. */
    public fun statusFor(providerId: String): ModelCatalogStatus? =
        snapshotsFlow.value[providerId]?.status

    /**
     * Resolves [model] against [providerId]'s current catalog without fabricating built-in fallback rows.
     * @throws NoSuchElementException if the provider has no live catalog or the model is not a member.
     */
    public fun resolve(providerId: String, model: OpenAiModelId): ModelInfo =
        synchronized(entriesLock) {
            entries[providerId]?.store?.resolve(model) ?: throw NoSuchElementException("No active catalog")
        }

    public suspend fun refresh(providerId: String): ModelCatalogRefreshResult? =
        storeOrNull(providerId)?.let { refresh(providerId, it) }

    /** A replacement never inherits a request accepted for the previous store. */
    public suspend fun refresh(
        providerId: String,
        expected: OpenAiModelCatalogStore,
    ): ModelCatalogRefreshResult? = withCurrentStore(providerId, expected) { it.refresh() }

    public suspend fun awaitInitial(providerId: String, expected: OpenAiModelCatalogStore) {
        withCurrentStore(providerId, expected) { it.awaitInitial() }
    }

    /** False if this search lost its store or the refresh it joined was superseded. */
    public suspend fun awaitForSearch(providerId: String, expected: OpenAiModelCatalogStore): Boolean =
        withCurrentStore(providerId, expected) { it.awaitForSearch() } == true

    private suspend fun <T> withCurrentStore(
        providerId: String,
        expected: OpenAiModelCatalogStore,
        action: suspend (OpenAiModelCatalogStoreImpl) -> T,
    ): T? {
        val entry = synchronized(entriesLock) {
            entries[providerId]?.takeIf { it.store === expected } ?: return null
        }
        val result = action(entry.store)
        synchronized(entriesLock) {
            if (entries[providerId] !== entry) return null
            // Publish the latest snapshot but return this attempt's own receipt.
            publishEntrySnapshotLocked(providerId, entry)
        }
        return result
    }

    override fun close() {
        val allEntries = synchronized(entriesLock) {
            if (closed) return
            closed = true
            val snapshot = entries.values.toList()
            entries.clear()
            snapshotsFlow.value = emptyMap()
            snapshot
        }
        allEntries.forEach(::closeEntry)
        scope.cancel()
    }

    private fun createManagedEntryLocked(config: ProviderCatalogConfig, effects: MutableList<() -> Unit>): ManagedEntry {
        val configFlow = MutableStateFlow(config)
        val store = OpenAiModelCatalogStoreImpl(
            client = client,
            providerConfigFlow = configFlow,
            scope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job])),
            wallClock = wallClock,
            timeSource = timeSource,
            jitterFraction = jitterFraction,
            refreshBudget = refreshBudget,
            autoRefreshInterval = autoRefreshInterval,
            manualRefreshCooldown = manualRefreshCooldown,
            sharedReference = referenceClient,
        )
        val entry = ManagedEntry(configFlow = configFlow, store = store)
        effects += store.syncManagedConfig {}
        // Never re-enter entriesLock synchronously from an emission under stateLock.
        entry.observerJob = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            store.updates.collect {
                synchronized(entriesLock) {
                    if (!closed && entries[config.providerId] === entry) {
                        publishEntrySnapshotLocked(config.providerId, entry)
                    }
                }
            }
        }
        effects += { entry.observerJob?.start() }
        return entry
    }

    private fun publishEntrySnapshotLocked(providerId: String, entry: ManagedEntry): ProviderCatalogSnapshot {
        val current = snapshotsFlow.value
        val updated = entry.store.snapshotFor(entry.configFlow.value)
        if (current[providerId] != updated) {
            snapshotsFlow.value = LinkedHashMap(current).apply { put(providerId, updated) }
        }
        return updated
    }

    private fun rebuildSnapshotsLocked() {
        val previous = snapshotsFlow.value
        val next = LinkedHashMap<String, ProviderCatalogSnapshot>(entries.size)
        for ((providerId, entry) in entries) {
            val updated = entry.store.snapshotFor(entry.configFlow.value)
            next[providerId] = previous[providerId]?.takeIf { it == updated } ?: updated
        }
        snapshotsFlow.value = next
    }

    private fun closeEntry(entry: ManagedEntry) {
        entry.observerJob?.cancel()
        entry.store.close()
    }
}

private fun validateGeminiAllowedModelIds(allowedModelIds: List<OpenAiModelId>) {
    val seen = hashSetOf<String>()
    for (id in allowedModelIds) {
        val raw = id.value
        require(raw.isNotBlank() && raw == raw.trim()) {
            "Gemini allowed model ID must not be blank or have leading/trailing whitespace: '$raw'."
        }
        require(!raw.startsWith("models/") && '/' !in raw) {
            "Gemini allowed model ID must be a single-segment exact model slug without 'models/' or '/': '$raw'."
        }
        require(raw.none { it.isWhitespace() || it.isISOControl() }) {
            "Gemini allowed model ID must not contain whitespace or control characters: '$raw'."
        }
        require(seen.add(raw)) {
            "Duplicate Gemini allowed model ID: '$raw'."
        }
    }
}

/** ManagedEntry identity is the connection generation. Never publish credentials or their hashes as keys. */
internal fun ProviderCatalogConfig.sameConnection(next: ProviderCatalogConfig): Boolean {
    if (providerId != next.providerId) return false
    if (google != null || next.google != null) return google?.apiKey == next.google?.apiKey
    val before = checkNotNull(target)
    val after = checkNotNull(next.target)
    val beforeAccountId = before.chatGptAccountId?.takeIf(String::isNotBlank)
    val afterAccountId = after.chatGptAccountId?.takeIf(String::isNotBlank)
    if (before.protocol != after.protocol || before.baseUrl.trimEnd('/') != after.baseUrl.trimEnd('/') ||
        beforeAccountId != afterAccountId
    ) return false
    return (before.protocol == OpenAiResponsesProtocol.ChatGptOAuth && beforeAccountId != null) ||
        before.bearerToken == after.bearerToken
}

/** Creates a [MultiProviderModelCatalogManager] owned by this scope. */
public fun CoroutineScope.ownedMultiProviderModelCatalogManager(
    client: OpenAiClient,
): MultiProviderModelCatalogManager = MultiProviderModelCatalogManager(
    client = client,
    parentScope = this,
)
