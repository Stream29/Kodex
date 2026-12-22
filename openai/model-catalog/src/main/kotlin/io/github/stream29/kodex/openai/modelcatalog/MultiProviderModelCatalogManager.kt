package io.github.stream29.kodex.openai.modelcatalog

import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.builtInCatalog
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
import kotlinx.coroutines.flow.combine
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
public data class ProviderCatalogConfig(
    public val providerId: String,
    public val target: ProviderTarget,
    public val extraModelIds: List<OpenAiModelId> = emptyList(),
    public val enrichWithBuiltIn: Boolean = target.protocol != OpenAiResponsesProtocol.DeepSeekResponses,
    public val fallbackModels: List<ModelInfo> = if (target.protocol == OpenAiResponsesProtocol.DeepSeekResponses) {
        target.protocol.builtInCatalog
    } else BuiltInModelCatalog,
) {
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
                rebuildSnapshotsLocked()
                return
            }
            entries[config.providerId] = createManagedEntryLocked(config)
            rebuildSnapshotsLocked()
            existing
        }
        replaced?.let(::closeEntry)
    }

    /** Removes and closes the managed catalog for [providerId], if present. */
    public fun removeProvider(providerId: String) {
        val removed = synchronized(entriesLock) {
            val entry = entries.remove(providerId) ?: return
            rebuildSnapshotsLocked()
            entry
        }
        closeEntry(removed)
    }

    /** Returns the active [OpenAiModelCatalogStore] for [providerId], or `null` if unknown. */
    public fun storeOrNull(providerId: String): OpenAiModelCatalogStore? =
        synchronized(entriesLock) { entries[providerId]?.store }

    /** Returns the latest published models for [providerId], or empty if unknown. */
    public fun modelsFor(providerId: String): List<ModelInfo> =
        synchronized(entriesLock) {
            entries[providerId]?.let { it.store.snapshotFor(it.configFlow.value).models }
        } ?: emptyList()

    /** Returns the latest diagnostic status for [providerId], or `null` if unknown. */
    public fun statusFor(providerId: String): ModelCatalogStatus? =
        synchronized(entriesLock) {
            entries[providerId]?.let { it.store.snapshotFor(it.configFlow.value).status }
        }

    /**
     * Resolves [model] against [providerId]'s current catalog, falling back to
     * [BuiltInModelCatalog] when [providerId] is not registered.
     */
    public fun resolve(providerId: String, model: OpenAiModelId): ModelInfo {
        val snapshot = synchronized(entriesLock) {
            entries[providerId]?.let { it.store.snapshotFor(it.configFlow.value) }
        }
        return snapshot?.let { resolveModelInfo(it.models, model) }
            ?: resolveModelInfo(BuiltInModelCatalog, model)
    }

    /**
     * Triggers or joins an explicit refresh for [providerId], returning `null` if
     * [providerId] is not registered.
     */
    public suspend fun refresh(providerId: String): ModelCatalogRefreshResult? {
        val store = storeOrNull(providerId) ?: return null
        val result = store.refresh()
        val latestStatus = synchronized(entriesLock) {
            if (closed || entries[providerId]?.store !== store) return null
            rebuildSnapshotsLocked()
            snapshotsFlow.value[providerId]?.status
        }
        return if (latestStatus != null && latestStatus != result.status) {
            result.copy(status = latestStatus)
        } else {
            result
        }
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
            combine(store.models, store.status) { _, _ -> Unit }.collect {
                synchronized(entriesLock) {
                    if (!closed && entries[config.providerId] === entry) {
                        val updated = entry.store.snapshotFor(entry.configFlow.value)
                        if (snapshotsFlow.value[config.providerId] != updated) {
                            val next = LinkedHashMap(snapshotsFlow.value)
                            next[config.providerId] = updated
                            snapshotsFlow.value = next
                        }
                    }
                }
            }
        }
        return entry
    }

    private fun rebuildSnapshotsLocked() {
        val next = LinkedHashMap<String, ProviderCatalogSnapshot>(entries.size)
        for ((providerId, entry) in entries) {
            next[providerId] = entry.store.snapshotFor(entry.configFlow.value)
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
    val before = target
    val after = next.target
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
