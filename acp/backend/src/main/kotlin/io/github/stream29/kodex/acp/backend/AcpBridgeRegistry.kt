package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private const val MaxConfigSettlementAttempts = 16

/** Owns the process for each active ACP binding, independently of Agent/Turn residency. */
public class DefaultAcpBridgeRegistry(
    private val scope: CoroutineScope,
    private val configService: AcpClientConfigService,
    private val envProvider: AcpEnvironmentBridgeProvider,
    private val storageForAgent: suspend (AgentId) -> MutableKodexAgentStorage,
    private val injectKodexSystemPrompt: Boolean = true,
    private val loadAgentPath: suspend (AgentId) -> List<Int> = { listOf(it.value) },
    private val idleTtl: Duration = 5.minutes,
) : AcpBridgeRegistry {
    private class Entry(val generation: Long?, val handle: AcpBridgeHandle) {
        val promptMutex = Mutex()
        val configMutex = Mutex()
        // A prompt can settle the durable cursor/settings after the last ACP update.
        val settledOperations = MutableStateFlow(0L)
        var pins = 0
        var idleLease: Job? = null
    }

    private data class Binding(
        val frontier: MainTrackFrontier,
        val settings: KodexAgentSettings,
        val runner: AgentRunnerSettings.Acp,
        val cursor: ContinuationCursor.Acp?,
    )

    init { require(idleTtl >= Duration.ZERO) { "ACP bridge idle TTL must not be negative." } }

    private val lock = Any()
    private val entries = MutableStateFlow<Map<AcpBridgeKey, Entry>>(emptyMap())
    private val disconnectedThrough = mutableMapOf<String, Long>()
    private var closed = false
    private val ownerCompletion = scope.coroutineContext[Job]?.invokeOnCompletion { shutdown() }

    internal suspend fun <T> withBridge(key: AcpBridgeKey, block: suspend (AcpBridgeHandle) -> T): T =
        withEntry(key) { entry ->
            entry.promptMutex.withLock {
                requireCurrent(key, entry)
                block(entry.handle)
            }
        }

    internal suspend fun resolveClient(key: AcpBridgeKey): AcpClientConfig {
        val id = key.clientConfigId
        val client = configService.getClientConfig(id) ?: throw AcpClientUnavailableException(id)
        require(client.environmentId == key.cwd.environmentId) {
            "ACP client '$id' is not bound to environment '${key.cwd.environmentId}'."
        }
        return client
    }

    internal fun ensureEnvironmentOnline(clientConfig: AcpClientConfig): Unit {
        envProvider.requireOnlineEnvironment(clientConfig.environmentId)
    }

    override suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean {
        val env = envProvider.resolveEnvironmentById(envId)
        if (env?.online != true || (env.generation != null && env.generation != generation)) return false
        return synchronized(lock) {
            !closed && scope.isActive && !isDisconnected(envId, generation) && entries.value.any { (key, entry) ->
                key.agentId == agentId && key.cwd.environmentId == envId &&
                    entry.handle.hasLiveProcess(invocationId, envId, generation)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeConfigOptions(key: AcpBridgeKey): Flow<List<AcpConfigOption>> = flow {
        val storage = storageForAgent(key.agentId)
        val initial = storage.readBindingForObservation(key)
        emit(initial?.runner?.lastKnownConfigOptions.orEmpty())
        entries.map { it[key] }.distinctUntilChanged().flatMapLatest { entry ->
            if (entry == null) flowOf(null)
            else combine(entry.handle.sessionConfig, entry.settledOperations) { _, _ -> entry }
        }.collect { entry ->
            val binding = storage.readBindingForObservation(key)
            val snapshot = entry?.handle?.currentSessionConfig(key.clientConfigId, key.cwd)
            emit(
                snapshot?.takeIf { entries.value[key] === entry && it.matchesContinuation(binding?.cursor) }?.options
                    ?: binding?.runner?.lastKnownConfigOptions.orEmpty(),
            )
        }
    }.distinctUntilChanged()

    /**
     * Reconciles desired overrides on a reusable live session at a Turn safe point.
     * Returns null if that session is not attached; never opens a bridge or writes Agent history.
     */
    public suspend fun reconcileLiveConfigOptions(
        key: AcpBridgeKey,
        externalSessionId: String,
        overrides: Map<String, String>,
    ): List<AcpConfigOption>? {
        val entry = synchronized(lock) {
            entries.value[key]?.also { pin(it) }
        } ?: return null
        try {
            return entry.promptMutex.withLock {
                entry.configMutex.withLock {
                    requireCurrent(key, entry)
                    val handle = entry.handle
                    if (!handle.isAttachedTo(key.clientConfigId, key.cwd, externalSessionId)) return null
                    handle.reconcileConfigOverrides(key.clientConfigId, key.cwd.path, externalSessionId, overrides) {
                        requireCurrent(key, entry)
                    }
                }
            }
        } finally {
            release(key, entry)
        }
    }

    override suspend fun setConfigOption(key: AcpBridgeKey, configId: String, value: String): List<AcpConfigOption> {
        val client = resolveClient(key)
        ensureEnvironmentOnline(client)
        require(!(isAgyCommand(client.command) && configId == "mode")) { "Mode is fixed to accept-edits for agy sessions." }
        return withEntry(key) { entry ->
            // Unlike prompts/compaction this does not acquire promptMutex. Keep this lock until
            // both the peer request and its durable settlement have completed.
            entry.configMutex.withLock {
                requireCurrent(key, entry)
                val storage = storageForAgent(key.agentId)
                val binding = checkNotNull(storage.readBinding(key)) { "The ACP execution binding changed." }
                val cursor = checkNotNull(binding.cursor) { "No durable ACP session is available to change this option." }
                val handle = entry.handle
                if (!handle.isAttachedTo(key.clientConfigId, key.cwd, cursor.externalSessionId)) {
                    val attached = handle.ensureAttached(
                        client, key.cwd.path, cursor.externalSessionId, binding.runner.providerConfig.configOverrides,
                    )
                    if (attached is AcpAttachResult.ExternalMissing) {
                        throw IllegalStateException(
                            "ACP session '${attached.externalSessionId}' is no longer available to change this option: ${attached.cause.message}",
                            attached.cause,
                        )
                    }
                }
                storage.readSettlementBinding(key, binding)
                currentCoroutineContext().ensureActive()
                // Once the write can reach the peer, finish its bounded RPC and local settlement
                // even if the caller stops waiting. Never replay it on a storage CAS conflict.
                withContext(NonCancellable) {
                    val observed = handle.setLiveConfigOptions(
                        key.clientConfigId, key.cwd.path, cursor.externalSessionId, mapOf(configId to value),
                        requireConfirmation = true,
                        beforeWrite = {
                            requireCurrent(key, entry)
                            storage.readSettlementBinding(key, binding)
                        },
                    )
                    val confirmedValue = checkNotNull(observed.firstOrNull { it.id == configId }?.currentValue) {
                        "The ACP client did not confirm option '$configId'."
                    }
                    storage.persistConfirmedConfig(key, binding, configId, confirmedValue, observed)
                    observed
                }
            }
        }
    }

    private suspend fun MutableKodexAgentStorage.persistConfirmedConfig(
        key: AcpBridgeKey,
        original: Binding,
        configId: String,
        value: String,
        options: List<AcpConfigOption>,
    ) {
        repeat(MaxConfigSettlementAttempts) { attempt ->
            val (frontier, settings, runner) = readSettlementBinding(key, original)
            val next = settings.copy(
                runner = runner.copy(
                    providerConfig = runner.providerConfig.copy(
                        configOverrides = runner.providerConfig.configOverrides + (configId to value),
                    ),
                    lastKnownConfigOptions = options,
                ),
            )
            if (settings == next) return
            try {
                commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(next))
                return
            } catch (conflict: MainTrackFrontierMismatchException) {
                // Unrelated work may advance the main track while the prompt is running.
                // Re-read and merge only while the original turn and continuation still match.
                if (conflict.actual.turnClock != original.frontier.turnClock ||
                    conflict.actual.revertClock != original.frontier.revertClock ||
                    attempt == MaxConfigSettlementAttempts - 1
                ) throw conflict
            }
        }
    }

    private suspend fun KodexAgentStorage.readSettlementBinding(key: AcpBridgeKey, original: Binding): Binding {
        val current = readBinding(key)
        check(current != null && current.frontier.revertClock == original.frontier.revertClock &&
            current.frontier.turnClock == original.frontier.turnClock && current.cursor == original.cursor
        ) { "The ACP continuation or turn changed while updating config options." }
        return current
    }

    private suspend fun KodexAgentStorage.readBindingForObservation(key: AcpBridgeKey): Binding? =
        try {
            readBinding(key)
        } catch (_: RevertClockMismatchException) {
            readBinding(key)
        }

    private suspend fun KodexAgentStorage.readBinding(key: AcpBridgeKey): Binding? {
        val frontier = currentMainTrackFrontier()
        if (frontier.mainTrackIndex < 0) return null
        val settings = getLastCommitsIn(
            0..frontier.mainTrackIndex, AgentCommitType.SettingsTypes, limit = 1, expectedRevertClock = frontier.revertClock,
        ).lastOrNull()?.commit as? KodexAgentSettings ?: return null
        val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
        if (settings.cwd != key.cwd || runner.providerConfig.clientConfigId != key.clientConfigId) return null
        return Binding(frontier, settings, runner, activeAcpContinuation(settings, frontier))
    }

    override suspend fun onEnvironmentDisconnected(envId: String, generation: Long) {
        val removed = synchronized(lock) {
            if (closed) return
            disconnectedThrough.merge(envId, generation) { previous, disconnected -> maxOf(previous, disconnected) }
            detachEntries { key, entry ->
                key.cwd.environmentId == envId && entry.handle.matchesGeneration(envId, generation)
            }
        }
        removed.forEach { it.handle.retire(AcpEnvironmentOfflineException(envId)) }
    }

    override suspend fun closeAgent(agentId: AgentId) {
        removeEntries { key, _ -> key.agentId == agentId }.forEach { it.handle.close() }
    }

    override suspend fun close() {
        shutdown()
        ownerCompletion?.dispose()
    }

    private fun shutdown() {
        val removed = synchronized(lock) {
            closed = true
            disconnectedThrough.clear()
            detachEntries { _, _ -> true }
        }
        removed.forEach { it.handle.close() }
    }

    private fun removeEntries(predicate: (AcpBridgeKey, Entry) -> Boolean): List<Entry> =
        synchronized(lock) { detachEntries(predicate) }

    private fun detachEntries(predicate: (AcpBridgeKey, Entry) -> Boolean): List<Entry> {
        val removed = entries.value.filter { (key, entry) -> predicate(key, entry) }
        if (removed.isEmpty()) return emptyList()
        entries.value = entries.value - removed.keys
        return removed.values.toList().onEach { it.idleLease?.cancel() }
    }

    private fun requireCurrent(key: AcpBridgeKey, entry: Entry) {
        if (entries.value[key] !== entry || !scope.isActive) {
            throw RecoverableTurnInterruptionException("The ACP bridge binding has been retired.")
        }
    }

    private fun isDisconnected(environmentId: String, generation: Long): Boolean =
        disconnectedThrough[environmentId]?.let { generation <= it } == true

    private suspend fun <T> withEntry(key: AcpBridgeKey, block: suspend (Entry) -> T): T {
        val entry = acquire(key)
        try {
            return block(entry)
        } finally {
            release(key, entry)
        }
    }

    private fun acquire(key: AcpBridgeKey): Entry {
        val envId = key.cwd.environmentId
        while (true) {
            val existing = entries.value[key]
            val generation = envProvider.requireOnlineEnvironment(envId).generation
            val (entry, replaced) = synchronized(lock) {
                check(!closed && scope.isActive) { "The ACP bridge registry is closed." }
                // Do not use an environment lookup made before a concurrent replacement.
                if (entries.value[key] !== existing) return@synchronized null
                if (generation != null && isDisconnected(envId, generation)) throw AcpEnvironmentOfflineException(envId)
                val sameGeneration = existing?.takeIf { generation == null || it.generation == generation }
                val entry = sameGeneration ?: Entry(
                    generation,
                    AcpBridgeHandle(
                        scope, key.agentId, configService, envProvider, injectKodexSystemPrompt,
                        loadAgentPath = { loadAgentPath(key.agentId) }, registryManaged = true, expectedGeneration = generation,
                    ),
                )
                val replaced = existing?.takeIf { it !== entry }
                replaced?.idleLease?.cancel()
                pin(entry)
                if (entry !== existing) entries.value = entries.value + (key to entry)
                entry to replaced
            } ?: continue
            replaced?.handle?.retire(AcpEnvironmentOfflineException(envId, "The ACP environment connection changed."))
            return entry
        }
    }

    private fun pin(entry: Entry) {
        entry.pins++
        entry.idleLease?.cancel()
        entry.idleLease = null
    }

    private fun release(key: AcpBridgeKey, entry: Entry) {
        val lease = synchronized(lock) {
            entry.pins--
            entry.settledOperations.value++
            if (entries.value[key] !== entry || entry.pins != 0) return
            scope.launch(start = CoroutineStart.LAZY) {
                delay(idleTtl)
                val timer = currentCoroutineContext()[Job]
                val expired = synchronized(lock) {
                    if (entries.value[key] !== entry || entry.pins != 0 || entry.idleLease !== timer) false
                    else {
                        entries.value = entries.value - key
                        entry.idleLease = null
                        true
                    }
                }
                if (expired) entry.handle.close()
            }.also { entry.idleLease = it }
        }
        lease.start()
    }
}
