@file:OptIn(kotlin.time.ExperimentalTime::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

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
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentControlProtocolVersion
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.createBuiltInLocalEnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.validateAgentHandshake
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private val hubLogger = KotlinLogging.logger {}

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

private const val HandshakeTimeoutMillis: Long = 10_000L
private const val OutgoingChannelCapacity: Int = 256
private const val CloseHandshakeTimeoutMillis: Long = 500L
private const val CancelFrameSendTimeoutMillis: Long = 500L
private const val DbHeartbeatPersistMinIntervalMillis: Long = 500L

private class LiveAgentSession(
    val environmentId: EnvironmentId,
    val generation: ConnectionGeneration,
    val capabilities: EnvironmentCapabilities,
    val wsSession: DefaultWebSocketServerSession,
    val outgoing: Channel<EnvironmentControlFrame> = Channel(capacity = OutgoingChannelCapacity),
    @Volatile var lastActivityEpochMillis: Long,
    @Volatile var sessionJob: Job? = null,
    @Volatile var closed: Boolean = false,
)

private class PendingCallHandle(
    val callId: ExecutionCallId,
    val environmentId: EnvironmentId,
    val generation: ConnectionGeneration,
    val deferred: CompletableDeferred<RemoteCallState> = CompletableDeferred(),
    val chunkChannel: Channel<EnvironmentControlFrame.CallChunk>?,
)

private data class DispatchedCallRegistration(
    val immediateState: RemoteCallState,
    val liveSession: LiveAgentSession?,
    val handle: PendingCallHandle?,
)

public actual class EnvironmentConnectionHub actual constructor(
    private val tokenStore: PostgresDeviceTokenStore,
    private val config: EnvironmentHubConfig,
    private val backendUrlProvider: () -> String,
    private val clock: Clock,
    private val onTerminalExited: (suspend (EnvironmentTerminalExitedEvent) -> Unit)?,
) {
    private val stateLock: Any = Any()
    private val tracker: EnvironmentCallTracker = EnvironmentCallTracker()
    private val liveSessions: MutableMap<EnvironmentId, LiveAgentSession> = mutableMapOf()
    private val pendingCalls: MutableMap<ExecutionCallId, PendingCallHandle> = mutableMapOf()
    private val localEnvironmentDescriptor: EnvironmentDescriptor = buildHostLocalEnvironmentDescriptor()

    public actual val backendInstanceId: BackendInstanceId = tokenStore.getBackendInstanceId()

    private val _environments: MutableStateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(emptyList())
    public actual val environments: StateFlow<List<EnvironmentDescriptor>> = _environments.asStateFlow()

    private val _terminalExitedEvents: MutableSharedFlow<EnvironmentTerminalExitedEvent> = MutableSharedFlow(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    public actual val terminalExitedEvents: SharedFlow<EnvironmentTerminalExitedEvent> =
        _terminalExitedEvents.asSharedFlow()

    init {
        refreshEnvironments()
    }

    public actual fun listEnvironments(): List<EnvironmentDescriptor> = _environments.value

    public actual fun refreshEnvironments(): List<EnvironmentDescriptor> {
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

    public actual fun activeGeneration(environmentId: EnvironmentId): ConnectionGeneration? =
        synchronized(stateLock) { tracker.activeGeneration(environmentId) }

    public actual fun callState(callId: ExecutionCallId): RemoteCallState? =
        synchronized(stateLock) { tracker.callState(callId) }

    public actual suspend fun dispatchCall(
        environmentId: EnvironmentId,
        operation: EnvironmentOperation,
        agentId: AgentId?,
        callId: ExecutionCallId?,
        onChunk: RemoteCallChunkListener?,
        invocationId: String?,
    ): RemoteCallState {
        val effectiveCallId = callId ?: ExecutionCallId("call_${UUID.randomUUID()}")
        val registration = synchronized(stateLock) {
            val state = tracker.beginCall(effectiveCallId, environmentId, operation)
            if (state !is RemoteCallState.Dispatched) {
                DispatchedCallRegistration(immediateState = state, liveSession = null, handle = null)
            } else {
                val live = liveSessions[environmentId]?.takeIf { it.generation == state.generation && !it.closed }
                if (live == null) {
                    val reason = DisconnectReason.SocketClosed
                    val terminated = tracker.detachConnection(
                        environmentId = environmentId,
                        generation = state.generation,
                        reason = reason,
                        message = disconnectedUnknownOutcomeMessage(environmentId, state.generation, reason),
                    )
                    val failed = terminated[effectiveCallId] ?: RemoteCallState.FailedDisconnectedUnknownOutcome(
                        generation = state.generation,
                        reason = reason,
                        message = disconnectedUnknownOutcomeMessage(environmentId, state.generation, reason),
                    )
                    DispatchedCallRegistration(immediateState = failed, liveSession = null, handle = null)
                } else {
                    val handle = PendingCallHandle(
                        callId = effectiveCallId,
                        environmentId = environmentId,
                        generation = state.generation,
                        chunkChannel = if (onChunk != null) Channel(capacity = Channel.UNLIMITED) else null,
                    )
                    pendingCalls[effectiveCallId] = handle
                    DispatchedCallRegistration(immediateState = state, liveSession = live, handle = handle)
                }
            }
        }

        val live = registration.liveSession ?: return registration.immediateState
        val handle = registration.handle ?: return registration.immediateState

        val injectedEnv = if (operation is EnvironmentOperation.ExecCommand && agentId != null) {
            val issuedCliToken = withContext(Dispatchers.IO) {
                tokenStore.issueShortLivedAgentCliToken(
                    agentId = agentId,
                    environmentId = environmentId,
                    ttl = config.agentCliTokenTtlSeconds.seconds,
                )
            }
            buildMap {
                val backendUrl = backendUrlProvider().trim()
                if (backendUrl.isNotEmpty()) {
                    put("KODEX_BACKEND_URL", backendUrl)
                }
                put("KODEX_BACKEND_ID", backendInstanceId.value)
                put("KODEX_AGENT_ID", agentId.value.toString())
                if (!invocationId.isNullOrBlank()) {
                    put("KODEX_INVOCATION_ID", invocationId)
                }
                put("KODEX_BACKEND_TOKEN", issuedCliToken.plaintextToken)
            }
        } else {
            emptyMap()
        }

        val dispatchFrame = EnvironmentControlFrame.DispatchCall(
            callId = effectiveCallId,
            generation = handle.generation,
            agentId = agentId,
            operation = operation,
            injectedEnv = injectedEnv,
        )

        return coroutineScope {
            val chunkJob = if (onChunk != null && handle.chunkChannel != null) {
                launch {
                    for (chunk in handle.chunkChannel) {
                        onChunk.onChunk(chunk)
                    }
                }
            } else {
                null
            }
            try {
                val sent = try {
                    live.outgoing.send(dispatchFrame)
                    true
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    false
                }
                if (!sent) {
                    detachSession(live, DisconnectReason.SocketClosed)
                }
                val terminal = handle.deferred.await()
                chunkJob?.join()
                terminal
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    val cancelTarget = synchronized(stateLock) {
                        pendingCalls.remove(effectiveCallId)
                        val cancelGen = tracker.onCancelRequested(effectiveCallId)
                        val targetLive = cancelGen?.let { gen ->
                            liveSessions[environmentId]?.takeIf { it.generation == gen && !it.closed }
                        }
                        cancelGen to targetLive
                    }
                    handle.chunkChannel?.close()
                    chunkJob?.cancel()
                    val (cancelGen, targetLive) = cancelTarget
                    if (cancelGen != null && targetLive != null) {
                        val cancelFrame = EnvironmentControlFrame.CancelCall(
                            callId = effectiveCallId,
                            generation = cancelGen,
                            reason = cancel.message ?: "Cancelled by backend",
                        )
                        runCatching {
                            withTimeoutOrNull(CancelFrameSendTimeoutMillis) {
                                targetLive.outgoing.send(cancelFrame)
                            }
                        }
                    }
                }
                throw cancel
            }
        }
    }

    public actual suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        if (environmentId == BuiltInLocalEnvironmentId || environmentId.value.trim() == BuiltInLocalEnvironmentIdValue) {
            return false
        }
        val revokedInDb = withContext(Dispatchers.IO) {
            tokenStore.revokeEnvironment(environmentId)
        }
        val active = synchronized(stateLock) { liveSessions[environmentId] }
        if (active != null) {
            detachSession(active, DisconnectReason.EnvironmentRevoked)
        }
        withContext(Dispatchers.IO) { refreshEnvironments() }
        return revokedInDb || active != null
    }

    public actual suspend fun closeAll() {
        val snapshot = synchronized(stateLock) { liveSessions.values.toList() }
        for (live in snapshot) {
            detachSession(live, DisconnectReason.SocketClosed)
        }
        withContext(Dispatchers.IO) { refreshEnvironments() }
    }

    internal suspend fun handleAgentWebSocket(
        session: DefaultWebSocketServerSession,
        tokenContext: AuthenticatedTokenContext,
    ) {
        val firstFrame = withTimeoutOrNull(HandshakeTimeoutMillis) {
            session.incoming.receiveCatching().getOrNull()
        }
        if (firstFrame !is Frame.Text) {
            sendHandshakeRejection(
                session = session,
                code = HandshakeErrorCode.INVALID_HELLO,
                message = "First frame on /agent/v1/connect must be a text agent_hello frame.",
            )
            return
        }
        val decodedFirst = try {
            EnvironmentControlJson.decodeFromString(EnvironmentControlFrame.serializer(), firstFrame.readText())
        } catch (error: Exception) {
            sendHandshakeRejection(
                session = session,
                code = HandshakeErrorCode.INVALID_HELLO,
                message = "Malformed agent_hello frame: ${error.message ?: "invalid JSON"}",
            )
            return
        }
        val hello = decodedFirst as? EnvironmentControlFrame.AgentHello
        if (hello == null) {
            sendHandshakeRejection(
                session = session,
                code = HandshakeErrorCode.INVALID_HELLO,
                message = "Expected agent_hello as initial frame, got ${decodedFirst::class.simpleName}.",
            )
            return
        }
        if (hello.environmentId == BuiltInLocalEnvironmentId ||
            hello.environmentId.value.trim() == BuiltInLocalEnvironmentIdValue
        ) {
            sendHandshakeRejection(
                session = session,
                code = HandshakeErrorCode.INVALID_HELLO,
                message = "Built-in 'local' environment ID is reserved and cannot be registered by a remote daemon.",
            )
            return
        }

        val isRevoked = withContext(Dispatchers.IO) {
            tokenStore.isEnvironmentRevoked(hello.environmentId)
        }
        val rejection = validateAgentHandshake(
            hello = hello,
            token = tokenContext,
            backendInstanceId = backendInstanceId,
            isEnvironmentRevoked = isRevoked,
        )
        if (rejection != null) {
            sendHandshakeRejection(
                session = session,
                code = rejection,
                message = handshakeRejectionMessage(rejection, hello, backendInstanceId),
            )
            return
        }

        withContext(Dispatchers.IO) {
            tokenStore.upsertEnvironment(
                environmentId = hello.environmentId,
                displayName = hello.displayName,
                osPlatform = hello.osPlatform,
                hostname = hello.hostname,
                capabilities = hello.capabilities,
            )
        }
        val revokedAfterUpsert = withContext(Dispatchers.IO) {
            tokenStore.isEnvironmentRevoked(hello.environmentId)
        }
        if (revokedAfterUpsert) {
            sendHandshakeRejection(
                session = session,
                code = HandshakeErrorCode.ENVIRONMENT_REVOKED,
                message = "Environment '${hello.environmentId}' has been revoked.",
            )
            return
        }

        val nowMs = clock.now().toEpochMilliseconds()
        val loopJob = Job(currentCoroutineContext()[Job])
        lateinit var newSession: LiveAgentSession
        var previousSession: LiveAgentSession? = null
        val supersededCompletions = mutableListOf<Pair<PendingCallHandle, RemoteCallState.FailedDisconnectedUnknownOutcome>>()

        synchronized(stateLock) {
            previousSession = liveSessions[hello.environmentId]
            val attached = tracker.attachConnection(hello.environmentId, hello.capabilities)
            newSession = LiveAgentSession(
                environmentId = hello.environmentId,
                generation = attached.generation,
                capabilities = hello.capabilities,
                wsSession = session,
                lastActivityEpochMillis = nowMs,
                sessionJob = loopJob,
            )
            liveSessions[hello.environmentId] = newSession
            for ((callId, failed) in attached.terminatedCalls) {
                val handle = pendingCalls.remove(callId)
                if (handle != null) {
                    val normalized = failed.copy(
                        message = disconnectedUnknownOutcomeMessage(
                            environmentId = hello.environmentId,
                            generation = failed.generation,
                            reason = failed.reason,
                        ),
                    )
                    supersededCompletions.add(handle to normalized)
                }
            }
        }

        // Complete all superseded calls and close the old generation socket immediately outside stateLock.
        for ((handle, failedState) in supersededCompletions) {
            handle.chunkChannel?.close()
            handle.deferred.complete(failedState)
        }
        previousSession?.let { old ->
            closeLiveSession(
                live = old,
                closeReason = CloseReason(
                    CloseReason.Codes.NORMAL,
                    "Superseded by generation ${newSession.generation}",
                ),
            )
        }

        withContext(Dispatchers.IO) { refreshEnvironments() }

        val welcome = EnvironmentControlFrame.BackendWelcome(
            protocolVersion = EnvironmentControlProtocolVersion,
            backendInstanceId = backendInstanceId,
            environmentId = hello.environmentId,
            connectionGeneration = newSession.generation,
            heartbeatIntervalMillis = config.heartbeatIntervalMillis,
            deadTimeoutMillis = config.deadTimeoutMillis,
        )
        try {
            session.send(
                Frame.Text(
                    EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), welcome),
                ),
            )
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                detachSession(newSession, DisconnectReason.SocketClosed)
                withContext(Dispatchers.IO) { refreshEnvironments() }
            }
            if (error is CancellationException) throw error
            return
        }

        var lastDbHeartbeatMs = nowMs
        try {
            withContext(loopJob) {
                coroutineScope {
                    val writerJob = launch {
                        for (outgoingFrame in newSession.outgoing) {
                            val payload = EnvironmentControlJson.encodeToString(
                                EnvironmentControlFrame.serializer(),
                                outgoingFrame,
                            )
                            session.send(Frame.Text(payload))
                        }
                    }

                    val watchdogJob = launch {
                        val checkPeriodMs = minOf(
                            config.heartbeatIntervalMillis,
                            (config.deadTimeoutMillis / 4L).coerceAtLeast(20L),
                        ).coerceAtLeast(20L)
                        var lastSentHeartbeatMs = clock.now().toEpochMilliseconds()
                        while (isActive && !newSession.closed) {
                            delay(checkPeriodMs)
                            val now = clock.now().toEpochMilliseconds()
                            val elapsedSinceActivity = now - newSession.lastActivityEpochMillis
                            if (elapsedSinceActivity >= config.deadTimeoutMillis) {
                                hubLogger.warn {
                                    "Heartbeat timeout for environment '${newSession.environmentId}' " +
                                        "generation=${newSession.generation} (idle=${elapsedSinceActivity}ms)"
                                }
                                detachSession(newSession, DisconnectReason.HeartbeatTimeout)
                                break
                            }
                            if (now - lastSentHeartbeatMs >= config.heartbeatIntervalMillis) {
                                lastSentHeartbeatMs = now
                                newSession.outgoing.trySend(
                                    EnvironmentControlFrame.Heartbeat(
                                        generation = newSession.generation,
                                        timestampEpochMillis = now,
                                    ),
                                )
                            }
                        }
                    }

                    try {
                        for (frame in session.incoming) {
                            val receivedAtMs = clock.now().toEpochMilliseconds()
                            newSession.lastActivityEpochMillis = receivedAtMs
                            if (frame !is Frame.Text) continue
                            val controlFrame = try {
                                EnvironmentControlJson.decodeFromString(
                                    EnvironmentControlFrame.serializer(),
                                    frame.readText(),
                                )
                            } catch (error: Exception) {
                                hubLogger.warn {
                                    "Ignoring malformed control frame from '${newSession.environmentId}': ${error.message}"
                                }
                                continue
                            }

                            when (controlFrame) {
                                is EnvironmentControlFrame.Heartbeat -> {
                                    if (controlFrame.generation != newSession.generation) {
                                        hubLogger.warn {
                                            "Dropping stale Heartbeat from '${newSession.environmentId}' " +
                                                "frameGen=${controlFrame.generation} activeGen=${newSession.generation}"
                                        }
                                        continue
                                    }
                                    if (receivedAtMs - lastDbHeartbeatMs >= DbHeartbeatPersistMinIntervalMillis) {
                                        lastDbHeartbeatMs = receivedAtMs
                                        launch(Dispatchers.IO) {
                                            runCatching {
                                                tokenStore.updateEnvironmentHeartbeat(
                                                    environmentId = newSession.environmentId,
                                                    heartbeatAt = clock.now(),
                                                )
                                                refreshEnvironments()
                                            }
                                        }
                                    }
                                }

                                is EnvironmentControlFrame.AgentDraining -> {
                                    if (controlFrame.generation != newSession.generation) {
                                        hubLogger.warn {
                                            "Dropping stale AgentDraining from '${newSession.environmentId}' " +
                                                "frameGen=${controlFrame.generation} activeGen=${newSession.generation}"
                                        }
                                        continue
                                    }
                                    hubLogger.info {
                                        "Environment '${newSession.environmentId}' generation=${newSession.generation} " +
                                            "is draining: ${controlFrame.reason ?: "no reason"}"
                                    }
                                    detachSession(newSession, DisconnectReason.AgentDraining)
                                    break
                                }

                                is EnvironmentControlFrame.CallChunk -> {
                                    val targetHandle = synchronized(stateLock) {
                                        val accepted = tracker.onChunk(controlFrame.callId, controlFrame.generation)
                                        if (!accepted) {
                                            null
                                        } else {
                                            pendingCalls[controlFrame.callId]
                                        }
                                    }
                                    if (targetHandle == null) {
                                        hubLogger.warn {
                                            "Dropping stale or unknown CallChunk callId=${controlFrame.callId} " +
                                                "generation=${controlFrame.generation} env='${newSession.environmentId}'"
                                        }
                                    } else {
                                        targetHandle.chunkChannel?.trySend(controlFrame)
                                    }
                                }

                                is EnvironmentControlFrame.CallResult -> {
                                    val completion = synchronized(stateLock) {
                                        val terminal = tracker.onResult(
                                            callId = controlFrame.callId,
                                            generation = controlFrame.generation,
                                            outcome = controlFrame.outcome,
                                        )
                                        if (terminal == null) {
                                            null
                                        } else {
                                            val handle = pendingCalls.remove(controlFrame.callId)
                                            handle to terminal
                                        }
                                    }
                                    if (completion == null) {
                                        hubLogger.warn {
                                            "Dropping stale, forged, or duplicate CallResult callId=${controlFrame.callId} " +
                                                "generation=${controlFrame.generation} env='${newSession.environmentId}'"
                                        }
                                    } else {
                                        val (handle, terminalState) = completion
                                        handle?.chunkChannel?.close()
                                        handle?.deferred?.complete(terminalState)
                                    }
                                }

                                is EnvironmentControlFrame.TerminalExitedPush -> {
                                    if (controlFrame.generation != newSession.generation) {
                                        hubLogger.warn {
                                            "Dropping stale TerminalExitedPush from '${newSession.environmentId}' " +
                                                "frameGen=${controlFrame.generation} activeGen=${newSession.generation}"
                                        }
                                        continue
                                    }
                                    val event = EnvironmentTerminalExitedEvent(
                                        environmentId = newSession.environmentId,
                                        generation = controlFrame.generation,
                                        agentId = controlFrame.agentId,
                                        sessionId = controlFrame.sessionId,
                                        commandName = controlFrame.commandName,
                                        tailOutput = controlFrame.tailOutput,
                                        exitCode = controlFrame.exitCode,
                                    )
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

                                is EnvironmentControlFrame.AgentHello,
                                is EnvironmentControlFrame.BackendWelcome,
                                is EnvironmentControlFrame.HandshakeRejected,
                                is EnvironmentControlFrame.DispatchCall,
                                is EnvironmentControlFrame.CancelCall,
                                -> {
                                    hubLogger.warn {
                                        "Ignoring unexpected control frame ${controlFrame::class.simpleName} " +
                                            "from '${newSession.environmentId}' generation=${newSession.generation}"
                                    }
                                }
                            }
                        }
                    } finally {
                        writerJob.cancel()
                        watchdogJob.cancel()
                    }
                }
            }
        } catch (cancel: CancellationException) {
            if (!newSession.closed || !currentCoroutineContext().isActive) {
                throw cancel
            }
        } finally {
            withContext(NonCancellable) {
                detachSession(newSession, DisconnectReason.SocketClosed)
                withContext(Dispatchers.IO) { refreshEnvironments() }
            }
        }
    }

    private suspend fun detachSession(
        live: LiveAgentSession,
        reason: DisconnectReason,
    ) {
        val message = disconnectedUnknownOutcomeMessage(live.environmentId, live.generation, reason)
        val failedHandles = mutableListOf<Pair<PendingCallHandle, RemoteCallState.FailedDisconnectedUnknownOutcome>>()
        val shouldClose: Boolean
        synchronized(stateLock) {
            val current = liveSessions[live.environmentId]
            val isCurrent = current === live
            if (isCurrent) {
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
            shouldClose = !live.closed
            live.closed = true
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

    private suspend fun closeLiveSession(
        live: LiveAgentSession,
        closeReason: CloseReason,
    ) {
        live.closed = true
        live.outgoing.close()
        runCatching {
            withTimeoutOrNull(CloseHandshakeTimeoutMillis) {
                live.wsSession.close(closeReason)
            }
        }
        live.sessionJob?.cancel(CancellationException("Environment session closed (${closeReason.message})"))
    }

    private suspend fun sendHandshakeRejection(
        session: DefaultWebSocketServerSession,
        code: HandshakeErrorCode,
        message: String,
    ) {
        runCatching {
            val frame = EnvironmentControlFrame.HandshakeRejected(code = code, message = message)
            session.send(
                Frame.Text(
                    EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame),
                ),
            )
            withTimeoutOrNull(CloseHandshakeTimeoutMillis) {
                session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, code.name))
            }
        }
    }
}

public actual fun formatRemoteCallFailureForAgent(
    environmentId: EnvironmentId,
    state: RemoteCallState,
): String = when (state) {
    is RemoteCallState.FailedNotDispatched -> when (state.reason) {
        NotDispatchedReason.EnvironmentOffline ->
            "FAILED_NOT_DISPATCHED: Environment '${environmentId.value}' is offline/unavailable; " +
                "command was NOT dispatched and no side effects occurred. (${state.message})"

        NotDispatchedReason.CapabilityUnsupported ->
            "FAILED_NOT_DISPATCHED: Environment '${environmentId.value}' does not support the required capability; " +
                "command was NOT dispatched and no side effects occurred. (${state.message})"

        NotDispatchedReason.ConcurrencyLimitReached ->
            "FAILED_NOT_DISPATCHED: Environment '${environmentId.value}' reached its concurrency limit; " +
                "command was NOT dispatched and no side effects occurred. (${state.message})"

        NotDispatchedReason.DuplicateCallId ->
            "FAILED_NOT_DISPATCHED: Duplicate execution call ID rejected before dispatch on environment " +
                "'${environmentId.value}'; no side effects occurred. (${state.message})"
    }

    is RemoteCallState.FailedDisconnectedUnknownOutcome ->
        "FAILED_DISCONNECTED_UNKNOWN_OUTCOME: Environment '${environmentId.value}' disconnected after dispatch " +
            "(generation ${state.generation}, reason=${state.reason}); side effects MAY have occurred. " +
            "Do not assume the action did not happen."

    is RemoteCallState.FailedToolError ->
        "FAILED_TOOL_ERROR: Remote execution failed on environment '${environmentId.value}'" +
            "${state.code?.let { " [$it]" }.orEmpty()}: ${state.message}"

    is RemoteCallState.CancelledByBackend ->
        "CANCELLED_BY_BACKEND: Remote execution on environment '${environmentId.value}' was cancelled" +
            "${state.reason?.let { " ($it)" }.orEmpty()}; side effects may have occurred before cancellation completed."

    is RemoteCallState.Succeeded ->
        "Remote execution on environment '${environmentId.value}' succeeded."

    RemoteCallState.PendingDispatch,
    is RemoteCallState.Dispatched,
    is RemoteCallState.Streaming,
    is RemoteCallState.Cancelling,
    -> "Remote execution on environment '${environmentId.value}' ended in non-terminal state $state."
}

public actual class RemoteEnvironmentExecutionGateway actual constructor(
    private val hub: EnvironmentConnectionHub,
    public actual val environmentId: EnvironmentId,
    public actual val agentId: AgentId?,
    public actual val invocationId: String?,
) {
    public actual suspend fun execCommand(
        operation: EnvironmentOperation.ExecCommand,
        onChunk: RemoteCallChunkListener?,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> =
        dispatchTyped(operation, onChunk)

    public actual suspend fun writeStdin(
        operation: EnvironmentOperation.WriteStdin,
        onChunk: RemoteCallChunkListener?,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> =
        dispatchTyped(operation, onChunk)

    public actual suspend fun readShellOutput(
        operation: EnvironmentOperation.ReadShellOutput,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> =
        dispatchTyped(operation)

    public actual suspend fun closeShellSession(
        operation: EnvironmentOperation.CloseShellSession,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> =
        dispatchTyped(operation)

    public actual suspend fun applyPatch(
        operation: EnvironmentOperation.ApplyPatch,
    ): RemoteExecutionResult<EnvironmentOperationResult.PatchApplied> =
        dispatchTyped(operation)

    public actual suspend fun readMedia(
        operation: EnvironmentOperation.ReadMedia,
        onChunk: RemoteCallChunkListener?,
    ): RemoteExecutionResult<EnvironmentOperationResult.MediaRead> =
        dispatchTyped(operation, onChunk)

    public actual suspend fun validateDirectory(
        operation: EnvironmentOperation.ValidateDirectory,
    ): RemoteExecutionResult<EnvironmentOperationResult.DirectoryValidation> =
        dispatchTyped(operation)

    public actual suspend fun listDirectories(
        operation: EnvironmentOperation.ListDirectories,
    ): RemoteExecutionResult<EnvironmentOperationResult.DirectoryListing> =
        dispatchTyped(operation)

    public actual suspend fun evaluateContextPaths(
        operation: EnvironmentOperation.EvaluateContextPaths,
    ): RemoteExecutionResult<EnvironmentOperationResult.ContextPathsEvaluated> =
        dispatchTyped(operation)

    public actual suspend fun scanEnvironmentContext(
        operation: EnvironmentOperation.ScanEnvironmentContext,
    ): RemoteExecutionResult<EnvironmentOperationResult.EnvironmentContextScanned> =
        dispatchTyped(operation)

    public actual suspend fun listLocalMcpServers(): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpServers> =
        dispatchTyped(EnvironmentOperation.ListLocalMcpServers)

    public actual suspend fun listLocalMcpTools(
        serverName: String,
    ): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpTools> =
        dispatchTyped(EnvironmentOperation.ListLocalMcpTools(serverName = serverName))

    public actual suspend fun callLocalMcpTool(
        serverName: String,
        toolName: String,
        argumentsJson: String,
    ): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpToolResult> =
        dispatchTyped(
            EnvironmentOperation.CallLocalMcpTool(
                serverName = serverName,
                toolName = toolName,
                argumentsJson = argumentsJson,
            ),
        )

    public actual suspend fun reconnectLocalMcpServer(
        serverName: String,
    ): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpServers> =
        dispatchTyped(EnvironmentOperation.ReconnectLocalMcpServer(serverName = serverName))

    public actual suspend fun invokeEnvironmentHook(
        operation: EnvironmentOperation.InvokeEnvironmentHook,
    ): RemoteExecutionResult<EnvironmentOperationResult.HookInvoked> =
        dispatchTyped(operation)

    private suspend inline fun <reified T : EnvironmentOperationResult> dispatchTyped(
        operation: EnvironmentOperation,
        onChunk: RemoteCallChunkListener? = null,
    ): RemoteExecutionResult<T> {
        val state = hub.dispatchCall(
            environmentId = environmentId,
            operation = operation,
            agentId = agentId,
            onChunk = onChunk,
            invocationId = invocationId,
        )
        return when (state) {
            is RemoteCallState.Succeeded -> {
                val typed = state.result as? T
                if (typed != null) {
                    RemoteExecutionResult.Success(typed)
                } else {
                    val mismatch = RemoteCallState.FailedToolError(
                        message = "Environment '${environmentId.value}' returned unexpected result type " +
                            "${state.result::class.simpleName} for ${operation::class.simpleName}.",
                        code = "RESULT_TYPE_MISMATCH",
                    )
                    RemoteExecutionResult.Failure(
                        state = mismatch,
                        environmentId = environmentId,
                        agentFacingMessage = formatRemoteCallFailureForAgent(environmentId, mismatch),
                    )
                }
            }
            else -> RemoteExecutionResult.Failure(
                state = state,
                environmentId = environmentId,
                agentFacingMessage = formatRemoteCallFailureForAgent(environmentId, state),
            )
        }
    }
}

private fun disconnectedUnknownOutcomeMessage(
    environmentId: EnvironmentId,
    generation: ConnectionGeneration,
    reason: DisconnectReason,
): String =
    "Remote environment '${environmentId.value}' disconnected after dispatch " +
        "(generation $generation, reason=$reason); side effects may have occurred."

private fun handshakeRejectionMessage(
    code: HandshakeErrorCode,
    hello: EnvironmentControlFrame.AgentHello,
    backendInstanceId: BackendInstanceId,
): String = when (code) {
    HandshakeErrorCode.UNSUPPORTED_PROTOCOL ->
        "Unsupported EnvironmentControlProtocol version ${hello.protocolVersion}; expected $EnvironmentControlProtocolVersion."
    HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH ->
        "BackendInstanceId mismatch: expected '${hello.expectedBackendInstanceId}', actual '$backendInstanceId'."
    HandshakeErrorCode.UNAUTHORIZED ->
        "EnvironmentAgent credential is unauthorized or revoked."
    HandshakeErrorCode.ROLE_FORBIDDEN ->
        "Authenticated token role is not permitted on /agent/v1/connect."
    HandshakeErrorCode.ENVIRONMENT_REVOKED ->
        "Environment '${hello.environmentId}' has been revoked."
    HandshakeErrorCode.ENVIRONMENT_MISMATCH ->
        "Token is not bound to requested environment '${hello.environmentId}'."
    HandshakeErrorCode.INVALID_HELLO ->
        "Invalid agent_hello payload (displayName and hostname must be non-blank)."
}
