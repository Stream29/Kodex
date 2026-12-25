package io.github.stream29.kodex.provider.llm.acp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpBridgeDirectory
import io.github.stream29.kodex.acp.backend.AcpBridgeQueries
import io.github.stream29.kodex.acp.backend.readBindingForObservation
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.AcpEnvironmentOfflineException
import io.github.stream29.kodex.acp.backend.AcpLaunchKey
import io.github.stream29.kodex.acp.backend.launchKey
import io.github.stream29.kodex.acp.backend.requireOnlineEnvironment
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AcpRetirement
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.userContextElement
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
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
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val AcpRegistryLogger = KotlinLogging.logger {}

internal enum class AcpConfigCommit { Committed, NotCommitted, Unknown }

/** Outcome of [DefaultAcpBridgeRegistry.awaitEnvironmentAvailable]. */
internal enum class AcpEnvironmentWaitResult {
    AlreadyOnline,
    EnvironmentOnline,
    ControlsChanged,
}

/** Owns the process for each active ACP binding, independently of Agent/Turn residency. */
internal class DefaultAcpBridgeRegistry(
    private val scope: CoroutineScope,
    private val configService: AcpClientConfigService,
    private val envProvider: AcpEnvironmentBridgeProvider,
    private val storageForAgent: suspend (AgentId) -> KodexAgentStorage,
    private val activeOwner: suspend (AgentId) -> UserContext?,
    private val injectKodexSystemPrompt: Boolean = true,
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
        val owner: UserContext,
        val clientConfigId: String,
    )

    private data class EntrySnapshot(
        val key: AcpBridgeKey,
        val entry: Entry,
        val acquireCount: Long,
        val attachmentIdentity: Any?,
    )

    private val queries = (envProvider as? AcpBridgeDirectory)?.let {
        AcpBridgeQueries(it, configService, activeOwner, storageForAgent)
    }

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
        // A missing binding for one agent must not retire another owner's live bridge.
        val snapshots = snapshotActiveEntries(key.agentId, id)
        val client = bindClient(key.agentId, id, lookupNonce)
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

    private suspend fun bindClient(agentId: AgentId, clientConfigId: String, nonce: Long? = null): AcpClientConfig? {
        val owner = activeOwner(agentId) ?: return null
        if (nonce == null) return configService.bindClientConfig(owner, clientConfigId)
        val lookupKey = CatalogLookupKey(nonce, owner, clientConfigId)
        val pending = synchronized(lock) {
            if (closed || !scope.isActive) return@synchronized null
            inFlightCatalogLookups[lookupKey]?.let { it to false }
                ?: scope.async(userContextElement(owner), start = CoroutineStart.LAZY) {
                    try {
                        Result.success(configService.bindClientConfig(owner, clientConfigId))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                }.also { inFlightCatalogLookups[lookupKey] = it } to true
        } ?: return configService.bindClientConfig(owner, clientConfigId)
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

    private fun snapshotActiveEntries(agentId: AgentId? = null, clientConfigId: String? = null): List<EntrySnapshot> = synchronized(lock) {
        entries.value.mapNotNull { (key, entry) ->
            if (entry.retireOnRelease) return@mapNotNull null
            if (agentId != null && key.agentId != agentId) return@mapNotNull null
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
        for ((binding, group) in snapshots.groupBy { it.key.agentId to it.key.clientConfigId }) {
            val (agentId, clientId) = binding
            val client = try {
                bindClient(agentId, clientId, nonce)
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
                val recheckSnapshots = snapshotActiveEntries(agentId, clientId)
                if (recheckSnapshots.isEmpty()) continue
                val refreshed = try {
                    bindClient(agentId, clientId)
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
        requireActiveTurn: suspend () -> Unit,
        currentControlsVersion: suspend () -> Long,
        observeControlsVersion: () -> Flow<Long>,
        baselineControlsVersion: Long? = null,
    ): AcpEnvironmentWaitResult {
        currentCoroutineContext().ensureActive()
        requireActiveTurn()
        val client = resolveClient(key)
        val envId = client.environmentId
        if (isEnvironmentReady(envId)) {
            return AcpEnvironmentWaitResult.AlreadyOnline
        }
        val baselineVersion = baselineControlsVersion ?: currentControlsVersion()
        return awaitEnvironmentOffline(key, requireActiveTurn, currentControlsVersion, observeControlsVersion, envId, baselineVersion)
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
        requireActiveTurn: suspend () -> Unit,
        currentControlsVersion: suspend () -> Long,
        observeControlsVersion: () -> Flow<Long>,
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
                            requireActiveTurn()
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
                observeControlsVersion().collect { version ->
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
                requireActiveTurn()
                resolveClient(key)
                if (isEnvironmentReady(envId)) {
                    outcome.complete(AcpEnvironmentWaitResult.EnvironmentOnline)
                } else if (currentControlsVersion() > baselineVersion) {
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
        queries?.let { return@flow emitAll(it.observeConfigOptions(key)) }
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
                    bindClient(key.agentId, key.clientConfigId, nonce)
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
            if (launchKey == null) {
                emit(emptyList())
                return@collect
            }
            val binding = storage.readBindingForObservation(key)
            val snapshot = entry?.handle?.currentSessionConfig(key.clientConfigId, key.cwd, launchKey)
            val live = snapshot?.takeIf { entries.value[key] === entry && it.matchesContinuation(binding?.cursor) }
            emit(listModels(launchKey, live?.options, binding?.runner?.lastKnownConfigOptions).orEmpty())
        }
    }.distinctUntilChanged()

    /** Keep the original entry pinned through the owner's decision. Missing bridges stay cold. */
    internal suspend fun <T> withLiveConfigOptions(
        key: AcpBridgeKey,
        externalSessionId: String,
        previous: AgentRunnerSettings.Acp,
        target: AgentRunnerSettings.Acp,
        beforeWrite: suspend () -> Unit,
        commit: suspend (report: (AcpConfigCommit) -> Unit) -> T,
    ): T {
        val process = (envProvider as? AcpBridgeDirectory)?.captureProcess(key.agentId)
        val entry = synchronized(lock) {
            entries.value[key]?.takeIf { envProvider !is AcpBridgeDirectory ||
                (process != null && process.bridgeId == it.handle.processId()) }?.also { pin(it) }
        }
        if (entry == null) {
            if (process != null) {
                beforeWrite()
                process.action.retire()
            }
            return commit {}
        }
        try {
            return entry.promptMutex.withLock {
                requireCurrent(key, entry)
                val client = resolveClient(key)
                requireCurrent(key, entry)
                entry.handle.withLiveConfigOptions(client, key.cwd, externalSessionId, previous, target, {
                    beforeWrite()
                    requireCurrent(key, entry)
                }, commit)
            }
        } finally {
            release(key, entry)
        }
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

    override suspend fun captureRetirement(agentId: AgentId): AcpRetirement {
        val local = snapshotActiveEntries(agentId)
        val process = (envProvider as? AcpBridgeDirectory)?.captureProcess(agentId)
        return AcpRetirement {
            try {
                process?.action?.retire()
            } finally {
                removeEntries { key, entry ->
                    local.any { it.key == key && it.entry === entry && it.acquireCount == entry.acquireCount &&
                        it.attachmentIdentity === entry.handle.currentAttachmentIdentity() } &&
                        (envProvider !is AcpBridgeDirectory || entry.handle.processId() == process?.bridgeId)
                }.forEach { it.handle.close() }
            }
        }
    }

    override suspend fun closeAgent(agentId: AgentId) = captureRetirement(agentId).retire()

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

    private suspend fun acquire(key: AcpBridgeKey): Entry {
        val owner = activeOwner(key.agentId) ?: throw AcpClientUnavailableException(key.clientConfigId)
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
                        CoroutineScope(scope.coroutineContext + userContextElement(owner)),
                        key.agentId, configService, envProvider, activeOwner, injectKodexSystemPrompt,
                        expectedGeneration = generation,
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
