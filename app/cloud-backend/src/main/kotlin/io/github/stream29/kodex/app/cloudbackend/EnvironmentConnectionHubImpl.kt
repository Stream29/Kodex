@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentId
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCallTracker
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.createBuiltInLocalEnvironmentDescriptor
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
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock

private val hubLogger = KotlinLogging.logger {}

internal const val DbHeartbeatPersistMinIntervalMillis: Long = 30_000L

internal fun buildHostLocalEnvironmentDescriptor(): EnvironmentDescriptor {
    val rawOs = System.getProperty("os.name").orEmpty().lowercase()
    val osPlatform = when {
        "mac" in rawOs || "darwin" in rawOs -> OsPlatform.Macos
        "win" in rawOs -> OsPlatform.Windows
        else -> OsPlatform.Linux
    }
    val hostname = runCatching { InetAddress.getLocalHost().hostName }
        .getOrNull()
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: "localhost"
    return createBuiltInLocalEnvironmentDescriptor(osPlatform = osPlatform, hostname = hostname)
}

/**
 * Central Cloud Backend hub managing outbound Environment Agent WebSocket connections
 * (`/agent/v1/connect`), connection generations, heartbeat liveness, environment inventory,
 * and remote execution dispatch.
 */
public class EnvironmentConnectionHub(
    internal val tokenStore: PostgresDeviceTokenStore,
    internal val config: EnvironmentHubConfig = EnvironmentHubConfig(),
    internal val backendUrlProvider: () -> String = { "" },
    internal val clock: Clock = Clock.System,
    private val onTerminalExited: (suspend (EnvironmentTerminalExitedEvent) -> Unit)? = null,
) {
    internal val stateLock: Any = Any()
    internal val tracker: EnvironmentCallTracker = EnvironmentCallTracker()
    internal val liveSessions: MutableMap<EnvironmentId, LiveAgentSession> = mutableMapOf()
    internal val pendingCalls: MutableMap<ExecutionCallId, PendingCallHandle> = mutableMapOf()
    private val lastHeartbeatPersistMs: ConcurrentHashMap<EnvironmentId, Long> = ConcurrentHashMap()
    internal val backgroundShellCliTokens: ConcurrentHashMap<BackgroundShellKey, String> = ConcurrentHashMap()
    private val localEnvironmentDescriptor: EnvironmentDescriptor = buildHostLocalEnvironmentDescriptor()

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
        val descriptors = buildList(persisted.size + 1) {
            add(localEnvironmentDescriptor)
            for (record in persisted) {
                if (record.environmentId == BuiltInLocalEnvironmentId) continue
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
        synchronized(stateLock) { tracker.activeGeneration(environmentId) }

    public fun callState(callId: ExecutionCallId): RemoteCallState? =
        synchronized(stateLock) { tracker.callState(callId) }

    public suspend fun dispatchCall(
        environmentId: EnvironmentId,
        operation: EnvironmentOperation,
        agentId: AgentId? = null,
        callId: ExecutionCallId? = null,
        onChunk: RemoteCallChunkListener? = null,
        invocationId: String? = null,
    ): RemoteCallState = executeDispatchCall(environmentId, operation, agentId, callId, onChunk, invocationId)

    public suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        if (environmentId == BuiltInLocalEnvironmentId || environmentId.value.trim() == BuiltInLocalEnvironmentIdValue) {
            return false
        }
        val revokedInDb = withContext(tokenStore.ioDispatcher) {
            tokenStore.revokeEnvironment(environmentId)
        }
        val active = synchronized(stateLock) { liveSessions[environmentId] }
        if (active != null) {
            detachSession(active, DisconnectReason.EnvironmentRevoked)
        }
        withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
        return revokedInDb || active != null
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
        val orphanedBgTokenIds = mutableListOf<String>()
        val shouldClose: Boolean
        synchronized(stateLock) {
            if (liveSessions[live.environmentId] === live) {
                liveSessions.remove(live.environmentId)
            }
            val terminated = tracker.detachConnection(
                environmentId = live.environmentId,
                generation = live.generation,
                reason = reason,
                message = message,
            )
            for ((callId, failedState) in terminated) {
                val handle = pendingCalls.remove(callId)
                if (handle != null) {
                    failedHandles.add(handle to failedState)
                }
            }
            val iter = backgroundShellCliTokens.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.environmentId == live.environmentId && entry.key.generation == live.generation) {
                    orphanedBgTokenIds.add(entry.value)
                    iter.remove()
                }
            }
            shouldClose = !live.closed
            live.closed = true
        }
        if (orphanedBgTokenIds.isNotEmpty()) {
            withContext(NonCancellable + tokenStore.ioDispatcher) {
                for (tokenId in orphanedBgTokenIds) {
                    runCatching { tokenStore.deleteAgentCliToken(tokenId) }
                }
            }
        }
        for ((handle, failedState) in failedHandles) {
            handle.chunkChannel?.close()
            handle.deferred.complete(failedState)
        }
        if (shouldClose) {
            closeLiveSession(
                live = live,
                closeReason = CloseReason(CloseReason.Codes.GOING_AWAY, reason.name),
            )
        }
    }
}
