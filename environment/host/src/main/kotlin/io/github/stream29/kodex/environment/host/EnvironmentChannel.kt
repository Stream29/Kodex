@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.StdioMcpDispatchAdmission
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.acp.contract.AcpWriteKind
import io.github.stream29.kodex.acp.contract.AcpWriteStep
import io.github.stream29.kodex.acp.contract.acpCompactWriteStepSha256
import io.github.stream29.kodex.acp.contract.acpConfigWriteStepSha256
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpCallObservation
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireMode
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalCancelStatus
import io.github.stream29.kodex.env.protocol.AcpLocalConfigOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalPromptAuthorization
import io.github.stream29.kodex.env.protocol.AcpLocalStageOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalTarget
import io.github.stream29.kodex.env.protocol.AcpPromptAdmission
import io.github.stream29.kodex.env.protocol.AcpRawByteChunk
import io.github.stream29.kodex.env.protocol.MaxAcpLocalCancelWriteMillis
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
import java.security.MessageDigest
import java.util.HexFormat
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val hubLogger = KotlinLogging.logger {}

internal const val DbHeartbeatPersistMinIntervalMillis: Long = 30_000L
internal const val SessionCleanupTimeoutMillis = 2_000L
private const val InFlightHandshakeDrainTimeoutMillis = 5_000L
private const val MaxRetainedWsCallLedgers = 256
private const val MaxRetainedWsConfigResults = 32

private fun sha256Hex(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/**
 * Formal CAS admission hook invoked on the WS owner replica right before the single-writer
 * boundary enqueues one mutating ACP frame. No bare cross-process permit may bypass this gate (§7).
 */
public fun interface AcpFormalWriteAdmission {
    public suspend fun admitWrite(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        step: AcpWriteStep,
        remainingTimeoutMs: Long,
    ): Boolean
}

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
    private val acpCallLedgers: IdentityHashMap<LiveAgentSession, LinkedHashMap<ExecutionCallId, AcpWsCallLedger>> = IdentityHashMap()
    internal val sessions = SessionRegistry(stateLock, onStdioConnected, onStdioDisconnected, ::clearAcpCallLedgersLocked)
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
        private val onDetachLocked: (LiveAgentSession) -> Unit = {},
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
            onDetachLocked(live)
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
        val preparation = buildWsAcpPreparation(target, mode)
        val frame = EnvironmentControlFrame.AcpLocalAcquire(target, mode)
        val frameBytes = estimateControlFrameBytes(frame)
        var registered: PendingAcpAcquire? = null
        while (registered == null) {
            val precheck = synchronized(stateLock) {
                when {
                    live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                        live.generation != call.generation || call.environmentId != live.environmentId ->
                        AcpLocalAcquireOutcome.Disconnected
                    call.callId in live.acpAcquires || acpCallLedgers[live]?.containsKey(call.callId) == true ->
                        AcpLocalAcquireOutcome.Stale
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
                    call.callId in live.acpAcquires || acpCallLedgers[live]?.containsKey(call.callId) == true ->
                        AcpLocalAcquireOutcome.Stale
                    else -> when (live.outgoing.tryEnqueueControl(frame, frameBytes)) {
                        ControlEnqueueResult.Enqueued -> {
                            val admission = AcpPromptAdmission(call, preparation).apply {
                                check(recordFirstAdmission(call, preparation) == AcpCallObservation.Recorded)
                            }
                            val ledgers = acpCallLedgers.getOrPut(live) { linkedMapOf() }
                            pruneSealedAcpCallLedgersLocked(live, ledgers)
                            ledgers[call.callId] = AcpWsCallLedger(call, admission)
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
                    sealAcpCallLedgerLocked(live, call, attachmentGeneration = null)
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
        val (current, removed) = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != call.generation || call.environmentId != live.environmentId
            ) {
                return@synchronized false to null
            }
            sealAcpCallLedgerLocked(live, call, attachmentGeneration)
            val existing = live.acpLocalCalls[call.callId]
            val toClose = if (existing != null && existing.binding.call == call &&
                (attachmentGeneration == null || existing.binding.attachmentGeneration == attachmentGeneration)
            ) {
                live.acpLocalCalls.remove(call.callId)
            } else {
                null
            }
            true to toClose
        }
        if (!current) return false
        live.outgoing.removeUnsentAcpCallFrames(call.callId)
        removed?.let(::closeLocalCallHandle)
        return live.outgoing.enqueuePriorityControl(
            EnvironmentControlFrame.AcpLocalRelease(call, attachmentGeneration, retireAfterUse),
        )
    }

    internal fun acceptAcpAcquireResult(
        live: LiveAgentSession,
        frame: EnvironmentControlFrame.AcpLocalAcquireResult,
    ) {
        val (pending, resolvedOutcome) = synchronized(stateLock) {
            if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
                live.generation != frame.call.generation
            ) {
                return@synchronized null
            }
            val current = live.acpAcquires[frame.call.callId] ?: return@synchronized null
            if (current.ownerSession !== live || current.call != frame.call) return@synchronized null
            live.acpAcquires.remove(frame.call.callId)
            val ledger = acpCallLedgers[live]?.get(frame.call.callId)?.takeIf { it.call == frame.call }
            val resolved = when (val raw = frame.outcome) {
                is AcpLocalAcquireOutcome.Acquired -> {
                    val attached = ledger != null &&
                        raw.binding.call == frame.call &&
                        ledger.admission.recordAttachment(raw.binding) == AcpCallObservation.Recorded
                    if (attached) {
                        ledger.nativeCompact = raw.nativeCompact
                        raw
                    } else {
                        ledger?.admission?.seal(frame.call)
                        AcpLocalAcquireOutcome.Stale
                    }
                }
                else -> {
                    ledger?.admission?.seal(frame.call)
                    raw
                }
            }
            current to resolved
        } ?: run {
            hubLogger.warn {
                "Dropping unmatched AcpLocalAcquireResult on '${live.environmentId.safeDiagnosticId()}' " +
                    "generation=${live.generation.value} callId=${frame.call.callId.safeDiagnosticId()}"
            }
            return
        }
        pending.deferred.complete(resolvedOutcome)
    }

    /** Registers one bound local ACP call to receive ordered event chunks without blocking the WS reader. */
    public fun registerAcpLocalCall(
        live: LiveAgentSession,
        binding: AcpCallBinding,
    ): Channel<EnvironmentControlFrame.AcpLocalEventChunk>? = synchronized(stateLock) {
        if (currentBoundLedgerLocked(live, binding) == null) return@synchronized null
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
            val ledger = currentBoundLedgerLocked(live, binding)
            if (ledger == null || ledger.promptAuthorized || nextWriteStepIndexOrNull(ledger.admission) == null) {
                earlyOutcome = AcpLocalStageOutcome.Stale(stageId)
                return@synchronized
            }
            if (binding.call.pin.compactCommandId != null) {
                earlyOutcome = AcpLocalStageOutcome.Rejected(
                    stageId, "purpose_mismatch", "Native /compact call must not stage prompt parts.", retryable = false,
                )
                return@synchronized
            }
            if (ledger.activeConfigOpId != null) {
                earlyOutcome = AcpLocalStageOutcome.Rejected(
                    stageId, "config_in_flight", "Cannot stage ACP prompt while a config write is in flight.", retryable = false,
                )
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
                if (ledger.stagedPrompt?.first != stageId) ledger.stagedPrompt = null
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
            acpCallLedgers[live]?.get(call.callId)?.takeIf {
                it.call == call && it.admission.binding?.attachmentGeneration == attachmentGeneration &&
                    it.stagedPrompt?.first == stageId
            }?.let { it.stagedPrompt = null }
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

    /**
     * Serialized WS last-write boundary for one `session/prompt` or native `/compact` authorization (§7).
     * Binds current connection, attachment, call pin, purpose, step, confirmed stage/compact content,
     * formal CAS admission, and strictly shrinking remaining deadline; consumes the step at most once.
     */
    public suspend fun authorizeAcpPrompt(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        stageId: String,
        step: AcpWriteStep,
        writeTimeoutMs: Long,
        formalAdmission: AcpFormalWriteAdmission,
    ): Boolean {
        if (stageId.isBlank() || step.kind == AcpWriteKind.Configure || !step.matchesPurpose(binding.call.pin)) {
            return false
        }
        if (writeTimeoutMs <= 0L) return false
        val boundedTimeoutMs = minOf(writeTimeoutMs, MaxAcpLocalOperationTimeoutMillis)
        val deadline = timeSource.markNow() + boundedTimeoutMs.milliseconds
        val ledger = synchronized(stateLock) {
            val bound = currentBoundLedgerLocked(live, binding) ?: return@synchronized null
            if (!canAuthorizePromptLocked(live, bound, binding, stageId, step)) return@synchronized null
            bound
        } ?: return false
        val frameBytes = estimateControlFrameBytes(
            EnvironmentControlFrame.AcpLocalPromptAuthorize(
                AcpLocalPromptAuthorization(binding, stageId, step, boundedTimeoutMs),
            ),
        )
        return ledger.writeMutex.withLock {
            var formalAdmitted = false
            var enqueued = false
            try {
                while (!enqueued) {
                    currentCoroutineContext().ensureActive()
                    val waitMs = remainingMillis(deadline)
                    if (waitMs <= 0L) return@withLock false
                    if (withTimeoutOrNull(waitMs) { live.outgoing.awaitControlCapacity(frameBytes) } != true) {
                        return@withLock false
                    }
                    val ownerWaitMs = remainingMillis(deadline)
                    if (ownerWaitMs <= 0L) return@withLock false
                    if (withTimeoutOrNull(ownerWaitMs) { boundOwner(live.environmentId) == live.owner(replicaId) } != true) {
                        return@withLock false
                    }
                    val preValid = synchronized(stateLock) {
                        canAuthorizePromptLocked(live, ledger, binding, stageId, step)
                    }
                    if (!preValid) return@withLock false
                    if (!formalAdmitted) {
                        val admitMs = remainingMillis(deadline)
                        if (admitMs <= 0L) return@withLock false
                        if (!formalAdmission.admitWrite(live, binding, step, admitMs)) return@withLock false
                        formalAdmitted = true
                    }
                    val sendRemainingMs = remainingMillis(deadline)
                    if (sendRemainingMs <= 0L) return@withLock false
                    val frame = EnvironmentControlFrame.AcpLocalPromptAuthorize(
                        AcpLocalPromptAuthorization(binding, stageId, step, sendRemainingMs),
                    )
                    val enqueueResult = synchronized(stateLock) {
                        if (!canAuthorizePromptLocked(live, ledger, binding, stageId, step)) {
                            ledger.admission.seal(binding.call)
                            return@synchronized ControlEnqueueResult.Closed
                        }
                        when (val result = live.outgoing.tryEnqueueControl(frame, frameBytes)) {
                            ControlEnqueueResult.Enqueued -> {
                                check(ledger.admission.takeStep(binding, step) == AcpCallObservation.Recorded)
                                ledger.promptAuthorized = true
                                ledger.stagedPrompt = null
                                enqueued = true
                                ControlEnqueueResult.Enqueued
                            }
                            ControlEnqueueResult.Closed -> {
                                ledger.admission.seal(binding.call)
                                ControlEnqueueResult.Closed
                            }
                            ControlEnqueueResult.NeedSpace -> ControlEnqueueResult.NeedSpace
                        }
                    }
                    when (enqueueResult) {
                        ControlEnqueueResult.Enqueued -> Unit
                        ControlEnqueueResult.Closed -> return@withLock false
                        ControlEnqueueResult.NeedSpace -> continue
                    }
                }
                true
            } finally {
                if (formalAdmitted && !enqueued) {
                    synchronized(stateLock) { ledger.admission.seal(binding.call) }
                }
            }
        }
    }

    /** Sends a priority cooperative cancel bypassing the normal 8-slot FIFO. */
    public suspend fun cancelAcpPrompt(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        cancelSeq: Int,
        cancelUnfencedConfirmed: Boolean,
    ): AcpLocalCancelStatus {
        if (cancelSeq < 1) return AcpLocalCancelStatus.Stale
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
            withTimeoutOrNull(MaxAcpLocalCancelWriteMillis) { waiter.await() }
                ?: AcpLocalCancelStatus.Stale
        } finally {
            synchronized(stateLock) {
                live.acpLocalCalls[binding.call.callId]?.cancelWaiters?.remove(cancelSeq, waiter)
            }
        }
    }

    /**
     * Serialized WS last-write boundary for one `session/set_config_option` mutation (§7).
     * Verifies exact content digest, purpose, step order, formal CAS admission, and strictly
     * shrinking remaining deadline; consumes each step at most once and never resends on lost reply.
     */
    public suspend fun writeAcpConfig(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        opId: String,
        configId: String,
        value: String,
        step: AcpWriteStep,
        timeoutMs: Long,
        formalAdmission: AcpFormalWriteAdmission,
    ): AcpLocalConfigOutcome {
        if (opId.isBlank() || configId.isBlank() || step.kind != AcpWriteKind.Configure ||
            !step.matchesPurpose(binding.call.pin)
        ) {
            return AcpLocalConfigOutcome.Rejected("invalid_step", "ACP config write step or target is invalid.", retryable = false)
        }
        if (step.contentSha256 != acpConfigWriteStepSha256(binding.externalSessionId, configId, value)) {
            return AcpLocalConfigOutcome.Rejected("digest_mismatch", "ACP config write digest does not match step.", retryable = false)
        }
        if (timeoutMs <= 0L) {
            return AcpLocalConfigOutcome.Rejected("timeout", "ACP config write deadline expired before send.", retryable = false)
        }
        val boundedTimeoutMs = minOf(timeoutMs, MaxAcpLocalOperationTimeoutMillis)
        val deadline = timeSource.markNow() + boundedTimeoutMs.milliseconds
        val ledger = synchronized(stateLock) {
            val bound = currentBoundLedgerLocked(live, binding) ?: return@synchronized null
            if (bound.promptAuthorized) return@synchronized null
            bound
        } ?: return AcpLocalConfigOutcome.Stale
        val busyOtherOp = synchronized(stateLock) {
            ledger.activeConfigOpId != null && ledger.activeConfigOpId != opId
        }
        if (busyOtherOp) {
            return AcpLocalConfigOutcome.Rejected("busy", "Another ACP config write is active on this attachment.", retryable = false)
        }
        val frameBytes = estimateControlFrameBytes(
            EnvironmentControlFrame.AcpLocalConfigWrite(binding, opId, configId, value, step, boundedTimeoutMs),
        )
        val waiter = CompletableDeferred<AcpLocalConfigOutcome>()
        return ledger.writeMutex.withLock {
            var formalAdmitted = false
            var enqueued = false
            try {
                while (!enqueued) {
                    currentCoroutineContext().ensureActive()
                    val early = synchronized(stateLock) {
                        checkConfigWritePreconditionsLocked(live, ledger, binding, opId, configId, value, step)
                    }
                    if (early != null) return@withLock early
                    val waitMs = remainingMillis(deadline)
                    if (waitMs <= 0L) {
                        return@withLock AcpLocalConfigOutcome.Rejected("timeout", "ACP config write deadline expired before send.", retryable = false)
                    }
                    when (withTimeoutOrNull(waitMs) { live.outgoing.awaitControlCapacity(frameBytes) }) {
                        true -> Unit
                        false -> return@withLock AcpLocalConfigOutcome.Disconnected
                        null -> return@withLock AcpLocalConfigOutcome.Rejected("timeout", "ACP config write deadline expired awaiting capacity.", retryable = false)
                    }
                    val ownerWaitMs = remainingMillis(deadline)
                    if (ownerWaitMs <= 0L) {
                        return@withLock AcpLocalConfigOutcome.Rejected("timeout", "ACP config write deadline expired before ownership check.", retryable = false)
                    }
                    when (withTimeoutOrNull(ownerWaitMs) { boundOwner(live.environmentId) == live.owner(replicaId) }) {
                        true -> Unit
                        false -> return@withLock AcpLocalConfigOutcome.Disconnected
                        null -> return@withLock AcpLocalConfigOutcome.Rejected("timeout", "ACP config write deadline expired during ownership check.", retryable = false)
                    }
                    val preAdmission = synchronized(stateLock) {
                        checkConfigWritePreconditionsLocked(live, ledger, binding, opId, configId, value, step)
                    }
                    if (preAdmission != null) return@withLock preAdmission
                    if (!formalAdmitted) {
                        val admitMs = remainingMillis(deadline)
                        if (admitMs <= 0L) {
                            return@withLock AcpLocalConfigOutcome.Rejected("timeout", "ACP config write deadline expired before formal admission.", retryable = false)
                        }
                        if (!formalAdmission.admitWrite(live, binding, step, admitMs)) return@withLock AcpLocalConfigOutcome.Stale
                        formalAdmitted = true
                    }
                    val sendRemainingMs = remainingMillis(deadline)
                    if (sendRemainingMs <= 0L) {
                        return@withLock AcpLocalConfigOutcome.Rejected("timeout", "ACP config write deadline expired before WS enqueue.", retryable = false)
                    }
                    val frame = EnvironmentControlFrame.AcpLocalConfigWrite(binding, opId, configId, value, step, sendRemainingMs)
                    val outcomeOrRetry: AcpLocalConfigOutcome? = synchronized(stateLock) {
                        val rechecked = checkConfigWritePreconditionsLocked(live, ledger, binding, opId, configId, value, step)
                        if (rechecked != null) {
                            ledger.admission.seal(binding.call)
                            return@synchronized rechecked
                        }
                        val existing = live.acpLocalCalls[binding.call.callId]
                        val handle = when {
                            existing == null -> LocalAcpCallHandle(live, binding).also { live.acpLocalCalls[binding.call.callId] = it }
                            existing.binding == binding -> existing
                            else -> {
                                ledger.admission.seal(binding.call)
                                return@synchronized AcpLocalConfigOutcome.Stale
                            }
                        }
                        if (opId in handle.configWaiters) {
                            ledger.admission.seal(binding.call)
                            return@synchronized AcpLocalConfigOutcome.Stale
                        }
                        when (live.outgoing.tryEnqueueControl(frame, frameBytes)) {
                            ControlEnqueueResult.Enqueued -> {
                                check(ledger.admission.takeStep(binding, step) == AcpCallObservation.Recorded)
                                ledger.stagedPrompt = null
                                ledger.activeConfigOpId = opId
                                handle.configWaiters[opId] = waiter
                                enqueued = true
                                null
                            }
                            ControlEnqueueResult.Closed -> {
                                ledger.admission.seal(binding.call)
                                AcpLocalConfigOutcome.Disconnected
                            }
                            ControlEnqueueResult.NeedSpace -> null
                        }
                    }
                    if (outcomeOrRetry != null) return@withLock outcomeOrRetry
                }
                val awaitMs = remainingMillis(deadline)
                val reply = if (awaitMs > 0L) withTimeoutOrNull(awaitMs) { waiter.await() } else null
                if (reply == null) {
                    synchronized(stateLock) { ledger.admission.seal(binding.call) }
                    return@withLock AcpLocalConfigOutcome.Rejected(
                        "timeout", "Timed out waiting for Daemon ACP config write '$configId'.", retryable = false,
                    )
                }
                synchronized(stateLock) {
                    if (reply is AcpLocalConfigOutcome.Disconnected) {
                        ledger.admission.seal(binding.call)
                    } else {
                        val settled = SettledWsConfigWrite(binding, configId, value, step, reply)
                        putBoundedWsConfig(ledger.settledConfigOps, opId, settled)
                        putBoundedWsConfig(ledger.settledConfigByStep, step, settled)
                    }
                }
                reply
            } finally {
                synchronized(stateLock) {
                    if (formalAdmitted && !enqueued) ledger.admission.seal(binding.call)
                    if (ledger.activeConfigOpId == opId) ledger.activeConfigOpId = null
                    live.acpLocalCalls[binding.call.callId]?.configWaiters?.remove(opId, waiter)
                }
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
        val resolvedPair = synchronized(stateLock) {
            val handle = currentLocalCall(live, frame.call, frame.attachmentGeneration) ?: return@synchronized null
            val pending = handle.stageWaiters.remove(frame.outcome.stageId) ?: return@synchronized null
            val resolved = when (val raw = frame.outcome) {
                is AcpLocalStageOutcome.Staged -> {
                    val ledger = currentBoundLedgerLocked(live, handle.binding)
                    val valid = ledger != null &&
                        !ledger.promptAuthorized &&
                        ledger.activeConfigOpId == null &&
                        raw.step.kind == AcpWriteKind.Prompt &&
                        raw.step.matchesPurpose(handle.binding.call.pin) &&
                        nextWriteStepIndexOrNull(ledger.admission) == raw.step.index
                    if (valid) {
                        ledger.stagedPrompt = raw.stageId to raw.step
                        raw
                    } else {
                        AcpLocalStageOutcome.Stale(raw.stageId)
                    }
                }
                else -> raw
            }
            pending to resolved
        } ?: return
        resolvedPair.first.complete(resolvedPair.second)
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

    private data class WsAcpPreparation(
        val command: String,
        val args: List<String>,
        val systemPromptAppend: String?,
        val isReuse: Boolean,
        val externalSessionId: String?,
        val reuseAttachmentGeneration: Long?,
        val newSessionHistorySha256: String?,
    )

    private data class SettledWsConfigWrite(
        val binding: AcpCallBinding,
        val configId: String,
        val value: String,
        val step: AcpWriteStep,
        val outcome: AcpLocalConfigOutcome,
    ) {
        fun matches(binding: AcpCallBinding, configId: String, value: String, step: AcpWriteStep): Boolean =
            this.binding == binding && this.configId == configId && this.value == value && this.step == step
    }

    private class AcpWsCallLedger(
        val call: AcpCallIdentity,
        val admission: AcpPromptAdmission<WsAcpPreparation>,
    ) {
        val writeMutex: Mutex = Mutex()
        var nativeCompact: Boolean = false
        var promptAuthorized: Boolean = false
        var activeConfigOpId: String? = null
        var stagedPrompt: Pair<String, AcpWriteStep>? = null
        val settledConfigOps: LinkedHashMap<String, SettledWsConfigWrite> = linkedMapOf()
        val settledConfigByStep: LinkedHashMap<AcpWriteStep, SettledWsConfigWrite> = linkedMapOf()
    }

    private fun buildWsAcpPreparation(target: AcpLocalTarget, mode: AcpLocalAcquireMode): WsAcpPreparation =
        when (mode) {
            is AcpLocalAcquireMode.Reuse -> WsAcpPreparation(
                command = target.command,
                args = target.args.toList(),
                systemPromptAppend = target.systemPromptAppend,
                isReuse = true,
                externalSessionId = mode.externalSessionId,
                reuseAttachmentGeneration = mode.attachmentGeneration,
                newSessionHistorySha256 = null,
            )
            is AcpLocalAcquireMode.Open -> WsAcpPreparation(
                command = target.command,
                args = target.args.toList(),
                systemPromptAppend = target.systemPromptAppend,
                isReuse = false,
                externalSessionId = mode.externalSessionId,
                reuseAttachmentGeneration = null,
                newSessionHistorySha256 = mode.newSessionHistory?.let { sha256Hex(it.encodeToByteArray()) },
            )
        }

    private fun clearAcpCallLedgersLocked(live: LiveAgentSession) {
        val removed = acpCallLedgers.remove(live) ?: return
        for (ledger in removed.values) {
            ledger.admission.seal(ledger.call)
            ledger.stagedPrompt = null
            ledger.settledConfigOps.clear()
            ledger.settledConfigByStep.clear()
        }
    }

    private fun pruneSealedAcpCallLedgersLocked(
        live: LiveAgentSession,
        ledgers: LinkedHashMap<ExecutionCallId, AcpWsCallLedger>,
    ) {
        if (ledgers.size < MaxRetainedWsCallLedgers) return
        val iterator = ledgers.entries.iterator()
        while (iterator.hasNext() && ledgers.size >= MaxRetainedWsCallLedgers) {
            val (callId, ledger) = iterator.next()
            if (ledger.admission.isSealed &&
                ledger.activeConfigOpId == null &&
                callId !in live.acpAcquires &&
                callId !in live.acpLocalCalls
            ) {
                iterator.remove()
            }
        }
    }

    private fun sealAcpCallLedgerLocked(live: LiveAgentSession, call: AcpCallIdentity, attachmentGeneration: Long?) {
        val ledger = acpCallLedgers[live]?.get(call.callId) ?: return
        if (ledger.call != call) return
        val boundGen = ledger.admission.binding?.attachmentGeneration
        if (attachmentGeneration != null && boundGen != null && boundGen != attachmentGeneration) return
        ledger.admission.seal(call)
        ledger.stagedPrompt = null
        ledger.settledConfigOps.clear()
        ledger.settledConfigByStep.clear()
    }

    private fun currentBoundLedgerLocked(live: LiveAgentSession, binding: AcpCallBinding): AcpWsCallLedger? {
        if (live.phase != SessionPhase.Live || liveSessions[live.environmentId] !== live ||
            live.generation != binding.call.generation || binding.call.environmentId != live.environmentId
        ) {
            return null
        }
        val ledger = acpCallLedgers[live]?.get(binding.call.callId) ?: return null
        return ledger.takeIf { !it.admission.isSealed && it.call == binding.call && it.admission.binding == binding }
    }

    private fun nextWriteStepIndexOrNull(admission: AcpPromptAdmission<WsAcpPreparation>): Long? {
        if (admission.isSealed || admission.binding == null) return null
        val previous = admission.lastTaken ?: return 0L
        if (previous.kind != AcpWriteKind.Configure || previous.index == Long.MAX_VALUE) return null
        return previous.index + 1L
    }

    private fun remainingMillis(deadline: ComparableTimeMark): Long = (-deadline.elapsedNow()).inWholeMilliseconds

    private fun canAuthorizePromptLocked(
        live: LiveAgentSession,
        ledger: AcpWsCallLedger,
        binding: AcpCallBinding,
        stageId: String,
        step: AcpWriteStep,
    ): Boolean {
        if (currentBoundLedgerLocked(live, binding) !== ledger) return false
        if (live.acpLocalCalls[binding.call.callId]?.binding != binding) return false
        if (ledger.promptAuthorized || ledger.activeConfigOpId != null) return false
        if (!step.matchesPurpose(binding.call.pin) || nextWriteStepIndexOrNull(ledger.admission) != step.index) return false
        return when (step.kind) {
            AcpWriteKind.Prompt -> ledger.stagedPrompt == (stageId to step)
            AcpWriteKind.Compact -> ledger.nativeCompact && step.contentSha256 == acpCompactWriteStepSha256(binding.externalSessionId)
            AcpWriteKind.Configure -> false
        }
    }

    private fun checkConfigWritePreconditionsLocked(
        live: LiveAgentSession,
        ledger: AcpWsCallLedger,
        binding: AcpCallBinding,
        opId: String,
        configId: String,
        value: String,
        step: AcpWriteStep,
    ): AcpLocalConfigOutcome? {
        if (currentBoundLedgerLocked(live, binding) !== ledger || ledger.promptAuthorized) {
            return AcpLocalConfigOutcome.Stale
        }
        ledger.settledConfigOps[opId]?.let { cached ->
            return if (cached.matches(binding, configId, value, step)) cached.outcome else {
                AcpLocalConfigOutcome.Rejected("conflict", "Conflicting ACP config write for opId.", retryable = false)
            }
        }
        ledger.settledConfigByStep[step]?.let { cached ->
            return if (cached.matches(binding, configId, value, step)) cached.outcome else {
                AcpLocalConfigOutcome.Rejected("conflict", "Conflicting ACP config write for step.", retryable = false)
            }
        }
        if (ledger.activeConfigOpId != null) {
            return AcpLocalConfigOutcome.Rejected("busy", "Another ACP config write is active on this attachment.", retryable = false)
        }
        val lastTaken = ledger.admission.lastTaken
        if (lastTaken != null && step.index == lastTaken.index) {
            return if (lastTaken == step) {
                AcpLocalConfigOutcome.Stale
            } else {
                AcpLocalConfigOutcome.Rejected("conflict", "Conflicting ACP config write for consumed step.", retryable = false)
            }
        }
        val expectedNext = nextWriteStepIndexOrNull(ledger.admission)
        if (expectedNext == null || step.index < expectedNext) return AcpLocalConfigOutcome.Stale
        if (step.index != expectedNext) {
            return AcpLocalConfigOutcome.Rejected(
                "out_of_order", "ACP config write step ${step.index} does not match expected step $expectedNext.", retryable = false,
            )
        }
        return null
    }

    private fun <K> putBoundedWsConfig(map: LinkedHashMap<K, SettledWsConfigWrite>, key: K, value: SettledWsConfigWrite) {
        while (map.size >= MaxRetainedWsConfigResults) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
        map[key] = value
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
