@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.StdioMcpDispatchAdmission
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.acp.contract.AcpPromptCommit
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireMode
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalCancelStatus
import io.github.stream29.kodex.env.protocol.AcpLocalConfigOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalPromptAuthorization
import io.github.stream29.kodex.env.protocol.AcpLocalStageOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalTarget
import io.github.stream29.kodex.env.protocol.AcpRawByteChunk
import io.github.stream29.kodex.env.protocol.MaxAcpLocalOperationTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalProbeTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalStagePayloadBytes
import io.github.stream29.kodex.env.protocol.encodeAcpRawChunks
import kotlinx.coroutines.channels.Channel
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.MaxReplicaTerminalPullCalls
import io.github.stream29.kodex.env.protocol.MaxReplicaTerminalPullExecutions
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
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
    public val commands: EnvironmentCommandStore,
    internal val replicaId: String,
    internal val config: EnvironmentHubConfig,
    internal val clock: Clock,
    internal val diagnostics: EnvironmentDiagnostics,
    streams: BoundedByteStreamFactory,
    rateLimiter: IpAttemptLimiter,
    newEnrollmentToken: () -> String,
    internal val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    internal val admitAcpPreparation: (suspend (LiveAgentSession, key: String, payload: String, ttlMillis: Long) -> String)? = null,
    internal val onAcpMonitorTick: (suspend (LiveAgentSession) -> Unit)? = null,
) {
    public val inventory: EnvironmentInventory = EnvironmentInventory(this, rateLimiter, newEnrollmentToken)
    public val backendInstanceId: BackendInstanceId = auth.backendInstanceId
    public val fileTransfers: FileTransferHub = FileTransferHub(streams, owners, diagnostics)
    private val admissionLocks: ConcurrentHashMap<EnvironmentId, Mutex> = ConcurrentHashMap()
    internal val sessions = SessionRegistry(stateLock, onStdioConnected, onStdioDisconnected)
    internal val liveSessions get() = sessions.liveSessions
    internal val relayByteBudget: RelayByteBudget = RelayByteBudget(maxBytes = DefaultControlOutgoingMaxBytes)
    internal val terminalPullCallPermits: Semaphore = Semaphore(MaxReplicaTerminalPullCalls)
    internal val terminalPullExecutionPermits: Semaphore = Semaphore(MaxReplicaTerminalPullExecutions)

    @Volatile
    public var terminalPullRelay: TerminalOutputPullRelayPort? = null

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
            val acpAcquires = live.acpAcquires.values.toList()
            live.acpAcquires.clear()
            val acpProbes = live.acpProbes.values.toList()
            live.acpProbes.clear()
            val acpLocalCalls = live.acpLocalCalls.values.toList()
            live.acpLocalCalls.clear()
            live.acpMonitorWakeup.close()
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
                acpAcquires,
                acpProbes,
                acpLocalCalls,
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

    public fun currentLiveSession(id: EnvironmentId): LiveAgentSession? = synchronized(stateLock) {
        liveSessions[id]?.takeIf { it.phase == SessionPhase.Live }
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

    @Volatile
    public var onAcpTerminated: ((EnvironmentId, Long, String) -> Unit)? = null

    public fun requestAcpTermination(id: EnvironmentId, generation: ConnectionGeneration, bridgeId: String) {
        val live = synchronized(stateLock) {
            liveSessions[id]?.takeIf { it.phase == SessionPhase.Live && it.generation == generation }
        } ?: return
        live.outgoing.enqueueAcpClose(bridgeId)
    }

    internal fun acceptAcpState(live: LiveAgentSession, frame: EnvironmentControlFrame.AcpBridgeStatePush) {
        if (frame.generation != live.generation) return
        if (frame.state === AcpBridgeState.Terminated) {
            onAcpTerminated?.invoke(live.environmentId, frame.generation.value, frame.bridgeId)
        }
    }

    /** Sends an independent, short-lived, credential-free config probe to the Daemon. */
    public suspend fun probeAcpLocal(
        live: LiveAgentSession,
        probeId: String,
        command: String,
        args: List<String>,
        cwd: String,
        timeoutMs: Long = MaxAcpLocalProbeTimeoutMillis,
    ): AcpLocalProbeOutcome {
        val boundedTimeout = timeoutMs.coerceIn(1L, MaxAcpLocalProbeTimeoutMillis)
        val frame = EnvironmentControlFrame.AcpLocalProbe(
            generation = live.generation,
            probeId = probeId,
            command = command,
            args = args,
            cwd = cwd,
            timeoutMillis = boundedTimeout,
        )
        val frameBytes = estimateControlFrameBytes(frame)
        var registered: PendingAcpProbe? = null
        while (registered == null) {
            val precheck = synchronized(stateLock) {
                when {
                    live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ->
                        AcpLocalProbeOutcome.Disconnected
                    probeId in live.acpProbes -> AcpLocalProbeOutcome.Failed("duplicate", "Duplicate ACP probe ID.")
                    else -> null
                }
            }
            if (precheck != null) return precheck
            if (!live.outgoing.awaitControlCapacity(frameBytes)) return AcpLocalProbeOutcome.Disconnected
            currentCoroutineContext().ensureActive()
            val rejected = synchronized(stateLock) {
                when {
                    live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ->
                        AcpLocalProbeOutcome.Disconnected
                    probeId in live.acpProbes -> AcpLocalProbeOutcome.Failed("duplicate", "Duplicate ACP probe ID.")
                    else -> when (live.outgoing.tryEnqueueControl(frame, frameBytes)) {
                        ControlEnqueueResult.Enqueued -> {
                            registered = PendingAcpProbe(live, probeId).also { live.acpProbes[probeId] = it }
                            null
                        }
                        ControlEnqueueResult.Closed -> AcpLocalProbeOutcome.Disconnected
                        ControlEnqueueResult.NeedSpace -> null
                    }
                }
            }
            if (rejected != null) return rejected
        }
        val pending = checkNotNull(registered)
        return try {
            withTimeoutOrNull(boundedTimeout) { pending.deferred.await() } ?: AcpLocalProbeOutcome.TimedOut
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                synchronized(stateLock) {
                    if (live.acpProbes[probeId] === pending) {
                        live.acpProbes.remove(probeId)
                        live.outgoing.removeUnsentAcpProbe(probeId)
                    }
                }
            }
            throw cancel
        } finally {
            synchronized(stateLock) {
                live.acpProbes.remove(probeId, pending)
            }
        }
    }

    internal fun acceptAcpProbeResult(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalProbeResult,
    ) {
        val pending = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != frame.generation
            ) return@synchronized null
            live.acpProbes.remove(frame.probeId)
        } ?: return
        pending.deferred.complete(frame.outcome)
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

    /** Acquires or reuses one Daemon-owned per-Agent ACP attachment on this exact live socket. */
    @OptIn(ExperimentalCoroutinesApi::class)
    public suspend fun acquireAcpLocal(
        live: LiveAgentSession,
        target: AcpLocalTarget,
        mode: AcpLocalAcquireMode,
    ): AcpLocalAcquireOutcome {
        val call = target.call
        val frame = EnvironmentControlFrame.AcpLocalAcquire(target, mode)
        val frameBytes = estimateControlFrameBytes(frame)
        var registered: PendingAcpAcquire? = null
        while (registered == null) {
            val precheck = synchronized(stateLock) {
                when {
                    live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                        live.generation != call.generation || call.environmentId != live.environmentId ->
                        AcpLocalAcquireOutcome.Disconnected
                    call.callId in live.acpAcquires -> AcpLocalAcquireOutcome.Stale
                    else -> null
                }
            }
            if (precheck != null) return precheck
            if (!live.outgoing.awaitControlCapacity(frameBytes)) return AcpLocalAcquireOutcome.Disconnected
            if (boundOwner(live.environmentId) != live.owner(replicaId)) return AcpLocalAcquireOutcome.Disconnected
            currentCoroutineContext().ensureActive()
            val rejected = synchronized(stateLock) {
                when {
                    live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                        live.generation != call.generation || call.environmentId != live.environmentId ->
                        AcpLocalAcquireOutcome.Disconnected
                    call.callId in live.acpAcquires -> AcpLocalAcquireOutcome.Stale
                    else -> when (live.outgoing.tryEnqueueControl(frame, frameBytes)) {
                        ControlEnqueueResult.Enqueued -> {
                            registered = PendingAcpAcquire(live, call).also { live.acpAcquires[call.callId] = it }
                            null
                        }
                        ControlEnqueueResult.Closed -> AcpLocalAcquireOutcome.Disconnected
                        ControlEnqueueResult.NeedSpace -> null
                    }
                }
            }
            if (rejected != null) return rejected
        }
        val pending = checkNotNull(registered)
        return try {
            pending.deferred.await()
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                var attachmentGeneration: Long? = null
                val shouldRelease = synchronized(stateLock) {
                    if (live.acpAcquires[call.callId] === pending) {
                        live.acpAcquires.remove(call.callId)
                        val unsent = live.outgoing.removeUnsentAcpAcquire(call.callId)
                        !unsent && !live.closed
                    } else if (pending.deferred.isCompleted && !pending.deferred.isCancelled && !live.closed) {
                        val acquired = pending.deferred.getCompleted() as? AcpLocalAcquireOutcome.Acquired
                        if (acquired != null) {
                            attachmentGeneration = acquired.binding.attachmentGeneration
                            true
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                }
                if (shouldRelease) {
                    live.outgoing.enqueuePriorityControl(
                        EnvironmentControlFrame.AcpLocalRelease(
                            call = call,
                            attachmentGeneration = attachmentGeneration,
                            retireAfterUse = false,
                        ),
                    )
                }
            }
            throw cancel
        }
    }

    /** Sends a non-blocking priority release or retire-after-use notice for one local ACP call. */
    public fun releaseAcpLocal(
        live: LiveAgentSession,
        call: AcpCallIdentity,
        attachmentGeneration: Long? = null,
        retireAfterUse: Boolean = false,
    ): Boolean {
        val current = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != call.generation || call.environmentId != live.environmentId
            ) {
                return@synchronized false
            }
            true
        }
        if (!current) return false
        val removed = synchronized(stateLock) {
            val existing = live.acpLocalCalls[call.callId] ?: return@synchronized null
            if (existing.binding.call != call) return@synchronized null
            if (attachmentGeneration != null && existing.binding.attachmentGeneration != attachmentGeneration) {
                return@synchronized null
            }
            live.acpLocalCalls.remove(call.callId)
        }
        removed?.let(::closeLocalCallHandle)
        return live.outgoing.enqueuePriorityControl(
            EnvironmentControlFrame.AcpLocalRelease(call, attachmentGeneration, retireAfterUse),
        )
    }

    internal fun acceptAcpAcquireResult(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalAcquireResult,
    ) {
        val pending = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != frame.call.generation
            ) {
                return@synchronized null
            }
            val current = live.acpAcquires[frame.call.callId] ?: return@synchronized null
            if (current.ownerSession !== live || current.call != frame.call) return@synchronized null
            live.acpAcquires.remove(frame.call.callId)
            current
        }
        if (pending == null) {
            hubLogger.warn {
                "Dropping unmatched AcpLocalAcquireResult on '${live.environmentId.safeDiagnosticId()}' " +
                    "generation=${live.generation.value} callId=${frame.call.callId.safeDiagnosticId()}"
            }
            return
        }
        pending.deferred.complete(frame.outcome)
    }

    /** Registers one bound local ACP call to receive ordered event chunks without blocking the WS reader. */
    public fun registerAcpLocalCall(
        live: LiveAgentSession,
        binding: AcpCallBinding,
    ): Channel<EnvironmentControlFrame.AcpLocalEventChunk>? = synchronized(stateLock) {
        if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
            live.generation != binding.call.generation || binding.call.environmentId != live.environmentId
        ) {
            return@synchronized null
        }
        val existing = live.acpLocalCalls[binding.call.callId]
        if (existing != null) {
            return@synchronized if (existing.binding == binding) existing.events else null
        }
        LocalAcpCallHandle(live, binding).also { live.acpLocalCalls[binding.call.callId] = it }.events
    }

    /** Unregisters and settles any remaining waiters for one local ACP call. */
    public fun unregisterAcpLocalCall(
        live: LiveAgentSession,
        callId: ExecutionCallId,
        attachmentGeneration: Long,
    ) {
        val removed = synchronized(stateLock) {
            val current = live.acpLocalCalls[callId] ?: return@synchronized null
            if (current.binding.attachmentGeneration != attachmentGeneration) return@synchronized null
            live.acpLocalCalls.remove(callId)
        } ?: return
        closeLocalCallHandle(removed)
    }

    private fun closeLocalCallHandle(removed: LocalAcpCallHandle) {
        removed.events.close()
        removed.stageWaiters.forEach { (id, waiter) -> waiter.complete(AcpLocalStageOutcome.Stale(id)) }
        removed.stageWaiters.clear()
        removed.cancelWaiters.values.forEach { it.complete(AcpLocalCancelStatus.Stale) }
        removed.cancelWaiters.clear()
        removed.configWaiters.values.forEach { it.complete(AcpLocalConfigOutcome.Stale) }
        removed.configWaiters.clear()
    }

    /**
     * Forwards one ordered prompt stage chunk to Daemon.
     *
     * Registers the stage waiter on `chunkSeq == 1`, returns `null` for accepted non-final chunks,
     * and awaits Daemon's [AcpLocalStageOutcome] when [chunk.isLastChunk] is true (with bounded timeout).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    public suspend fun stageAcpPromptChunk(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        stageId: String,
        chunkSeq: Long,
        chunk: AcpRawByteChunk,
        validationTimeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
    ): AcpLocalStageOutcome? {
        require(chunkSeq > 0L) { "ACP stage chunkSeq must be positive." }
        var earlyOutcome: AcpLocalStageOutcome? = null
        var waiter: CompletableDeferred<AcpLocalStageOutcome>? = null
        synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != binding.call.generation || binding.call.environmentId != live.environmentId
            ) {
                earlyOutcome = AcpLocalStageOutcome.Stale(stageId)
                return@synchronized
            }
            val existing = live.acpLocalCalls[binding.call.callId]
            val handle = when {
                existing == null -> LocalAcpCallHandle(live, binding).also { live.acpLocalCalls[binding.call.callId] = it }
                existing.binding == binding -> existing
                else -> {
                    earlyOutcome = AcpLocalStageOutcome.Stale(stageId)
                    return@synchronized
                }
            }
            if (chunkSeq == 1L) {
                if (stageId in handle.stageWaiters) {
                    earlyOutcome = AcpLocalStageOutcome.Rejected(
                        stageId, "duplicate", "Duplicate ACP stageId '$stageId'.", retryable = false,
                    )
                    return@synchronized
                }
                waiter = CompletableDeferred<AcpLocalStageOutcome>().also { handle.stageWaiters[stageId] = it }
            } else {
                val active = handle.stageWaiters[stageId]
                if (active == null) {
                    earlyOutcome = AcpLocalStageOutcome.Stale(stageId)
                    return@synchronized
                }
                if (active.isCompleted && !active.isCancelled) {
                    handle.stageWaiters.remove(stageId, active)
                    earlyOutcome = active.getCompleted()
                    return@synchronized
                }
                waiter = active
            }
        }
        earlyOutcome?.let { return it }
        val activeWaiter = checkNotNull(waiter)
        if (boundOwner(live.environmentId) != live.owner(replicaId)) {
            synchronized(stateLock) {
                live.acpLocalCalls[binding.call.callId]?.stageWaiters?.remove(stageId, activeWaiter)
            }
            abortAcpStage(live, binding.call, binding.attachmentGeneration, stageId)
            return AcpLocalStageOutcome.Stale(stageId)
        }
        val frame = EnvironmentControlFrame.AcpLocalPromptStageChunk(
            call = binding.call,
            attachmentGeneration = binding.attachmentGeneration,
            stageId = stageId,
            chunkSeq = chunkSeq,
            chunkOffset = chunk.chunkOffset,
            totalBytes = chunk.totalBytes,
            isLastChunk = chunk.isLastChunk,
            payloadBase64 = chunk.payloadBase64,
        )
        val sent = try {
            live.outgoing.sendControl(frame)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                synchronized(stateLock) {
                    live.acpLocalCalls[binding.call.callId]?.stageWaiters?.remove(stageId, activeWaiter)
                }
                abortAcpStage(live, binding.call, binding.attachmentGeneration, stageId)
            }
            throw cancel
        }
        if (!sent) {
            synchronized(stateLock) {
                live.acpLocalCalls[binding.call.callId]?.stageWaiters?.remove(stageId, activeWaiter)
            }
            return AcpLocalStageOutcome.Stale(stageId)
        }
        if (!chunk.isLastChunk) return null
        val boundedTimeout = validationTimeoutMs.coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
        return try {
            withTimeoutOrNull(boundedTimeout) { activeWaiter.await() }
                ?: run {
                    abortAcpStage(live, binding.call, binding.attachmentGeneration, stageId)
                    AcpLocalStageOutcome.Rejected(
                        stageId, "timeout", "Timed out waiting for Daemon ACP stage validation.", retryable = true,
                    )
                }
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                abortAcpStage(live, binding.call, binding.attachmentGeneration, stageId)
            }
            throw cancel
        } finally {
            synchronized(stateLock) {
                live.acpLocalCalls[binding.call.callId]?.stageWaiters?.remove(stageId, activeWaiter)
            }
        }
    }

    /** Sends chunked prompt parts for pre-commit validation on Daemon. */
    public suspend fun stageAcpPrompt(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        stageId: String,
        payloadBytes: ByteArray,
    ): AcpLocalStageOutcome {
        val chunks = encodeAcpRawChunks(payloadBytes, MaxAcpLocalStagePayloadBytes)
        var seq = 0L
        for (chunk in chunks) {
            val outcome = stageAcpPromptChunk(live, binding, stageId, ++seq, chunk)
            if (outcome != null) return outcome
        }
        return AcpLocalStageOutcome.Stale(stageId)
    }

    /** Sends a non-blocking priority abort to free staged prompt bytes on Daemon. */
    public fun abortAcpStage(
        live: LiveAgentSession,
        call: AcpCallIdentity,
        attachmentGeneration: Long,
        stageId: String,
    ): Boolean {
        val staleWaiter = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != call.generation || call.environmentId != live.environmentId
            ) {
                return@synchronized null
            }
            live.acpLocalCalls[call.callId]?.takeIf {
                it.binding.call == call && it.binding.attachmentGeneration == attachmentGeneration
            }?.stageWaiters?.remove(stageId)
        }
        staleWaiter?.complete(AcpLocalStageOutcome.Stale(stageId))
        val current = synchronized(stateLock) {
            live.phase == SessionPhase.Live && liveSessions[live.environmentId] === live &&
                live.generation == call.generation && call.environmentId == live.environmentId
        }
        if (!current) return false
        return live.outgoing.enqueuePriorityControl(
            EnvironmentControlFrame.AcpLocalPromptStageAbort(call, attachmentGeneration, stageId),
        )
    }

    /** Sends the small post-commit authorization frame to begin `session/prompt` or native `/compact`. */
    public suspend fun authorizeAcpPrompt(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        stageId: String,
        commit: AcpPromptCommit,
        writeTimeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
        isCompact: Boolean = false,
    ): Boolean {
        if (boundOwner(live.environmentId) != live.owner(replicaId)) return false
        val valid = synchronized(stateLock) {
            val handle = live.acpLocalCalls[binding.call.callId]
            live.phase == SessionPhase.Live && liveSessions[live.environmentId] === live &&
                live.generation == binding.call.generation && handle?.binding == binding
        }
        if (!valid) return false
        return live.outgoing.sendControl(
            EnvironmentControlFrame.AcpLocalPromptAuthorize(
                AcpLocalPromptAuthorization(binding, stageId, commit, writeTimeoutMs, isCompact),
            ),
        )
    }

    /** Sends a priority cooperative cancel bypassing the normal 8-slot FIFO. */
    public suspend fun cancelAcpPrompt(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        cancelSeq: Int,
        cancelUnfencedConfirmed: Boolean,
    ): AcpLocalCancelStatus {
        val waiter = CompletableDeferred<AcpLocalCancelStatus>()
        val queued = synchronized(stateLock) {
            val handle = live.acpLocalCalls[binding.call.callId] ?: return@synchronized false
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != binding.call.generation || handle.binding != binding || cancelSeq in handle.cancelWaiters
            ) {
                return@synchronized false
            }
            handle.cancelWaiters[cancelSeq] = waiter
            val enqueued = live.outgoing.enqueuePriorityControl(
                EnvironmentControlFrame.AcpLocalPromptCancel(binding, cancelSeq, cancelUnfencedConfirmed),
            )
            if (!enqueued) {
                handle.cancelWaiters.remove(cancelSeq, waiter)
            }
            enqueued
        }
        if (!queued) return AcpLocalCancelStatus.Stale
        return try {
            withTimeoutOrNull(io.github.stream29.kodex.env.protocol.MaxAcpLocalCancelWriteMillis) { waiter.await() }
                ?: AcpLocalCancelStatus.Stale
        } finally {
            synchronized(stateLock) {
                live.acpLocalCalls[binding.call.callId]?.cancelWaiters?.remove(cancelSeq, waiter)
            }
        }
    }

    /** Sends one serialized live config option write and awaits its reply. */
    public suspend fun writeAcpConfig(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        opId: String,
        configId: String,
        value: String,
        timeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
    ): AcpLocalConfigOutcome {
        val waiter = CompletableDeferred<AcpLocalConfigOutcome>()
        val registered = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != binding.call.generation || binding.call.environmentId != live.environmentId
            ) {
                return@synchronized false
            }
            val existing = live.acpLocalCalls[binding.call.callId]
            val handle = when {
                existing == null -> LocalAcpCallHandle(live, binding).also { live.acpLocalCalls[binding.call.callId] = it }
                existing.binding == binding -> existing
                else -> return@synchronized false
            }
            if (opId in handle.configWaiters) return@synchronized false
            handle.configWaiters[opId] = waiter
            true
        }
        if (!registered) return AcpLocalConfigOutcome.Stale
        val boundedTimeout = timeoutMs.coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
        try {
            if (boundOwner(live.environmentId) != live.owner(replicaId)) return AcpLocalConfigOutcome.Disconnected
            val sent = live.outgoing.sendControl(
                EnvironmentControlFrame.AcpLocalConfigWrite(binding, opId, configId, value, boundedTimeout),
            )
            if (!sent) return AcpLocalConfigOutcome.Disconnected
            return withTimeoutOrNull(boundedTimeout) { waiter.await() }
                ?: AcpLocalConfigOutcome.Rejected(
                    "timeout", "Timed out waiting for Daemon ACP config write '$configId'.", retryable = false,
                )
        } finally {
            synchronized(stateLock) {
                live.acpLocalCalls[binding.call.callId]?.configWaiters?.remove(opId, waiter)
            }
        }
    }

    /** Queues a coalesced monotonic cumulative chunk credit return without blocking behind normal FIFO. */
    public fun sendAcpLocalEventAck(
        live: LiveAgentSession,
        call: AcpCallIdentity,
        attachmentGeneration: Long,
        ackedChunks: Long,
    ): Boolean {
        val current = synchronized(stateLock) {
            live.phase == SessionPhase.Live && liveSessions[live.environmentId] === live &&
                live.generation == call.generation && call.environmentId == live.environmentId
        }
        if (!current) return false
        return live.outgoing.enqueueAcpLocalAck(call, attachmentGeneration, ackedChunks)
    }

    /** Signals the relay cancel monitor to run a coalesced ACP lease/retire/credit check promptly. */
    public fun wakeAcpMonitor(live: LiveAgentSession) {
        live.acpMonitorWakeup.trySend(Unit)
    }

    internal fun acceptAcpStageResult(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalPromptStageResult,
    ) {
        val waiter = synchronized(stateLock) {
            val handle = currentLocalCall(live, frame.call, frame.attachmentGeneration) ?: return@synchronized null
            handle.stageWaiters.remove(frame.outcome.stageId)
        }
        waiter?.complete(frame.outcome)
    }

    internal fun acceptAcpCancelAck(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalPromptCancelAck,
    ) {
        val waiter = synchronized(stateLock) {
            val handle = currentLocalCall(live, frame.call, frame.attachmentGeneration) ?: return@synchronized null
            handle.cancelWaiters.remove(frame.cancelSeq)
        }
        waiter?.complete(frame.status)
    }

    internal fun acceptAcpConfigResult(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalConfigWriteResult,
    ) {
        val waiter = synchronized(stateLock) {
            val handle = currentLocalCall(live, frame.call, frame.attachmentGeneration) ?: return@synchronized null
            handle.configWaiters.remove(frame.opId)
        }
        waiter?.complete(frame.outcome)
    }

    internal fun acceptAcpEventChunk(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalEventChunk,
    ) {
        val handle = synchronized(stateLock) {
            currentLocalCall(live, frame.call, frame.attachmentGeneration)
        } ?: return
        val sent = handle.events.trySend(frame)
        if (sent.isFailure && !sent.isClosed) {
            handle.events.close(CancellationException("ACP local event handoff buffer overflow"))
            hubLogger.warn {
                "Closing slow or overflowing ACP local event handoff for callId=${frame.call.callId.safeDiagnosticId()} " +
                    "on '${live.environmentId.safeDiagnosticId()}' generation=${live.generation.value}"
            }
        }
    }

    private fun currentLocalCall(
        live: LiveAgentSession,
        call: AcpCallIdentity,
        attachmentGeneration: Long,
    ): LocalAcpCallHandle? {
        if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
            live.generation != call.generation
        ) {
            return null
        }
        val handle = live.acpLocalCalls[call.callId] ?: return null
        return handle.takeIf {
            it.ownerSession === live && it.binding.call == call && it.binding.attachmentGeneration == attachmentGeneration
        }
    }

    internal class DetachedSession(
        val failedHandles: List<Pair<PendingCallHandle, RemoteCallState>>,
        val relayFailures: List<Pair<String, RemoteCallState>>,
        val acpAcquires: List<PendingAcpAcquire> = emptyList(),
        val acpProbes: List<PendingAcpProbe> = emptyList(),
        val acpLocalCalls: List<LocalAcpCallHandle> = emptyList(),
    ) {
        inline fun settle(live: LiveAgentSession, observe: (PendingCallHandle, RemoteCallState, Boolean) -> Unit) {
            live.sessionJob?.cancel()
            for ((handle, state) in failedHandles) observe(handle, state, handle.deferred.complete(state))
            for (acquire in acpAcquires) acquire.deferred.complete(AcpLocalAcquireOutcome.Disconnected)
            for (probe in acpProbes) probe.deferred.complete(AcpLocalProbeOutcome.Disconnected)
            val closedCause = CancellationException("Environment disconnected.")
            for (call in acpLocalCalls) {
                call.events.close(closedCause)
                call.stageWaiters.forEach { (id, waiter) -> waiter.complete(AcpLocalStageOutcome.Stale(id)) }
                call.stageWaiters.clear()
                call.cancelWaiters.values.forEach { it.complete(AcpLocalCancelStatus.Stale) }
                call.cancelWaiters.clear()
                call.configWaiters.values.forEach { it.complete(AcpLocalConfigOutcome.Disconnected) }
                call.configWaiters.clear()
            }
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
        val detached = sessions.detach(live, disconnect, requireCurrent) ?: return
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
