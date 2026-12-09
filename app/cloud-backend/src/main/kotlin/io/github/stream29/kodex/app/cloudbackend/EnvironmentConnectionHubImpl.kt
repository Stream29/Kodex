@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Clock

private val hubLogger = KotlinLogging.logger {}

internal const val DbHeartbeatPersistMinIntervalMillis: Long = 30_000L

/**
 * Central Cloud Backend hub managing outbound Environment Agent WebSocket connections
 * (`/agent/v1/connect`), socket-owned [LiveAgentSession] call handles and concurrency slots,
 * heartbeat liveness, environment inventory, and remote execution dispatch.
 */
public class EnvironmentConnectionHub(
    internal val tokenStore: PostgresDeviceTokenStore,
    internal val config: EnvironmentHubConfig = EnvironmentHubConfig(),
    internal val backendUrlProvider: () -> String = { "" },
    internal val clock: Clock = Clock.System,
    private val onTerminalExited: (suspend (EnvironmentTerminalExitedEvent) -> Unit)? = null,
    public val agentCliRegistry: AgentCliCredentialRegistry = AgentCliCredentialRegistry(clock),
) {
    internal val stateLock: Any = Any()
    private val admissionLocks: ConcurrentHashMap<EnvironmentId, Mutex> = ConcurrentHashMap()
    private val lastAssignedGenerations: MutableMap<EnvironmentId, ConnectionGeneration> = mutableMapOf()
    internal val liveSessions: MutableMap<EnvironmentId, LiveAgentSession> = mutableMapOf()
    internal val stdioMcp = EnvironmentStdioMcpControl(stateLock, liveSessions)
    internal val terminalCallStates: LinkedHashMap<ExecutionCallId, RemoteCallState> = LinkedHashMap()
    private val lastHeartbeatPersistMs: ConcurrentHashMap<EnvironmentId, Long> = ConcurrentHashMap()
    internal val backgroundShellCliTokens: ConcurrentHashMap<BackgroundShellKey, String> = ConcurrentHashMap()
    private val environmentTokenRevocationListeners = CopyOnWriteArrayList<(List<String>) -> Unit>()

    @Volatile
    internal var terminalStore: EnvironmentTerminalStore? = null

    private val acpConfigServiceState = MutableStateFlow<AcpClientConfigService?>(null)
    internal val acpClientConfigServices = acpConfigServiceState.asStateFlow()
    internal var acpClientConfigService: AcpClientConfigService?
        get() = acpConfigServiceState.value
        set(value) { acpConfigServiceState.value = value }

    @Volatile
    internal var acpEnvironmentProvider: AcpEnvironmentBridgeProvider? = null

    @Volatile
    internal var onAcpEnvironmentDisconnected: (suspend (environmentId: String, generation: Long) -> Unit)? = null

    private fun currentAcpBridge(live: LiveAgentSession, generation: ConnectionGeneration, bridgeId: String) =
        synchronized(stateLock) {
            if (live.closed || liveSessions[live.environmentId] !== live || live.generation != generation) {
                null
            } else live.acpBridges[bridgeId]
        }

    internal fun acceptAcpChunk(live: LiveAgentSession, frame: EnvironmentControlFrame.AcpStreamChunk) {
        val bridge = currentAcpBridge(live, frame.generation, frame.bridgeId) ?: return
        val cause = bridge.acceptChunk(frame.dataBase64) ?: return
        endAcpBridge(live, bridge, cause)
    }

    internal fun acceptAcpState(live: LiveAgentSession, frame: EnvironmentControlFrame.AcpBridgeStatePush) {
        val bridge = currentAcpBridge(live, frame.generation, frame.bridgeId) ?: return
        when (val state = frame.state) {
            AcpBridgeState.Ready -> bridge.markReady()
            // A daemon's free-form message may contain stderr or other sensitive data.
            is AcpBridgeState.Exited -> endAcpBridge(live, bridge, AcpBridgeCloseCause.RemoteExit(state.exitCode))
        }
    }

    private fun endAcpBridge(
        live: LiveAgentSession,
        bridge: EnvironmentAcpTransport,
        cause: AcpBridgeCloseCause,
    ) {
        if (!bridge.end(cause)) return
        // Do not block the WebSocket reader while other bridges await replies on this connection.
        live.wsSession.launch {
            notifyAcpDisconnected(live, bridge.bridgeId)
        }
    }

    private suspend fun notifyAcpDisconnected(live: LiveAgentSession, bridgeId: String? = null) {
        try {
            onAcpEnvironmentDisconnected?.invoke(live.environmentId.value, live.generation.value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            hubLogger.warn {
                "ACP disconnect cleanup failed for ${live.environmentId}/${live.generation}" +
                    (bridgeId?.let { " bridgeId=$it" } ?: "") + " (${failure.javaClass.simpleName})."
            }
        }
    }

    internal fun attachTerminalStore(store: EnvironmentTerminalStore?) {
        terminalStore = store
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

    private val _environments: MutableStateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(emptyList())
    public val environments: StateFlow<List<EnvironmentDescriptor>> = _environments.asStateFlow()

    private val _terminalExitedEvents: MutableSharedFlow<EnvironmentTerminalExitedEvent> = MutableSharedFlow(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    public val terminalExitedEvents: SharedFlow<EnvironmentTerminalExitedEvent> =
        _terminalExitedEvents.asSharedFlow()

    init {
        refreshEnvironments()
    }

    internal fun admissionLockFor(environmentId: EnvironmentId): Mutex =
        admissionLocks.computeIfAbsent(environmentId) { Mutex() }

    internal fun allocateNextGenerationLocked(environmentId: EnvironmentId): ConnectionGeneration {
        val next = lastAssignedGenerations[environmentId]?.next() ?: ConnectionGeneration(1L)
        lastAssignedGenerations[environmentId] = next
        return next
    }

    internal fun recordTerminalCallStateLocked(callId: ExecutionCallId, state: RemoteCallState) {
        terminalCallStates.remove(callId)
        terminalCallStates[callId] = state
        while (terminalCallStates.size > MaxRetainedTerminalCallStates) {
            val eldest = terminalCallStates.keys.firstOrNull() ?: break
            terminalCallStates.remove(eldest)
        }
    }

    public fun listEnvironments(): List<EnvironmentDescriptor> = _environments.value

    public fun refreshEnvironments(): List<EnvironmentDescriptor> {
        val persisted = tokenStore.listEnvironments()
        val liveSnapshot: Map<EnvironmentId, Pair<ConnectionGeneration, Long>>
        val liveCapsSnapshot: Map<EnvironmentId, EnvironmentCapabilities>
        synchronized(stateLock) {
            liveSnapshot = liveSessions
                .filterValues { !it.closed }
                .mapValues { (_, live) -> live.generation to live.lastActivityEpochMillis }
            liveCapsSnapshot = liveSessions
                .filterValues { !it.closed }
                .mapValues { (_, live) -> live.capabilities }
        }
        val descriptors = buildList(persisted.size) {
            for (record in persisted) {
                val liveInfo = liveSnapshot[record.environmentId]
                val status = when {
                    record.revokedAt != null -> EnvironmentStatus.Revoked
                    liveInfo != null -> EnvironmentStatus.Online
                    else -> EnvironmentStatus.Offline
                }
                val persistedHeartbeat = record.lastHeartbeatAt?.toEpochMilliseconds()
                val lastHeartbeat = when {
                    liveInfo != null && persistedHeartbeat != null -> maxOf(liveInfo.second, persistedHeartbeat)
                    liveInfo != null -> liveInfo.second
                    else -> persistedHeartbeat
                }
                add(
                    EnvironmentDescriptor(
                        environmentId = record.environmentId,
                        displayName = record.displayName,
                        osPlatform = record.osPlatform,
                        hostname = record.hostname,
                        capabilities = liveCapsSnapshot[record.environmentId] ?: record.capabilities,
                        status = status,
                        connectionGeneration = if (status == EnvironmentStatus.Online) liveInfo?.first else null,
                        lastHeartbeatEpochMillis = lastHeartbeat,
                    ),
                )
            }
        }
        _environments.value = descriptors
        return descriptors
    }

    public fun activeGeneration(environmentId: EnvironmentId): ConnectionGeneration? =
        synchronized(stateLock) { liveSessions[environmentId]?.takeIf { !it.closed }?.generation }

    public fun activeCallCount(environmentId: EnvironmentId): Int =
        synchronized(stateLock) { liveSessions[environmentId]?.takeIf { !it.closed }?.pendingCalls?.size ?: 0 }

    public fun callState(callId: ExecutionCallId): RemoteCallState? =
        synchronized(stateLock) {
            for (live in liveSessions.values) {
                val handle = live.pendingCalls[callId]
                if (handle != null) {
                    return@synchronized if (handle.cancelling) {
                        RemoteCallState.Cancelling(handle.generation)
                    } else {
                        RemoteCallState.Dispatched(handle.generation)
                    }
                }
            }
            terminalCallStates[callId]
        }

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
        val revokedIds = mutableListOf<String>()
        val result = admissionLockFor(environmentId).withLock {
            val (revokedInDb, boundTokenIds) = withContext(tokenStore.ioDispatcher) {
                tokenStore.revokeEnvironmentAndCollectTokenIds(environmentId)
            }
            revokedIds += boundTokenIds
            agentCliRegistry.revokeByEnvironment(environmentId)
            val active = synchronized(stateLock) { liveSessions[environmentId] }
            if (active != null) {
                detachSession(active, DisconnectReason.EnvironmentRevoked)
            }
            withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
            revokedInDb || active != null
        }
        if (revokedIds.isNotEmpty()) {
            for (listener in environmentTokenRevocationListeners) {
                listener(revokedIds)
            }
        }
        return result
    }

    public suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor? {
        val trimmed = displayName.trim()
        require(trimmed.isNotEmpty()) { "Environment displayName must not be blank." }
        require(trimmed.length <= 128) { "Environment displayName exceeds maximum length of 128: ${trimmed.length}" }
        return admissionLockFor(environmentId).withLock {
            val updated = withContext(tokenStore.ioDispatcher) {
                tokenStore.renameEnvironment(environmentId, trimmed)
            } ?: return@withLock null
            withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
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
                agentCliRegistry.revokeByEnvironment(live.environmentId, live.generation)
                detachSession(live, DisconnectReason.EnvironmentRevoked)
            }
        }
        withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
    }

    internal suspend fun disconnectRevokedToken(tokenId: String) {
        val snapshot = synchronized(stateLock) { liveSessions.values.filter { !it.closed && it.tokenId == tokenId } }
        for (live in snapshot) {
            agentCliRegistry.revokeByEnvironment(live.environmentId, live.generation)
            detachSession(live, DisconnectReason.EnvironmentRevoked)
        }
        if (snapshot.isNotEmpty()) withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
    }

    public suspend fun closeAll() {
        val snapshot = synchronized(stateLock) { liveSessions.values.toList() }
        for (live in snapshot) {
            detachSession(live, DisconnectReason.SocketClosed)
        }
        withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
    }

    internal suspend fun handleAgentWebSocket(
        session: DefaultWebSocketServerSession,
        tokenContext: AuthenticatedTokenContext,
    ) {
        runAgentWebSocketSession(session, tokenContext)
    }

    internal fun markHeartbeatPersistedAt(environmentId: EnvironmentId, timestampMs: Long) {
        lastHeartbeatPersistMs[environmentId] = timestampMs
    }

    internal fun shouldPersistEnvironmentHeartbeat(
        environmentId: EnvironmentId,
        receivedAtMs: Long,
    ): Boolean {
        var shouldWrite = false
        lastHeartbeatPersistMs.compute(environmentId) { _, prev ->
            if (prev == null || receivedAtMs - prev >= DbHeartbeatPersistMinIntervalMillis) {
                shouldWrite = true
                receivedAtMs
            } else {
                prev
            }
        }
        return shouldWrite
    }

    internal fun updateLiveHeartbeatInMemory(
        environmentId: EnvironmentId,
        generation: ConnectionGeneration,
        heartbeatEpochMillis: Long,
    ) {
        val currentList = _environments.value
        var changed = false
        val updated = currentList.map { descriptor ->
            if (descriptor.environmentId == environmentId &&
                descriptor.status == EnvironmentStatus.Online &&
                descriptor.connectionGeneration == generation
            ) {
                val mergedHeartbeat = descriptor.lastHeartbeatEpochMillis
                    ?.let { maxOf(it, heartbeatEpochMillis) }
                    ?: heartbeatEpochMillis
                if (mergedHeartbeat != descriptor.lastHeartbeatEpochMillis) {
                    changed = true
                    descriptor.copy(lastHeartbeatEpochMillis = mergedHeartbeat)
                } else {
                    descriptor
                }
            } else {
                descriptor
            }
        }
        if (changed) {
            _environments.value = updated
        }
    }

    internal suspend fun emitTerminalExited(event: EnvironmentTerminalExitedEvent) {
        _terminalExitedEvents.tryEmit(event)
        if (onTerminalExited != null) {
            try {
                onTerminalExited.invoke(event)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                hubLogger.warn(error) {
                    "Terminal exit callback failed for env='${event.environmentId}' " +
                        "agent=${event.agentId} session=${event.sessionId}"
                }
            }
        }
    }

    internal suspend fun detachSession(
        live: LiveAgentSession,
        reason: DisconnectReason,
    ) {
        val message = disconnectedUnknownOutcomeMessage(live.environmentId, live.generation, reason)
        val failedHandles = mutableListOf<Pair<PendingCallHandle, RemoteCallState.FailedDisconnectedUnknownOutcome>>()
        val detachedTerminals = mutableListOf<RemoteTerminalHandle>()
        val orphanedBgTokenIds = mutableListOf<String>()
        val shouldClose: Boolean
        val acpBridges: List<EnvironmentAcpTransport>
        synchronized(stateLock) {
            if (liveSessions[live.environmentId] === live) {
                liveSessions.remove(live.environmentId)
                stdioMcp.disconnectedLocked()
            }
            shouldClose = !live.closed
            live.closed = true
            acpBridges = live.acpBridges.values.toList()
            live.acpBridges.clear()
            for ((callId, handle) in live.pendingCalls) {
                val failedState = RemoteCallState.FailedDisconnectedUnknownOutcome(
                    generation = live.generation,
                    reason = reason,
                    message = message,
                )
                recordTerminalCallStateLocked(callId, failedState)
                failedHandles.add(handle to failedState)
            }
            live.pendingCalls.clear()
            detachedTerminals.addAll(live.terminals.values)
            live.terminals.clear()
            val iter = backgroundShellCliTokens.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.environmentId == live.environmentId && entry.key.generation == live.generation) {
                    orphanedBgTokenIds.add(entry.value)
                    iter.remove()
                }
            }
        }
        // End each transport before the first suspendable cleanup so its streams close even if
        // the disconnect handler is cancelled or terminal cleanup stalls.
        for (bridge in acpBridges) bridge.end(AcpBridgeCloseCause.EnvironmentDisconnect(reason))
        // Mark all managed terminals on this connection unavailable BEFORE completing call deferreds
        // (never forging exitCode = -1, releasing stale residency immediately).
        for (terminal in detachedTerminals) {
            runCatching { terminal.onConnectionLost(reason) }
        }
        runCatching {
            terminalStore?.onConnectionDisconnected(live.environmentId, live.generation, reason)
        }
        // Immediately revoke all in-memory AgentCli credentials bound to this connection generation.
        agentCliRegistry.revokeByEnvironment(live.environmentId, live.generation)
        for (tokenId in orphanedBgTokenIds) {
            agentCliRegistry.revokeByCredentialId(tokenId)
        }
        for ((handle, failedState) in failedHandles) {
            handle.deferred.complete(failedState)
        }
        if (shouldClose) {
            withContext(NonCancellable) { notifyAcpDisconnected(live) }
            closeLiveSession(
                live = live,
                closeReason = CloseReason(CloseReason.Codes.GOING_AWAY, reason.name),
            )
        }
    }
}

private const val MaxRetainedTerminalCallStates: Int = 1024
