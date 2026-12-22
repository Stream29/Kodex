package io.github.stream29.kodex.openai.modelcatalog

import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.resolveModelInfo
import kotlinx.coroutines.CoroutineScope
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
    public val extraModelIds: List<OpenAiModelId>,
    internal val google: GoogleConnection?,
) {
    public constructor(
        providerId: String,
        target: ProviderTarget,
        extraModelIds: List<OpenAiModelId> = emptyList(),
    ) : this(providerId, target, extraModelIds, null)

    internal data class GoogleConnection(
        val apiKey: String,
        val compatible: Map<OpenAiModelId, ModelInfo>,
        val fallback: List<ModelInfo>,
    ) {
        override fun toString(): String = "GoogleConnection(****)"
    }

    public companion object {
        public fun gemini(
            providerId: String,
            apiKey: String,
            compatible: Map<OpenAiModelId, ModelInfo>,
            fallback: List<ModelInfo>,
        ): ProviderCatalogConfig {
            require(apiKey.isNotBlank())
            require(compatible.all { (id, row) -> row.slug == id })
            require(fallback.all { compatible[it.slug] == it })
            return ProviderCatalogConfig(
                providerId, null, emptyList(), GoogleConnection(apiKey, compatible.toMap(), fallback.toList()),
            )
        }
    }

    init {
        require(providerId.isNotBlank()) { "ProviderCatalogConfig providerId must not be blank." }
    }
}

/**
 * Latest atomically combined catalog snapshot for one provider.
 */
public data class ProviderCatalogSnapshot(
    public val providerId: String,
    public val models: List<ModelInfo>,
    public val status: ModelCatalogStatus,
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
    )

    private val scope: CoroutineScope =
        CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val entriesLock = Any()
    private val entries = linkedMapOf<String, ManagedEntry>()
    private val snapshotsFlow = MutableStateFlow<Map<String, ProviderCatalogSnapshot>>(emptyMap())
    private var closed = false

    /** Observable map of per-provider model catalog snapshots keyed by `providerId`. */
    public val snapshots: StateFlow<Map<String, ProviderCatalogSnapshot>> = snapshotsFlow.asStateFlow()

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion { close() }
    }

    /**
     * Reconciles the managed catalog set to match [configs]: removes omitted
     * providers (closing their stores), updates existing providers in place, and
     * adds new providers in [configs] order.
     */
    public fun syncProviders(configs: List<ProviderCatalogConfig>) {
        val toClose = mutableListOf<ManagedEntry>()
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
                    existing.configFlow.value = config
                    reordered[providerId] = existing
                } else {
                    existing?.let(toClose::add)
                    reordered[providerId] = createManagedEntryLocked(config)
                }
            }
            entries.clear()
            entries.putAll(reordered)
            rebuildSnapshotsLocked()
        }
        toClose.forEach(::closeEntry)
    }

    /** Creates or updates the managed catalog for [config.providerId]. */
    public fun upsertProvider(config: ProviderCatalogConfig) {
        val replaced = synchronized(entriesLock) {
            if (closed) return
            val existing = entries[config.providerId]
            if (existing != null && existing.configFlow.value.sameConnection(config)) {
                existing.configFlow.value = config
                publishEntrySnapshotLocked(config.providerId, existing)
                return
            }
            val created = createManagedEntryLocked(config)
            entries[config.providerId] = created
            publishEntrySnapshotLocked(config.providerId, created)
            existing
        }
        replaced?.let(::closeEntry)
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

    /** Returns the latest published models for [providerId], or empty if unknown. */
    public fun modelsFor(providerId: String): List<ModelInfo> =
        snapshotsFlow.value[providerId]?.models.orEmpty()

    /** Returns the latest diagnostic status for [providerId], or `null` if unknown. */
    public fun statusFor(providerId: String): ModelCatalogStatus? =
        snapshotsFlow.value[providerId]?.status

    /**
     * Resolves [model] against [providerId]'s current catalog, falling back to
     * [BuiltInModelCatalog] when [providerId] is not registered.
     */
    public fun resolve(providerId: String, model: OpenAiModelId): ModelInfo =
        synchronized(entriesLock) {
            val models = snapshotsFlow.value[providerId]?.models ?: BuiltInModelCatalog
            if (entries[providerId]?.configFlow?.value?.google != null) models.first { it.slug == model }
            else resolveModelInfo(models, model)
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

    private fun createManagedEntryLocked(config: ProviderCatalogConfig): ManagedEntry {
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
        )
        val entry = ManagedEntry(configFlow = configFlow, store = store)
        entry.observerJob = scope.launch {
            store.updates.collect {
                synchronized(entriesLock) {
                    if (!closed && entries[config.providerId] === entry) {
                        publishEntrySnapshotLocked(config.providerId, entry)
                    }
                }
            }
        }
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
