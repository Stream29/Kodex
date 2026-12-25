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
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val hubLogger = KotlinLogging.logger {}

internal const val DbHeartbeatPersistMinIntervalMillis: Long = 30_000L
internal const val SessionCleanupTimeoutMillis = 2_000L
private const val InFlightHandshakeDrainTimeoutMillis = 5_000L

internal class InFlightHandshake(parent: Job?) {
    val handshakeJob = Job(parent)
    val done = CompletableDeferred<Unit>()
}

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
    internal val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    public val inventory: EnvironmentInventory = EnvironmentInventory(this, rateLimiter, newEnrollmentToken)
    public val backendInstanceId: BackendInstanceId = auth.backendInstanceId
    public val fileTransfers: FileTransferHub = FileTransferHub(streams, owners, diagnostics)
    private val admissionLocks: ConcurrentHashMap<EnvironmentId, Mutex> = ConcurrentHashMap()
    internal val sessions = SessionRegistry(stateLock, onStdioConnected, onStdioDisconnected)
    internal val liveSessions get() = sessions.liveSessions
    internal val relayByteBudget: RelayByteBudget = RelayByteBudget(maxBytes = DefaultControlOutgoingMaxBytes)

    public val isAcceptingConnections: Boolean get() = sessions.isAcceptingConnections
    public fun closeAdmission(): Unit = sessions.closeAdmission()

    internal class SessionRegistry(
        val stateLock: Any,
        private val onStdioConnected: (EnvironmentId, ConnectionGeneration, (EnvironmentControlFrame.McpStdioConfigSync) -> Boolean) -> Unit,
        private val onStdioDisconnected: (EnvironmentId) -> Unit,
    ) {
        private var acceptingConnections = true
        private val inFlightHandshakes = linkedSetOf<InFlightHandshake>()
        internal val liveSessions: MutableMap<EnvironmentId, LiveAgentSession> = mutableMapOf()

        public val isAcceptingConnections: Boolean get() = synchronized(stateLock) { acceptingConnections }

        internal fun beginHandshakeAdmission(parent: Job?): InFlightHandshake? = synchronized(stateLock) {
            if (!acceptingConnections) return null
            InFlightHandshake(parent).also { inFlightHandshakes.add(it) }
        }

        // A lease can be visible to local callers before the claim response comes back.
        internal fun stageSession(session: LiveAgentSession): Boolean = synchronized(stateLock) {
            if (!acceptingConnections) return false
            check(session.phase == SessionPhase.Staging && session.environmentId !in liveSessions)
            liveSessions[session.environmentId] = session
            true
        }

        internal fun tryPublishAdmittedSession(handshake: InFlightHandshake, session: LiveAgentSession): Boolean =
            synchronized(stateLock) {
                if (!acceptingConnections || !handshake.handshakeJob.isActive ||
                    session.phase != SessionPhase.Staging || liveSessions[session.environmentId] !== session ||
                    !inFlightHandshakes.remove(handshake)
                ) return false
                session.phase = SessionPhase.Live
                onStdioConnected(session.environmentId, session.generation, session.outgoing::enqueueConfigSync)
                true
            }

        internal fun finishHandshakeAdmission(handshake: InFlightHandshake) {
            synchronized(stateLock) { inFlightHandshakes.remove(handshake) }
            handshake.handshakeJob.cancel()
            handshake.done.complete(Unit)
        }

        /** Stop accepting sockets without interrupting work on already published connections. */
        public fun closeAdmission() {
            val handshakes = synchronized(stateLock) {
                acceptingConnections = false
                inFlightHandshakes.toList()
            }
            for (handshake in handshakes) handshake.handshakeJob.cancel()
        }

        fun detach(
            live: LiveAgentSession, disconnect: EnvironmentDisconnect, requireCurrent: Boolean = false,
        ): DetachedSession? = synchronized(stateLock) {
            if (live.closed || (requireCurrent && liveSessions[live.environmentId] !== live)) return null
            val diagnostic = disconnect.describe(live.environmentId, live.generation)
            val wasLive = live.phase == SessionPhase.Live
            live.disconnect = disconnect
            live.phase = SessionPhase.Closed
            val unsentCallIds = live.outgoing.closeAndCollectUnsentCallIds()
            if (liveSessions[live.environmentId] === live) {
                liveSessions.remove(live.environmentId)
                if (wasLive) onStdioDisconnected(live.environmentId)
            }
            val acpBridges = live.acpBridges.values.toList()
            live.acpBridges.clear()
            val notSent = RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, diagnostic)
            val unknown = RemoteCallState.FailedDisconnectedUnknownOutcome(live.generation, disconnect.reason, diagnostic)
            val relayFailures = mutableListOf<Pair<String, RemoteCallState>>()
            for (key in live.admittingRelayKeys) relayFailures.add(key to notSent)
            live.admittingRelayKeys.clear()
            val failedHandles = live.pendingCalls.map { (callId, handle) ->
                handle.unsentOnDetach = callId in unsentCallIds
                val failedState = if (handle.unsentOnDetach) notSent else unknown
                handle.relayKey?.let { relayFailures.add(it to failedState) }
                handle to failedState
            }
            live.pendingCalls.clear()
            DetachedSession(
                failedHandles,
                if (disconnect.reason == DisconnectReason.GenerationSuperseded) emptyList() else relayFailures,
                acpBridges,
            )
        }

        suspend fun drain(detach: suspend (LiveAgentSession) -> Unit) {
            val (sessions, handshakes) = synchronized(stateLock) {
                acceptingConnections = false
                liveSessions.values.toList() to inFlightHandshakes.toList()
            }
            for (handshake in handshakes) handshake.handshakeJob.cancel()
            for (live in sessions) detach(live)
            val drained = withTimeoutOrNull(InFlightHandshakeDrainTimeoutMillis) {
                for (handshake in handshakes) handshake.done.await()
            }
            if (drained == null) hubLogger.warn {
                "Timed out draining ${handshakes.count { !it.done.isCompleted }} environment handshakes."
            }
        }
    }

    internal fun liveSession(id: EnvironmentId): LiveAgentSession? = synchronized(stateLock) { liveSessions[id] }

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

    @Volatile
    public var onAcpTerminated: ((EnvironmentId, Long, String) -> Unit)? = null

    public fun requestAcpTermination(id: EnvironmentId, generation: ConnectionGeneration, bridgeId: String) {
        val live = synchronized(stateLock) {
            liveSessions[id]?.takeIf { it.phase == SessionPhase.Live && it.generation == generation }
        } ?: return
        val bridge = currentAcpBridge(live, generation, bridgeId)
        if (bridge?.end(AcpBridgeCloseCause.LostOwner) != true) {
            // A reconnected socket has no local handle. Ask the Daemon for proof of absence.
            live.outgoing.openAcpBridge(bridgeId).enqueueUrgentClose()
        }
    }

    public fun attachAcpBridge(live: LiveAgentSession, id: String, maxChunks: Int): EnvironmentAcpTransport =
        synchronized(stateLock) {
            check(live.phase == SessionPhase.Live && liveSessions[live.environmentId] === live)
            val bridge = EnvironmentAcpTransport(maxChunks, id, live) { closed ->
                synchronized(stateLock) { live.acpBridges.remove(id, closed) }
            }
            check(live.acpBridges.putIfAbsent(id, bridge) == null)
            bridge
        }

    public suspend fun sendAcpOpen(
        live: LiveAgentSession, frame: EnvironmentControlFrame.AcpBridgeOpen,
        authorized: suspend () -> Boolean = { true },
    ): Boolean {
        val bytes = estimateControlFrameBytes(frame)
        while (live.outgoing.awaitControlCapacity(bytes) && authorized()) {
            // Removal uses the same lock before enqueueing Close. An Open delayed by
            // backpressure must never appear after the Daemon has acknowledged absence.
            val result = synchronized(stateLock) {
                if (liveSessions[live.environmentId] !== live || live.generation != frame.generation ||
                    live.acpBridges[frame.bridgeId]?.isOpen != true
                ) return false
                live.outgoing.tryEnqueueControl(frame, bytes)
            }
            when (result) {
                ControlEnqueueResult.Enqueued -> return true
                ControlEnqueueResult.Closed -> return false
                ControlEnqueueResult.NeedSpace -> continue
            }
        }
        return false
    }

    private fun currentAcpBridge(live: LiveAgentSession, generation: ConnectionGeneration, bridgeId: String) =
        synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live || live.generation != generation) {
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
        if (frame.generation != live.generation) return
        val bridge = currentAcpBridge(live, frame.generation, frame.bridgeId)
        when (val state = frame.state) {
            AcpBridgeState.Ready -> bridge?.markReady()
            AcpBridgeState.Terminated -> onAcpTerminated?.invoke(live.environmentId, frame.generation.value, frame.bridgeId)
            // Closing this transport notifies its provider through the incoming stream. A
            // generation-wide broadcast here can close a different or newly recovered bridge.
            // The arbitrary process-exit message is not transport metadata and may be raw stderr.
            is AcpBridgeState.Exited -> bridge?.end(AcpBridgeCloseCause.RemoteExit(state.exitCode))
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

    public suspend fun boundOwner(environmentId: EnvironmentId): EnvironmentOwner? {
        val caller = currentUser()
        val owner = owners.current(environmentId)?.takeIf { it.permits(caller) } ?: return null
        val registered = withContext(store.ioDispatcher) { store.bindEnvironment(caller, environmentId) }
        return owner.takeIf { registered?.owner == it.envOwner }
    }

    public suspend fun activeGeneration(environmentId: EnvironmentId): ConnectionGeneration? =
        boundOwner(environmentId)?.generation

    public suspend fun isCurrentDirectoryOwner(id: EnvironmentId, generation: ConnectionGeneration): Boolean =
        withContext(store.ioDispatcher) { store.isCurrentGeneration(id, generation) } && activeGeneration(id) == generation

    public suspend fun kodexHome(environmentId: EnvironmentId): String? = boundOwner(environmentId)?.kodexHome

    public suspend fun dispatchCall(
        environmentId: EnvironmentId,
        operation: EnvironmentOperation,
        agentId: AgentId? = null,
        callId: ExecutionCallId? = null,
        invocationId: String? = null,
        stdioAdmission: StdioMcpDispatchAdmission? = null,
        expectedGeneration: ConnectionGeneration? = null,
    ): RemoteCallState = executeDispatchCall(
        environmentId = environmentId,
        operation = operation,
        agentId = agentId,
        callId = callId,
        invocationId = invocationId,
        exactSession = null,
        stdioAdmission = stdioAdmission,
        expectedGeneration = expectedGeneration,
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
            sessions.drain { detachSession(it, DisconnectReason.SocketClosed) }
        }
    }

    internal class DetachedSession(
        val failedHandles: List<Pair<PendingCallHandle, RemoteCallState>>,
        val relayFailures: List<Pair<String, RemoteCallState>>,
        val acpBridges: List<EnvironmentAcpTransport>,
    ) {
        inline fun settle(live: LiveAgentSession, observe: (PendingCallHandle, RemoteCallState, Boolean) -> Unit) {
            live.sessionJob?.cancel()
            for ((handle, state) in failedHandles) observe(handle, state, handle.deferred.complete(state))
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
        val detached = sessions.detach(live, disconnect, requireCurrent) ?: return
        // End each transport before the first suspendable cleanup so its streams close even if
        // the disconnect handler is cancelled.
        for (bridge in detached.acpBridges) bridge.end(AcpBridgeCloseCause.EnvironmentDisconnect(diagnostic))
        // Revoke only generation-bound AgentCli credentials (e.g. ACP bridges). Remote terminal
        // credentials (connectionGeneration == null) survive short WS disconnects until exit/kill/TTL.
        withContext(NonCancellable) {
            detached.settle(live) { handle, failedState, firstCompletion ->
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
            try {
                if (detached.relayFailures.isNotEmpty()) {
                    cleanup(live, "flush relayed call failures", disconnectFlushTimeout(recheck)) {
                        flushRelayedCallFailures(live, detached.relayFailures)
                    }
                }
                releaseOwner(live)
                cleanup(live, "revoke credentials") {
                    injector.revokeByEnvironment(
                        live.environmentId,
                        if (revokeAllEnvironmentCredentials) null else live.generation,
                    )
                }
                cleanup(live, "notify ACP disconnect") { notifyAcpDisconnected(live) }
            } finally {
                try {
                    closeSocket(live.wsSession, EnvironmentClose(1001, reason.name))
                } finally {
                    live.socketCloseDone.complete(Unit)
                }
            }
        }
    }

    internal suspend fun releaseOwner(live: LiveAgentSession) = cleanup(live, "release owner") {
        owners.release(live.environmentId, live.owner(replicaId))
    }

    private suspend fun cleanup(
        live: LiveAgentSession, operation: String, timeoutMillis: Long = SessionCleanupTimeoutMillis,
        block: suspend () -> Unit,
    ) {
        try {
            if (withTimeoutOrNull(timeoutMillis) { block() } == null) {
                hubLogger.warn { "Timed out trying to $operation for ${live.environmentId}/${live.generation}." }
            }
        } catch (failure: Exception) {
            hubLogger.warn(diagnostics.forLog(failure)) { "Failed to $operation for ${live.environmentId}/${live.generation}." }
        }
    }
}
