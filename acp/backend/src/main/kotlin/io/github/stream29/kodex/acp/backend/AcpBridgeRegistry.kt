package io.github.stream29.kodex.acp.backend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

private val AcpRegistryLogger = KotlinLogging.logger {}

/** Process ownership is shared by cloud workers; protocol state stays on the worker that opened it. */
public interface AcpBridgeDirectory {
    public suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean
    public suspend fun currentLiveAttachment(
        agentId: AgentId, invocationId: String, envId: String, generation: Long,
    ): LiveAcpAttachment?
    public suspend fun publishAttachment(attachment: LiveAcpAttachment)
    public suspend fun closeAgent(agentId: AgentId)
}

/** Outcome of [DefaultAcpBridgeRegistry.awaitEnvironmentAvailable]. */
internal enum class AcpEnvironmentWaitResult {
    AlreadyOnline,
    EnvironmentOnline,
    ControlsChanged,
}

/** Owns the process for each active ACP binding, independently of Agent/Turn residency. */
public class DefaultAcpBridgeRegistry(
    private val scope: CoroutineScope,
    private val configService: AcpClientConfigService,
    private val envProvider: AcpEnvironmentBridgeProvider,
    private val storageForAgent: suspend (AgentId) -> KodexAgentStorage,
    private val injectKodexSystemPrompt: Boolean = true,
    private val loadAgentPath: suspend (AgentId) -> List<Int> = { listOf(it.value) },
    private val idleTtl: Duration = 5.minutes,
    internal val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val nextAttachmentGeneration: () -> Long = DefaultAttachmentGenerationSequence,
) : AcpBridgeRegistry {
    private class Entry(val generation: Long?, val handle: AcpBridgeHandle) {
        val promptMutex = Mutex()
        // A prompt can settle the durable cursor/settings after the last ACP update.
        val settledOperations = MutableStateFlow(0L)
        var pins = 0
        var acquireCount = 0L
        var retireOnRelease = false
        var idleLease: Job? = null
    }

    private data class CatalogLookupKey(
        val nonce: Long,
        val clientConfigId: String,
    )

    private data class EntrySnapshot(
        val key: AcpBridgeKey,
        val entry: Entry,
        val acquireCount: Long,
        val attachmentIdentity: Any?,
    )

    private data class ObservedBinding(
        val runner: AgentRunnerSettings.Acp,
        val cursor: Continuation.Acp?,
    )

    init { require(idleTtl >= Duration.ZERO) { "ACP bridge idle TTL must not be negative." } }

    private val lock = Any()
    private val entries = MutableStateFlow<Map<AcpBridgeKey, Entry>>(emptyMap())
    private val inFlightCatalogLookups = mutableMapOf<CatalogLookupKey, Deferred<Result<AcpClientConfig?>>>()
    private val disconnectedThrough = mutableMapOf<String, Long>()
    private var closed = false
    private val closedSignal = CompletableDeferred<Unit>()
    private val deletionSubscription = configService.onClientDeleted(::retireClient)
    private val catalogReconcileJob: Job = scope.launch(
        CoroutineName("acp-bridge-catalog-reconcile"),
        start = CoroutineStart.UNDISPATCHED,
    ) {
        configService.streamCatalogNonce()
            .drop(1)
            .collect { nonce ->
                reconcileCatalogAtNonce(nonce)
            }
    }
    private val ownerCompletion = scope.coroutineContext[Job]?.invokeOnCompletion { shutdown() }

    internal suspend fun <T> withBridgeChecked(
        key: AcpBridgeKey,
        block: suspend (AcpBridgeHandle, AcpClientConfig, requireCurrent: () -> Unit) -> T,
    ): T = withEntry(key) { entry ->
        entry.promptMutex.withLock {
            requireCurrent(key, entry)
            val client = resolveClient(key)
            requireCurrent(key, entry)
            block(entry.handle, client) { requireCurrent(key, entry) }
        }
    }

    internal suspend fun resolveClient(key: AcpBridgeKey): AcpClientConfig =
        resolveClient(key, lookupNonce = null)

    private suspend fun resolveClient(key: AcpBridgeKey, lookupNonce: Long?): AcpClientConfig {
        val id = key.clientConfigId
        val snapshots = snapshotActiveEntries(clientConfigId = id)
        val client = if (lookupNonce != null) {
            loadClientConfigForNonce(lookupNonce, id)
        } else {
            configService.getClientConfig(id)
        }
        if (client == null) {
            retireSnapshotIfUnchanged(snapshots) { true }
            throw AcpClientUnavailableException(id)
        }
        if (client.environmentId != key.cwd.environmentId) {
            retireSnapshotIfUnchanged(snapshots) { snapKey ->
                client.environmentId != snapKey.cwd.environmentId
            }
            throw AcpClientUnavailableException(
                id,
                "ACP client '$id' is not bound to environment '${key.cwd.environmentId}'.",
            )
        }
        return client
    }

    private suspend fun loadClientConfigForNonce(nonce: Long, clientConfigId: String): AcpClientConfig? {
        val lookupKey = CatalogLookupKey(nonce, clientConfigId)
        val pending = synchronized(lock) {
            if (closed || !scope.isActive) return@synchronized null
            inFlightCatalogLookups[lookupKey]?.let { it to false }
                ?: scope.async(start = CoroutineStart.LAZY) {
                    try {
                        Result.success(configService.getClientConfig(clientConfigId))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                }.also { inFlightCatalogLookups[lookupKey] = it } to true
        } ?: return configService.getClientConfig(clientConfigId)
        val (deferred, created) = pending
        if (created) {
            deferred.invokeOnCompletion {
                synchronized(lock) {
                    if (inFlightCatalogLookups[lookupKey] === deferred) {
                        inFlightCatalogLookups.remove(lookupKey)
                    }
                }
            }
            deferred.start()
        }
        val result = try {
            deferred.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("The ACP bridge registry is closed.", cancelled)
        }
        return result.getOrThrow()
    }

    private fun snapshotActiveEntries(clientConfigId: String? = null): List<EntrySnapshot> = synchronized(lock) {
        entries.value.mapNotNull { (key, entry) ->
            if (entry.retireOnRelease) return@mapNotNull null
            if (clientConfigId != null && key.clientConfigId != clientConfigId) return@mapNotNull null
            EntrySnapshot(
                key = key,
                entry = entry,
                acquireCount = entry.acquireCount,
                attachmentIdentity = entry.handle.currentAttachmentIdentity(),
            )
        }
    }

    private fun retireSnapshotIfUnchanged(
        snapshots: List<EntrySnapshot>,
        isInvalid: (AcpBridgeKey) -> Boolean,
    ): Boolean {
        if (snapshots.isEmpty()) return false
        val toClose = mutableListOf<Entry>()
        var needsRecheck = false
        synchronized(lock) {
            for (snap in snapshots) {
                if (!isInvalid(snap.key)) continue
                val current = entries.value[snap.key]
                if (current !== snap.entry) continue
                if (current.retireOnRelease) continue
                val sameAcquire = current.acquireCount == snap.acquireCount
                val sameAttachment = current.handle.currentAttachmentIdentity() === snap.attachmentIdentity
                if (!sameAcquire || !sameAttachment) {
                    needsRecheck = true
                    continue
                }
                current.retireOnRelease = true
                if (current.pins == 0) {
                    entries.value = entries.value - snap.key
                    current.idleLease?.cancel()
                    current.idleLease = null
                    toClose += current
                }
            }
        }
        toClose.forEach { it.handle.close() }
        return needsRecheck
    }

    private suspend fun reconcileCatalogAtNonce(nonce: Long) {
        val snapshots = snapshotActiveEntries()
        if (snapshots.isEmpty()) return
        for ((clientId, group) in snapshots.groupBy { it.key.clientConfigId }) {
            val client = try {
                loadClientConfigForNonce(nonce, clientId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AcpRegistryLogger.warn(failure) {
                    "Skipping ACP bridge catalog reconciliation for client '$clientId' after transient lookup failure."
                }
                continue
            }
            val needsRecheck = retireSnapshotIfUnchanged(group) { key ->
                client == null || client.environmentId != key.cwd.environmentId
            }
            if (needsRecheck) {
                val recheckSnapshots = snapshotActiveEntries(clientConfigId = clientId)
                if (recheckSnapshots.isEmpty()) continue
                val refreshed = try {
                    configService.getClientConfig(clientId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AcpRegistryLogger.warn(failure) {
                        "Skipping ACP bridge recheck for client '$clientId' after transient lookup failure."
                    }
                    continue
                }
                retireSnapshotIfUnchanged(recheckSnapshots) { key ->
                    refreshed == null || refreshed.environmentId != key.cwd.environmentId
                }
            }
        }
    }

    internal suspend fun awaitEnvironmentAvailable(
        key: AcpBridgeKey,
        host: ProviderHost,
        baselineControlsVersion: Long? = null,
    ): AcpEnvironmentWaitResult {
        currentCoroutineContext().ensureActive()
        host.requireActiveTurn()
        val client = resolveClient(key)
        val envId = client.environmentId
        if (isEnvironmentReady(envId)) {
            return AcpEnvironmentWaitResult.AlreadyOnline
        }
        val baselineVersion = baselineControlsVersion ?: host.currentControlsVersion()
        return awaitEnvironmentOffline(key, host, envId, baselineVersion)
    }

    private fun isEnvironmentReady(envId: String): Boolean =
        isDescriptorReady(envId, envProvider.resolveEnvironmentById(envId))

    private fun isDescriptorReady(envId: String, descriptor: AcpEnvironmentDescriptor?): Boolean {
        val open = synchronized(lock) { !closed && scope.isActive }
        check(open) { "The ACP bridge registry is closed." }
        if (descriptor == null || !descriptor.online) return false
        val generation = descriptor.generation ?: return true
        return synchronized(lock) {
            check(!closed && scope.isActive) { "The ACP bridge registry is closed." }
            !isDisconnected(envId, generation)
        }
    }

    private suspend fun awaitEnvironmentOffline(
        key: AcpBridgeKey,
        host: ProviderHost,
        envId: String,
        baselineVersion: Long,
    ): AcpEnvironmentWaitResult = coroutineScope {
        val outcome = CompletableDeferred<AcpEnvironmentWaitResult>()
        val catalogCheckSignals = Channel<Long?>(Channel.CONFLATED)
        val deletionHook = configService.onClientDeleted { deletedId ->
            if (deletedId == key.clientConfigId) {
                catalogCheckSignals.trySend(null)
            }
        }

        suspend fun failOutcome(failure: Throwable) {
            if (failure !is CancellationException || currentCoroutineContext().isActive) {
                outcome.completeExceptionally(failure)
            }
        }

        val envWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                envProvider.observeEnvironments()
                    .map { descriptors -> descriptors.firstOrNull { it.environmentId == envId } }
                    .distinctUntilChangedBy { descriptor -> descriptor?.let { it.online to it.generation } }
                    .collect { descriptor ->
                        if (isDescriptorReady(envId, descriptor) && isEnvironmentReady(envId)) {
                            host.requireActiveTurn()
                            resolveClient(key)
                            outcome.complete(AcpEnvironmentWaitResult.EnvironmentOnline)
                        }
                    }
            } catch (failure: Throwable) {
                failOutcome(failure)
                if (failure is CancellationException) throw failure
            }
        }

        val controlsWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                host.observeControlsVersion().collect { version ->
                    if (version > baselineVersion) {
                        outcome.complete(AcpEnvironmentWaitResult.ControlsChanged)
                    }
                }
            } catch (failure: Throwable) {
                failOutcome(failure)
                if (failure is CancellationException) throw failure
            }
        }

        val catalogWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                configService.streamCatalogNonce()
                    .drop(1)
                    .collect { nonce -> catalogCheckSignals.trySend(nonce) }
            } catch (failure: Throwable) {
                failOutcome(failure)
                if (failure is CancellationException) throw failure
            }
        }

        val clientVerifier = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                for (nonce in catalogCheckSignals) {
                    try {
                        resolveClient(key, lookupNonce = nonce)
                    } catch (unavailable: AcpClientUnavailableException) {
                        failOutcome(unavailable)
                        return@launch
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AcpRegistryLogger.warn(failure) {
                            "Ignoring transient catalog lookup failure while awaiting environment '$envId' for ACP client '${key.clientConfigId}'."
                        }
                    }
                }
            } catch (failure: Throwable) {
                failOutcome(failure)
                if (failure is CancellationException) throw failure
            }
        }

        val closeWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                closedSignal.await()
                outcome.completeExceptionally(IllegalStateException("The ACP bridge registry is closed."))
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
        }

        try {
            // Subscribe-then-snapshot re-check closes any edge between the fast path and collectors.
            if (!outcome.isCompleted) {
                host.requireActiveTurn()
                resolveClient(key)
                if (isEnvironmentReady(envId)) {
                    outcome.complete(AcpEnvironmentWaitResult.EnvironmentOnline)
                } else if (host.currentControlsVersion() > baselineVersion) {
                    outcome.complete(AcpEnvironmentWaitResult.ControlsChanged)
                }
            }
            outcome.await()
        } finally {
            deletionHook.close()
            catalogCheckSignals.close()
            envWatcher.cancel()
            controlsWatcher.cancel()
            catalogWatcher.cancel()
            clientVerifier.cancel()
            closeWatcher.cancel()
        }
    }

    internal fun isEnvironmentOnline(clientConfig: AcpClientConfig): Boolean =
        envProvider.resolveEnvironmentById(clientConfig.environmentId)?.online == true

    override suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean {
        if (envProvider is AcpBridgeDirectory) {
            if (synchronized(lock) { closed || !scope.isActive || isDisconnected(envId, generation) }) return false
            return envProvider.hasLiveBridge(agentId, invocationId, envId, generation)
        }
        val env = envProvider.resolveEnvironmentById(envId)
        if (env?.online != true || (env.generation != null && env.generation != generation)) return false
        return synchronized(lock) {
            !closed && scope.isActive && !isDisconnected(envId, generation) && entries.value.any { (key, entry) ->
                key.agentId == agentId && key.cwd.environmentId == envId &&
                    entry.handle.hasLiveProcess(invocationId, envId, generation)
            }
        }
    }

    override suspend fun currentLiveAttachment(
        agentId: AgentId, invocationId: String, envId: String, generation: Long,
    ): LiveAcpAttachment? {
        val directory = envProvider as? AcpBridgeDirectory
        if (directory != null) {
            if (synchronized(lock) { closed || !scope.isActive || isDisconnected(envId, generation) }) return null
            return directory.currentLiveAttachment(agentId, invocationId, envId, generation)
        }
        return synchronized(lock) {
            if (closed || !scope.isActive || isDisconnected(envId, generation)) return@synchronized null
            entries.value.firstNotNullOfOrNull { (key, entry) ->
                if (key.agentId == agentId && key.cwd.environmentId == envId) {
                    entry.handle.currentLiveAttachment(invocationId, envId, generation)
                } else null
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeConfigOptions(key: AcpBridgeKey): Flow<List<AcpConfigOption>> = flow {
        val storage = storageForAgent(key.agentId)
        // The first frame is also the unary snapshot: resolve the live attachment before falling back to history.
        val entryUpdates = entries.map { it[key] }.distinctUntilChanged().flatMapLatest { entry ->
            if (entry == null) flowOf(null)
            else combine(entry.handle.sessionConfig, entry.settledOperations) { _, _ -> entry }
        }
        val launchKeys = flow {
            var hasInitial = false
            var lastKnown: AcpLaunchKey? = null
            configService.streamCatalogNonce().collect { nonce ->
                val resolved = try {
                    loadClientConfigForNonce(nonce, key.clientConfigId)
                        ?.takeIf { it.environmentId == key.cwd.environmentId }
                        ?.launchKey()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!hasInitial) throw failure
                    AcpRegistryLogger.warn(failure) {
                        "Retaining last known ACP launch key for client '${key.clientConfigId}' after transient catalog lookup failure."
                    }
                    return@collect
                }
                if (!hasInitial || resolved != lastKnown) {
                    hasInitial = true
                    lastKnown = resolved
                    emit(resolved)
                }
            }
        }
        combine(entryUpdates, launchKeys) { entry, launchKey -> entry to launchKey }.collect { (entry, launchKey) ->
            val binding = storage.readBindingForObservation(key)
            val snapshot = launchKey?.let { entry?.handle?.currentSessionConfig(key.clientConfigId, key.cwd, it) }
            val options = snapshot?.takeIf { entries.value[key] === entry && it.matchesContinuation(binding?.cursor) }?.options
                ?: binding?.runner?.lastKnownConfigOptions.orEmpty()
            emit(filterObservedOptions(options, launchKey))
        }
    }.distinctUntilChanged()

    private fun filterObservedOptions(
        options: List<AcpConfigOption>,
        launchKey: AcpLaunchKey?,
    ): List<AcpConfigOption> =
        if (launchKey != null && isAgyCommand(launchKey.command)) filterVisibleAcpConfigOptions(options, isAgy = true)
        else options

    /**
     * Reconciles desired overrides on a reusable live session at a Turn safe point.
     * Returns null if that session is not attached; never opens a bridge or writes Agent history.
     */
    public suspend fun reconcileLiveConfigOptions(
        key: AcpBridgeKey,
        externalSessionId: String,
        overrides: Map<String, String>,
        frozenDefaultModel: String? = null,
    ): List<AcpConfigOption>? {
        val entry = synchronized(lock) {
            entries.value[key]?.also { pin(it) }
        } ?: return null
        try {
            return entry.promptMutex.withLock {
                requireCurrent(key, entry)
                val client = resolveClient(key)
                requireCurrent(key, entry)
                val handle = entry.handle
                if (!handle.isAttachedTo(client, key.cwd, externalSessionId)) {
                    handle.closeIfLaunchKeyMismatched(client)
                    return@withLock null
                }
                handle.reconcileConfigOverrides(client, key.cwd, externalSessionId, overrides, frozenDefaultModel) {
                    requireCurrent(key, entry)
                }
            }
        } finally {
            release(key, entry)
        }
    }

    /**
     * Retires only the exact matching live attachment when a pre-commit option reconciliation
     * cannot be safely restored after a failed or unknown-outcome storage commit. Never closes a
     * replacement attachment or a different external session.
     */
    public suspend fun retireLiveAttachmentIfMatches(
        key: AcpBridgeKey,
        externalSessionId: String,
    ): Boolean {
        val entry = synchronized(lock) {
            entries.value[key]?.also { pin(it) }
        } ?: return false
        try {
            return entry.promptMutex.withLock {
                if (entries.value[key] !== entry) return@withLock false
                entry.handle.closeAttachmentIfSessionMatches(key.clientConfigId, key.cwd, externalSessionId)
            }
        } finally {
            release(key, entry)
        }
    }

    private suspend fun KodexAgentStorage.readBindingForObservation(key: AcpBridgeKey): ObservedBinding? =
        try {
            readBinding(key)
        } catch (_: RevertClockMismatchException) {
            readBinding(key)
        }

    private suspend fun KodexAgentStorage.readBinding(key: AcpBridgeKey): ObservedBinding? {
        val frontier = currentMainTrackFrontier()
        if (frontier.mainTrackIndex == 0L) return null
        val settings = getLastCommitsIn(
            1L..frontier.mainTrackIndex, setOf(CommitType.SnapshotLlmSettings), limit = 1, expectedRevertClock = frontier.revertClock,
        ).lastOrNull()?.commit as? KodexAgentSettings ?: return null
        val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
        if (settings.cwd != key.cwd || runner.providerConfig.clientConfigId != key.clientConfigId) return null
        return ObservedBinding(runner, activeAcpContinuation(settings, frontier))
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
        try {
            (envProvider as? AcpBridgeDirectory)?.closeAgent(agentId)
        } finally {
            removeEntries { key, _ -> key.agentId == agentId }.forEach { it.handle.close() }
        }
    }

    override suspend fun close() {
        shutdown()
        ownerCompletion?.dispose()
    }

    private fun shutdown() {
        deletionSubscription.close()
        catalogReconcileJob.cancel()
        val (removed, lookups) = synchronized(lock) {
            closed = true
            disconnectedThrough.clear()
            val pending = inFlightCatalogLookups.values.toList()
            inFlightCatalogLookups.clear()
            detachEntries { _, _ -> true } to pending
        }
        lookups.forEach { it.cancel() }
        closedSignal.complete(Unit)
        removed.forEach { it.handle.close() }
    }

    private fun retireClient(clientId: String) {
        // An in-flight prompt owns its launch snapshot. Queued operations resolve again under promptMutex.
        removeEntries { key, entry ->
            if (key.clientConfigId != clientId) return@removeEntries false
            entry.retireOnRelease = true
            entry.pins == 0
        }.forEach { it.handle.close() }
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
        val entry = try {
            acquire(key)
        } catch (offline: AcpEnvironmentOfflineException) {
            // A missing registration cannot be fixed by reconnecting the environment.
            resolveClient(key)
            throw offline
        }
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
                        loadAgentPath = { loadAgentPath(key.agentId) }, expectedGeneration = generation,
                        timeSource = timeSource,
                        nextAttachmentGeneration = nextAttachmentGeneration,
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
        entry.acquireCount++
        entry.idleLease?.cancel()
        entry.idleLease = null
    }

    private fun release(key: AcpBridgeKey, entry: Entry) {
        val lease = synchronized(lock) {
            entry.pins--
            entry.settledOperations.value++
            if (entries.value[key] !== entry || entry.pins != 0) return
            if (entry.retireOnRelease) {
                entries.value = entries.value - key
                return@synchronized null
            }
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
        if (lease == null) entry.handle.close() else lease.start()
    }
}
