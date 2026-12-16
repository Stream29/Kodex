@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Clock
import kotlin.time.Instant

private val hubLogger = KotlinLogging.logger {}

internal const val DbHeartbeatPersistMinIntervalMillis: Long = 30_000L
internal val DefaultEnvironmentCapabilities: EnvironmentCapabilities = EnvironmentCapabilities(mcpStdio = true)

/** Durable environment inventory and credential checks used by the live connection hub. */
internal interface EnvironmentConnectionStore {
    val ioDispatcher: CoroutineDispatcher
    fun getBackendInstanceId(): BackendInstanceId
    fun listEnvironments(): List<PersistedEnvironmentRecord>
    fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean
    fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
    ): PersistedEnvironmentRecord
    fun nextConnectionGeneration(environmentId: EnvironmentId): ConnectionGeneration?
    fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean
    fun updateEnvironmentHeartbeat(environmentId: EnvironmentId, heartbeatAt: Instant, generation: ConnectionGeneration): Boolean
    fun revokeEnvironmentAndCollectTokenIds(environmentId: EnvironmentId): Pair<Boolean, List<String>>
    fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord?
    fun isTokenActive(tokenId: String): Boolean
    fun syncAutoDetectedShells(
        environmentId: EnvironmentId,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
    ) {}
    fun resolveShell(
        environmentId: EnvironmentId,
        requestedShell: String? = null,
    ): ResolvedShellSpec = rejectBusiness(
        BusinessErrorCode.SHELL_NOT_REGISTERED,
        "Shell catalog is unavailable for environment '${environmentId.value}'.",
    )
}

private class PostgresEnvironmentConnectionStore(private val store: PostgresDeviceTokenStore) : EnvironmentConnectionStore {
    override val ioDispatcher get() = store.ioDispatcher
    override fun getBackendInstanceId() = store.getBackendInstanceId()
    override fun listEnvironments() = store.listEnvironments()
    override fun isEnvironmentRevoked(environmentId: EnvironmentId) = store.isEnvironmentRevoked(environmentId)
    override fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
    ) = store.upsertEnvironment(environmentId, displayName, osPlatform, hostname)
    override fun nextConnectionGeneration(environmentId: EnvironmentId) =
        store.environments.nextConnectionGeneration(environmentId)
    override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration) =
        store.environments.isCurrentGeneration(environmentId, generation)
    override fun updateEnvironmentHeartbeat(environmentId: EnvironmentId, heartbeatAt: Instant, generation: ConnectionGeneration) =
        store.environments.updateEnvironmentHeartbeat(environmentId, heartbeatAt, generation)
    override fun revokeEnvironmentAndCollectTokenIds(environmentId: EnvironmentId) =
        store.revokeEnvironmentAndCollectTokenIds(environmentId)
    override fun renameEnvironment(environmentId: EnvironmentId, displayName: String) =
        store.renameEnvironment(environmentId, displayName)
    override fun isTokenActive(tokenId: String) = store.isTokenActive(tokenId)
    override fun syncAutoDetectedShells(
        environmentId: EnvironmentId,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
    ) {
        store.syncAutoDetectedShells(environmentId, discoveredShells, hostDefaultShell)
    }
    override fun resolveShell(
        environmentId: EnvironmentId,
        requestedShell: String?,
    ): ResolvedShellSpec = store.resolveShell(environmentId, requestedShell)
}

/**
 * Central Cloud Backend hub managing outbound Environment Agent WebSocket connections
 * (`/agent/v1/connect`), socket-owned [LiveAgentSession] call handles and concurrency slots,
 * heartbeat liveness, environment inventory, and remote execution dispatch.
 */
public class EnvironmentConnectionHub internal constructor(
    internal val tokenStore: EnvironmentConnectionStore,
    internal val config: EnvironmentHubConfig = EnvironmentHubConfig(),
    internal val backendUrlProvider: () -> String = { "" },
    internal val clock: Clock = Clock.System,
    public val agentCliRegistry: AgentCliCredentialRegistry,
    internal val redis: SharedRedisClient,
    internal val bus: RedisPubSubBus,
    internal val namespace: String,
    internal val replicaId: String,
) {
    public constructor(
        tokenStore: PostgresDeviceTokenStore,
        config: EnvironmentHubConfig = EnvironmentHubConfig(),
        backendUrlProvider: () -> String = { "" },
        clock: Clock = Clock.System,
        agentCliRegistry: AgentCliCredentialRegistry,
        redis: SharedRedisClient,
        bus: RedisPubSubBus,
        namespace: String,
        replicaId: String,
    ) : this(PostgresEnvironmentConnectionStore(tokenStore), config, backendUrlProvider, clock, agentCliRegistry,
        redis, bus, namespace, replicaId)

    internal val stateLock: Any = Any()
    private val admissionLocks: ConcurrentHashMap<EnvironmentId, Mutex> = ConcurrentHashMap()
    internal val owners = EnvironmentOwnerDirectory(redis, namespace, config.deadTimeoutMillis)
    internal val liveSessions: MutableMap<EnvironmentId, LiveAgentSession> = mutableMapOf()
    private val hubJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Default + hubJob)
    internal val acp = RedisAcpBridges(this, scope, redis, bus, namespace, replicaId)
    internal val fileTransfers = FileTransferHub(RedisBoundedByteStream(redis, bus, namespace, replicaId), owners)
    internal val stdioMcp = EnvironmentStdioMcpControl(stateLock, liveSessions)
    private val environmentTokenRevocationListeners = CopyOnWriteArrayList<(List<String>) -> Unit>()

    @Volatile
    internal var terminalStore: EnvironmentTerminalStore? = null

    @Volatile
    internal var onAcpEnvironmentDisconnected: (suspend (environmentId: String, generation: Long) -> Unit)? = null

    private fun currentAcpBridge(live: LiveAgentSession, generation: ConnectionGeneration, bridgeId: String) =
        synchronized(stateLock) {
            if (live.closed || liveSessions[live.environmentId] !== live || live.generation != generation) {
                null
            } else live.acpBridges[bridgeId]
        }

    internal fun findLiveAcpBridge(
        live: LiveAgentSession,
        generation: ConnectionGeneration,
        bridgeId: String,
    ): EnvironmentAcpTransport? = currentAcpBridge(live, generation, bridgeId)

    internal fun acceptAcpChunk(
        live: LiveAgentSession,
        generation: ConnectionGeneration,
        bridgeId: String,
        chunk: ByteArray,
    ) {
        val bridge = currentAcpBridge(live, generation, bridgeId) ?: return
        val cause = bridge.acceptChunk(chunk) ?: return
        bridge.end(cause)
    }

    internal fun acceptAcpState(live: LiveAgentSession, frame: EnvironmentControlFrame.AcpBridgeStatePush) {
        val bridge = currentAcpBridge(live, frame.generation, frame.bridgeId) ?: return
        when (val state = frame.state) {
            AcpBridgeState.Ready -> bridge.markReady()
            // Closing this transport notifies its provider through the incoming stream. A
            // generation-wide broadcast here can close a different or newly recovered bridge.
            // The arbitrary process-exit message is not transport metadata and may be raw stderr.
            is AcpBridgeState.Exited -> bridge.end(AcpBridgeCloseCause.RemoteExit(state.exitCode))
        }
    }

    private suspend fun notifyAcpDisconnected(live: LiveAgentSession) {
        try {
            onAcpEnvironmentDisconnected?.invoke(live.environmentId.value, live.generation.value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            hubLogger.warn(failure.forDiagnosticLog()) {
                "ACP disconnect cleanup failed for ${live.environmentId}/${live.generation}."
            }
        }
    }

    internal fun attachTerminalStore(store: EnvironmentTerminalStore?) {
        terminalStore = store
        store?.onTerminalTerminated = { ref -> agentCliRegistry.revokeByTerminal(ref) }
    }

    internal suspend fun resolveShell(
        environmentId: EnvironmentId,
        requestedShell: String? = null,
    ): ResolvedShellSpec = withContext(tokenStore.ioDispatcher) {
        tokenStore.resolveShell(environmentId, requestedShell)
    }

    internal fun resolveEnvironmentName(environmentId: EnvironmentId): String {
        val desc = _environments.value.firstOrNull { it.environmentId == environmentId }
        return normalizeOptionalEnvironmentDisplayName(desc?.displayName)
            ?: normalizeOptionalEnvironmentDisplayName(desc?.hostname)
            ?: environmentId.value
    }

    public fun addEnvironmentTokenRevocationListener(listener: (List<String>) -> Unit): () -> Unit {
        environmentTokenRevocationListeners += listener
        return { environmentTokenRevocationListeners -= listener }
    }

    public val backendInstanceId: BackendInstanceId = tokenStore.getBackendInstanceId()

    private val inventoryLock = Mutex()
    private val _environments = MutableStateFlow(tokenStore.listEnvironments().map { it.descriptor() })
    public val environments: StateFlow<List<EnvironmentDescriptor>> = _environments.asStateFlow()

    internal fun admissionLockFor(environmentId: EnvironmentId): Mutex =
        admissionLocks.computeIfAbsent(environmentId) { Mutex() }

    private fun PersistedEnvironmentRecord.descriptor() = EnvironmentDescriptor(
        environmentId = environmentId,
        displayName = displayName,
        osPlatform = osPlatform,
        hostname = hostname,
        capabilities = DefaultEnvironmentCapabilities,
        status = if (revokedAt == null) EnvironmentStatus.Offline else EnvironmentStatus.Revoked,
        connectionGeneration = null,
        lastHeartbeatEpochMillis = lastHeartbeatAt?.toEpochMilliseconds(),
    )

    /** Hot path: inventory changes are observed separately. Only leases are volatile per read. */
    public suspend fun listEnvironments(): List<EnvironmentDescriptor> = projectOwners(_environments.value)

    private suspend fun projectOwners(inventory: List<EnvironmentDescriptor>): List<EnvironmentDescriptor> {
        val online = owners.snapshot(inventory.map { it.environmentId })
        return inventory.map { descriptor ->
            if (descriptor.status == EnvironmentStatus.Revoked) return@map descriptor
            val generation = online[descriptor.environmentId]?.generation
            descriptor.copy(
                status = if (generation == null) EnvironmentStatus.Offline else EnvironmentStatus.Online,
                connectionGeneration = generation,
            )
        }
    }

    public suspend fun refreshEnvironments(): List<EnvironmentDescriptor> = inventoryLock.withLock {
        val inventory = withContext(tokenStore.ioDispatcher) { tokenStore.listEnvironments() }.map { it.descriptor() }
        val projected = projectOwners(inventory)
        _environments.update { previous ->
            val remembered = previous.associateBy { it.environmentId }
            projected.map { descriptor ->
                val prior = remembered[descriptor.environmentId]?.lastHeartbeatEpochMillis
                if (prior != null && prior > (descriptor.lastHeartbeatEpochMillis ?: Long.MIN_VALUE)) {
                    descriptor.copy(lastHeartbeatEpochMillis = prior)
                } else descriptor
            }
        }
        _environments.value
    }

    internal suspend fun observeEnvironmentDirectory() {
        while (true) {
            try {
                bus.withSubscription(owners.changes, capacity = 1) { signals ->
                    while (true) {
                        refreshEnvironments()
                        // Lease expiry after a crash publishes nothing.
                        if (withTimeoutOrNull(config.deadTimeoutMillis) { signals.receiveCatching().isClosed } == true) {
                            break
                        }
                    }
                }
                return
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                hubLogger.warn(failure.forDiagnosticLog()) { "Environment inventory refresh failed; resubscribing." }
                delay(1_000L)
            }
        }
    }

    public suspend fun activeGeneration(environmentId: EnvironmentId): ConnectionGeneration? =
        owners.current(environmentId)?.generation

    internal suspend fun kodexHome(environmentId: EnvironmentId): String? = owners.current(environmentId)?.kodexHome

    public suspend fun dispatchCall(
        environmentId: EnvironmentId,
        operation: EnvironmentOperation,
        agentId: AgentId? = null,
        callId: ExecutionCallId? = null,
        invocationId: String? = null,
    ): RemoteCallState = executeDispatchCall(
        environmentId = environmentId,
        operation = operation,
        agentId = agentId,
        callId = callId,
        invocationId = invocationId,
        exactSession = null,
    ).state

    internal suspend fun dispatchCallWithSession(
        environmentId: EnvironmentId,
        operation: EnvironmentOperation,
        agentId: AgentId? = null,
        callId: ExecutionCallId? = null,
        invocationId: String? = null,
        exactSession: LiveAgentSession? = null,
    ): DispatchedCallOutcome = executeDispatchCall(
        environmentId = environmentId,
        operation = operation,
        agentId = agentId,
        callId = callId,
        invocationId = invocationId,
        exactSession = exactSession,
    )

    public suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        val (revokedInDb, revokedIds) = admissionLockFor(environmentId).withLock {
            withContext(tokenStore.ioDispatcher) {
                tokenStore.revokeEnvironmentAndCollectTokenIds(environmentId)
            }
        }
        val active = synchronized(stateLock) { liveSessions[environmentId] }
        if (active != null) detachSession(active, DisconnectReason.EnvironmentRevoked)
        if (revokedIds.isNotEmpty()) {
            for (listener in environmentTokenRevocationListeners) {
                listener(revokedIds)
            }
        }
        agentCliRegistry.revokeByEnvironment(environmentId)
        owners.signal(owners.takeover(environmentId))
        owners.signal(owners.changes)
        refreshEnvironments()
        return revokedInDb || active != null
    }

    public suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor? {
        val trimmed = displayName.trim()
        require(trimmed.isNotEmpty()) { "Environment displayName must not be blank." }
        require(trimmed.length <= 128) { "Environment displayName exceeds maximum length of 128: ${trimmed.length}" }
        return admissionLockFor(environmentId).withLock {
            val updated = withContext(tokenStore.ioDispatcher) {
                tokenStore.renameEnvironment(environmentId, trimmed)
            } ?: return@withLock null
            owners.signal(owners.changes)
            refreshEnvironments()
                .firstOrNull { it.environmentId == updated.environmentId }
        }
    }

    /**
     * Bounded periodic PG re-verification for active daemon connections: detaches any live socket
     * whose environment or daemon token was revoked out-of-band (e.g. via admin CLI `env revoke`
     * or `token revoke`) and refreshes the published environment snapshot.
     */
    public suspend fun reverifyActiveConnections() {
        val snapshot = synchronized(stateLock) { liveSessions.values.filter { !it.closed }.toList() }
        if (snapshot.isEmpty()) return
        val persisted = withContext(tokenStore.ioDispatcher) { tokenStore.listEnvironments() }
        val revokedEnvIds = persisted.filter { it.revokedAt != null }.map { it.environmentId }.toSet()
        for (live in snapshot) {
            val envRevoked = live.environmentId in revokedEnvIds
            val tokenActive = if (envRevoked) {
                false
            } else {
                withContext(tokenStore.ioDispatcher) { tokenStore.isTokenActive(live.tokenId) }
            }
            if (envRevoked || !tokenActive) {
                detachSession(live, DisconnectReason.EnvironmentRevoked)
                agentCliRegistry.revokeByEnvironment(live.environmentId)
            }
        }
    }

    internal suspend fun disconnectRevokedToken(tokenId: String) {
        val snapshot = synchronized(stateLock) { liveSessions.values.filter { !it.closed && it.tokenId == tokenId } }
        for (live in snapshot) {
            detachSession(live, DisconnectReason.EnvironmentRevoked)
            agentCliRegistry.revokeByEnvironment(live.environmentId)
        }
        if (snapshot.isNotEmpty()) refreshEnvironments()
    }

    public suspend fun closeAll() {
        withContext(NonCancellable) {
            try {
                val snapshot = synchronized(stateLock) { liveSessions.values.toList() }
                for (live in snapshot) detachSession(live, DisconnectReason.SocketClosed)
            } finally {
                hubJob.cancelAndJoin()
            }
        }
    }

    internal suspend fun handleAgentWebSocket(
        session: DefaultWebSocketServerSession,
        tokenContext: AuthenticatedTokenContext,
    ) {
        runAgentWebSocketSession(session, tokenContext)
    }

    internal fun updateLiveHeartbeatInMemory(
        environmentId: EnvironmentId,
        generation: ConnectionGeneration,
        heartbeatEpochMillis: Long,
    ) {
        _environments.update { current ->
            current.map { descriptor ->
                if (descriptor.environmentId == environmentId && descriptor.connectionGeneration == generation &&
                    heartbeatEpochMillis > (descriptor.lastHeartbeatEpochMillis ?: Long.MIN_VALUE)
                ) descriptor.copy(lastHeartbeatEpochMillis = heartbeatEpochMillis) else descriptor
            }
        }
    }

    internal suspend fun detachSession(
        live: LiveAgentSession,
        reason: DisconnectReason,
        details: String? = null,
    ) {
        val disconnect = EnvironmentDisconnect(reason, details)
        val diagnostic = disconnect.describe(live.environmentId, live.generation)
        val failedHandles = mutableListOf<Pair<PendingCallHandle, RemoteCallState>>()
        val acpBridges: List<EnvironmentAcpTransport>
        synchronized(stateLock) {
            if (live.closed) return
            live.disconnect = disconnect
            live.closed = true
            val unsentCallIds = live.outgoing.closeAndCollectUnsentCallIds()
            if (liveSessions[live.environmentId] === live) {
                liveSessions.remove(live.environmentId)
                stdioMcp.disconnectedLocked()
            }
            acpBridges = live.acpBridges.values.toList()
            live.acpBridges.clear()
            for ((callId, handle) in live.pendingCalls) {
                val failedState = if (callId in unsentCallIds) {
                    RemoteCallState.FailedNotDispatched(
                        reason = NotDispatchedReason.EnvironmentOffline,
                        message = diagnostic,
                    )
                } else {
                    RemoteCallState.FailedDisconnectedUnknownOutcome(
                        generation = live.generation,
                        reason = reason,
                        message = diagnostic,
                    )
                }
                failedHandles.add(handle to failedState)
            }
            live.pendingCalls.clear()
        }
        // End each transport before the first suspendable cleanup so its streams close even if
        // the disconnect handler is cancelled.
        for (bridge in acpBridges) bridge.end(AcpBridgeCloseCause.EnvironmentDisconnect(diagnostic))
        // Revoke only generation-bound AgentCli credentials (e.g. ACP bridges). Remote terminal
        // credentials (connectionGeneration == null) survive short WS disconnects until exit/kill/TTL.
        withContext(NonCancellable) {
            for ((handle, failedState) in failedHandles) {
                handle.deferred.complete(failedState)
            }
            live.sessionJob?.cancel()
            try {
                cleanup(live, "release owner") {
                    owners.release(live.environmentId, live.owner(replicaId))
                }
                cleanup(live, "revoke credentials") {
                    agentCliRegistry.revokeByEnvironment(live.environmentId, live.generation)
                }
                cleanup(live, "notify ACP disconnect") { notifyAcpDisconnected(live) }
            } finally {
                closeLiveSession(
                    live = live,
                    closeReason = CloseReason(CloseReason.Codes.GOING_AWAY, reason.name),
                )
            }
        }
    }

    private suspend fun cleanup(live: LiveAgentSession, operation: String, block: suspend () -> Unit) {
        try {
            if (withTimeoutOrNull(2_000L) { block() } == null) {
                hubLogger.warn { "Timed out trying to $operation for ${live.environmentId}/${live.generation}." }
            }
        } catch (failure: Exception) {
            hubLogger.warn(failure.forDiagnosticLog()) { "Failed to $operation for ${live.environmentId}/${live.generation}." }
        }
    }
}
