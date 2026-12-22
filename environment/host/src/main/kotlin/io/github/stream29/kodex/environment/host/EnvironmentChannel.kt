@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.StdioMcpDispatchAdmission
import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val hubLogger = KotlinLogging.logger {}

internal const val DbHeartbeatPersistMinIntervalMillis: Long = 30_000L

/** One live socket per environment, fenced by both the durable generation and its replica lease. */
public class EnvironmentChannel(
    internal val stateLock: Any,
    internal val onStdioConnected: (EnvironmentId, ConnectionGeneration, (EnvironmentControlFrame.McpStdioConfigSync) -> Boolean) -> Unit,
    internal val onStdioDisconnected: (EnvironmentId) -> Unit,
    internal val onStdioState: (EnvironmentId, EnvironmentControlFrame.McpStdioStatePush) -> Unit,
    internal val admitStdio: (EnvironmentId, StdioMcpDispatchAdmission, EnvironmentOperation) -> Boolean,
    internal val store: EnvironmentStore,
    internal val auth: EnvironmentAuthPort,
    internal val injector: EnvironmentEnvInjector,
    internal val onShellsDiscovered: OnShellsDiscovered,
    internal val onRevoked: OnEnvironmentRevoked,
    internal val owners: EnvironmentOwnerDirectory,
    internal val commands: EnvironmentCommandStore,
    internal val replicaId: String,
    internal val config: EnvironmentHubConfig,
    internal val clock: Clock,
    internal val openAcp: (LiveAgentSession, AcpOpenRequest) -> Unit,
    internal val diagnostics: EnvironmentDiagnostics,
    streams: BoundedByteStreamFactory,
    rateLimiter: IpAttemptLimiter,
    newEnrollmentToken: () -> String,
) {
    public val inventory: EnvironmentInventory = EnvironmentInventory(this, rateLimiter, newEnrollmentToken)
    public val backendInstanceId: BackendInstanceId = auth.backendInstanceId
    public val fileTransfers: FileTransferHub = FileTransferHub(streams, owners, diagnostics)
    private val admissionLocks: ConcurrentHashMap<EnvironmentId, Mutex> = ConcurrentHashMap()
    internal val liveSessions: MutableMap<EnvironmentId, LiveAgentSession> = mutableMapOf()

    internal fun liveSession(id: EnvironmentId): LiveAgentSession? = synchronized(stateLock) { liveSessions[id] }

    public fun localKodexHome(id: EnvironmentId): String? = synchronized(stateLock) {
        liveSessions[id]?.takeIf { !it.closed }?.kodexHome
    }

    @Volatile
    internal var callDiagnosticObserverForTest: ((Level, String) -> Unit)? = null

    internal inline fun logCallLifecycleDebug(logger: KLogger, crossinline message: () -> String) {
        val observer = callDiagnosticObserverForTest
        if (observer != null) {
            val text = message()
            observer(Level.DEBUG, text)
            logger.debug { text }
        } else {
            logger.debug { message() }
        }
    }

    internal inline fun logCallResultDropWarn(logger: KLogger, crossinline message: () -> String) {
        val observer = callDiagnosticObserverForTest
        if (observer != null) {
            val text = message()
            observer(Level.WARN, text)
            logger.warn { text }
        } else {
            logger.warn { message() }
        }
    }

    @Volatile
    public var onAcpEnvironmentDisconnected: (suspend (environmentId: String, generation: Long) -> Unit)? = null

    public fun attachAcpBridge(live: LiveAgentSession, id: String, maxChunks: Int): EnvironmentAcpTransport =
        synchronized(stateLock) {
            check(!live.closed && liveSessions[live.environmentId] === live)
            val bridge = EnvironmentAcpTransport(maxChunks, id, live) { closed ->
                synchronized(stateLock) { live.acpBridges.remove(id, closed) }
            }
            check(live.acpBridges.putIfAbsent(id, bridge) == null)
            bridge
        }

    public suspend fun sendAcpOpen(live: LiveAgentSession, frame: EnvironmentControlFrame.AcpBridgeOpen): Boolean =
        live.outgoing.sendControl(frame)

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
            hubLogger.warn(diagnostics.forLog(failure)) {
                "ACP disconnect cleanup failed for ${live.environmentId}/${live.generation}."
            }
        }
    }

    public fun admissionLockFor(environmentId: EnvironmentId): Mutex =
        admissionLocks.computeIfAbsent(environmentId) { Mutex() }

    public suspend fun activeGeneration(environmentId: EnvironmentId): ConnectionGeneration? =
        owners.current(environmentId)?.generation

    public suspend fun isGenerationLive(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean =
        activeGeneration(environmentId) == generation

    public suspend fun kodexHome(environmentId: EnvironmentId): String? = owners.current(environmentId)?.kodexHome

    public suspend fun dispatchCall(
        environmentId: EnvironmentId,
        operation: EnvironmentOperation,
        agentId: AgentId? = null,
        callId: ExecutionCallId? = null,
        invocationId: String? = null,
        stdioAdmission: StdioMcpDispatchAdmission? = null,
    ): RemoteCallState = executeDispatchCall(
        environmentId = environmentId,
        operation = operation,
        agentId = agentId,
        callId = callId,
        invocationId = invocationId,
        exactSession = null,
        stdioAdmission = stdioAdmission,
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

    /**
     * Bounded periodic PG re-verification for active daemon connections: detaches any live socket
     * whose environment or daemon token was revoked out-of-band (e.g. via admin CLI `env revoke`
     * or `token revoke`).
     */
    public suspend fun reverifyActiveConnections() {
        val snapshot = synchronized(stateLock) { liveSessions.values.filter { !it.closed }.toList() }
        if (snapshot.isEmpty()) return
        val checks = snapshot.map { ActiveConnectionAuthCheck(it.environmentId, it.tokenId) }
        val revoked = withContext(store.ioDispatcher) { auth.findRevokedConnections(checks) }
        if (revoked.isEmpty()) return
        for (live in snapshot) {
            if (ActiveConnectionAuthCheck(live.environmentId, live.tokenId) in revoked) {
                detachSession(
                    live,
                    DisconnectReason.EnvironmentRevoked,
                    requireCurrent = true,
                    revokeAllEnvironmentCredentials = true,
                )
            }
        }
    }

    public suspend fun disconnectRevokedToken(tokenId: String) {
        val snapshot = synchronized(stateLock) { liveSessions.values.filter { !it.closed && it.tokenId == tokenId } }
        for (live in snapshot) {
            detachSession(
                live,
                DisconnectReason.EnvironmentRevoked,
                requireCurrent = true,
                revokeAllEnvironmentCredentials = true,
            )
        }
        if (snapshot.isNotEmpty()) inventory.refreshEnvironments()
    }

    public suspend fun closeAll() {
        withContext(NonCancellable) {
            val snapshot = synchronized(stateLock) { liveSessions.values.toList() }
            for (live in snapshot) detachSession(live, DisconnectReason.SocketClosed)
        }
    }

    internal suspend fun detachSession(
        live: LiveAgentSession,
        reason: DisconnectReason,
        details: String? = null,
        requireCurrent: Boolean = false,
        revokeAllEnvironmentCredentials: Boolean = false,
    ) {
        val disconnect = EnvironmentDisconnect(reason, details)
        val diagnostic = disconnect.describe(live.environmentId, live.generation)
        val failedHandles = mutableListOf<Pair<PendingCallHandle, RemoteCallState>>()
        val acpBridges: List<EnvironmentAcpTransport>
        synchronized(stateLock) {
            if (live.closed || (requireCurrent && liveSessions[live.environmentId] !== live)) return
            live.disconnect = disconnect
            live.closed = true
            val unsentCallIds = live.outgoing.closeAndCollectUnsentCallIds()
            if (liveSessions[live.environmentId] === live) {
                liveSessions.remove(live.environmentId)
                onStdioDisconnected(live.environmentId)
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
                val firstCompletion = handle.deferred.complete(failedState)
                val classification = when (failedState) {
                    is RemoteCallState.FailedNotDispatched -> "unsent"
                    else -> "unknown_outcome"
                }
                logCallLifecycleDebug(hubLogger) {
                    "Removed pending environment call: env='${live.environmentId.safeDiagnosticId()}' " +
                        "generation=${live.generation.value} callId=${handle.callId.safeDiagnosticId()} " +
                        "reason=session_detached disconnectReason=${reason.name} " +
                        "classification=$classification firstCompletion=$firstCompletion"
                }
            }
            live.sessionJob?.cancel()
            try {
                cleanup(live, "release owner") {
                    owners.release(live.environmentId, live.owner(replicaId))
                }
                cleanup(live, "revoke credentials") {
                    injector.revokeByEnvironment(
                        live.environmentId,
                        if (revokeAllEnvironmentCredentials) null else live.generation,
                    )
                }
                cleanup(live, "notify ACP disconnect") { notifyAcpDisconnected(live) }
            } finally {
                closeLiveSession(
                    live = live,
                    closeReason = EnvironmentClose(1001, reason.name),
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
            hubLogger.warn(diagnostics.forLog(failure)) { "Failed to $operation for ${live.environmentId}/${live.generation}." }
        }
    }
}
