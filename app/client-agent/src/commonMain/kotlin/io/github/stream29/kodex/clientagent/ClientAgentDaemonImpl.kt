@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentAcpClientProfilesHeader
import io.github.stream29.kodex.env.protocol.EnvironmentAcpBridgeEnvironmentHeader
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentControlProtocolVersion
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.HttpUpgradeRejection
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.classifyHttpUpgradeFailure
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.TimeSource

internal expect fun currentExecutableDirectory(): String?

internal expect fun installDaemonShutdownSignalHandler(): AutoCloseable

internal expect fun isDaemonShutdownSignalRequested(): Boolean

internal expect fun createPlatformClientAgentHttpClient(
    block: io.ktor.client.HttpClientConfig<*>.() -> Unit,
): HttpClient

internal fun createClientAgentHttpClient(
    maxFrameBytes: Long,
): HttpClient = createPlatformClientAgentHttpClient {
    followRedirects = false
    install(WebSockets) {
        maxFrameSize = maxFrameBytes
    }
}

public actual class ClientAgentDaemon internal constructor(
    parentScope: CoroutineScope,
    public actual val config: ClientAgentConfig,
    suppliedExecutor: ClientAgentExecutor?,
    suppliedHttpClient: HttpClient?,
) : CoroutineScope, AutoCloseable {
    private val daemonScope: CoroutineScope = parentScope.supervisorChildScope()
    public actual override val coroutineContext: CoroutineContext = daemonScope.coroutineContext

    private val ownsExecutor: Boolean = suppliedExecutor == null
    private val executor: ClientAgentExecutor = suppliedExecutor ?: daemonScope.DefaultClientAgentExecutor(
        osPlatform = config.osPlatform,
    )

    private val wsUrl: String = clientAgentWebSocketUrl(
        backendUrl = config.backendUrl,
        allowInsecureLoopback = config.allowInsecureLoopback,
    )
    private val ownsHttpClient: Boolean = suppliedHttpClient == null
    private val httpClient: HttpClient = suppliedHttpClient ?: createClientAgentHttpClient(
        maxFrameBytes = config.capabilities.maxFrameBytes.toLong(),
    )

    private val lifecycleMutex: Mutex = Mutex()

    private val mutableState: MutableStateFlow<ClientAgentSessionState> =
        MutableStateFlow(ClientAgentSessionState.Disconnected)
    public actual val state: StateFlow<ClientAgentSessionState> = mutableState.asStateFlow()

    private var supervisorJob: Job? = null
    private var activeSessionJob: Job? = null
    private var stdioMcpHost: ClientAgentStdioMcpHost? = null
    private var acpHost: ClientAgentAcpHost? = null
    private var shuttingDown: Boolean = false
    private var drainReason: String? = null

    public actual fun start() {
        if (shuttingDown || supervisorJob != null) return
        supervisorJob = daemonScope.launch {
            runConnectionLoop()
        }
    }

    public actual suspend fun shutdown(reason: String) {
        val jobToJoin = lifecycleMutex.withLock {
            if (shuttingDown) {
                supervisorJob
            } else {
                shuttingDown = true
                drainReason = reason
                activeSessionJob?.cancel(CancellationException("Graceful shutdown: $reason"))
                supervisorJob
            }
        }
        try {
            jobToJoin?.join()
        } finally {
            withContext(NonCancellable) {
                finalizeResources()
            }
        }
    }

    public actual override fun close() {
        if (!shuttingDown) {
            shuttingDown = true
            drainReason = "shutdown"
            activeSessionJob?.cancel(CancellationException("Daemon closed"))
        }
        if (supervisorJob == null || supervisorJob?.isCompleted == true) {
            stdioMcpHost?.releaseConfigurationNow()
            stdioMcpHost = null
            if (ownsHttpClient) {
                runCatching { httpClient.close() }
            }
            if (ownsExecutor) {
                runCatching { executor.close() }
            }
            mutableState.value = ClientAgentSessionState.Closed
            daemonScope.cancel()
        } else {
            daemonScope.launch {
                runCatching { supervisorJob?.join() }
                finalizeResources()
            }
        }
    }

    private suspend fun finalizeResources() {
        runCatching { executor.cleanupDisconnected() }
        if (ownsExecutor) {
            runCatching { executor.close() }
        }
        if (ownsHttpClient) {
            runCatching { httpClient.close() }
        }
        mutableState.value = ClientAgentSessionState.Closed
        daemonScope.cancel()
    }

    private suspend fun runConnectionLoop() {
        try {
            while (!shuttingDown) {
                currentCoroutineContext().ensureActive()
                mutableState.value = ClientAgentSessionState.Connecting
                var reconnectReason: String? = null
                var terminalRejection: ClientAgentSessionState.Rejected? = null

                val sessionJob = daemonScope.launch {
                    try {
                        runSingleSession()
                    } catch (rejected: HandshakeTerminalRejection) {
                        terminalRejection = ClientAgentSessionState.Rejected(rejected.code, rejected.reason)
                    } catch (cancelled: CancellationException) {
                        if (!shuttingDown) {
                            reconnectReason = cancelled.message ?: "Session interrupted"
                        }
                    } catch (failure: Throwable) {
                        val httpRejection = classifyHttpUpgradeRejection(failure)
                        if (httpRejection != null) {
                            terminalRejection = httpRejection
                        } else if (failure is Error) {
                            throw failure
                        } else {
                            reconnectReason = failure.message ?: failure::class.simpleName ?: "Connection error"
                            DaemonLogger.warn(failure) {
                                "ClientAgentDaemon (${config.environmentId}) connection error: $reconnectReason"
                            }
                        }
                    }
                }
                activeSessionJob = sessionJob
                sessionJob.join()
                activeSessionJob = null

                if (terminalRejection != null) {
                    mutableState.value = terminalRejection
                    return
                }
                if (shuttingDown) {
                    return
                }
                val reason = reconnectReason ?: "Connection closed"
                mutableState.value = ClientAgentSessionState.Reconnecting(reason)
                delay(config.reconnectDelayMillis)
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { stdioMcpHost?.releaseConfigurationAndJoin() }
                stdioMcpHost = null
                runCatching { acpHost?.shutdownAndJoin() }
                acpHost = null
                if (shuttingDown) {
                    runCatching { executor.cleanupDisconnected() }
                    mutableState.value = ClientAgentSessionState.Closed
                }
            }
        }
    }

    private suspend fun runSingleSession() {
        val defaultExecutor = executor as? DefaultClientAgentExecutor
        val socket = withTimeout(ConnectTimeoutMillis) {
            httpClient.webSocketSession(wsUrl) {
                header(HttpHeaders.Authorization, "Bearer ${config.token}")
                if (defaultExecutor != null) {
                    header(EnvironmentAcpClientProfilesHeader, "1")
                    header(EnvironmentAcpBridgeEnvironmentHeader, "1")
                }
            }
        }
        val sendMutex = Mutex()

        suspend fun sendFrame(frame: EnvironmentControlFrame) {
            val encoded = EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame)
            sendMutex.withLock {
                socket.send(Frame.Text(encoded))
            }
        }

        var activeGeneration: ConnectionGeneration? = null
        val callsScope = CoroutineScope(currentCoroutineContext()).supervisorChildScope()
        var connectionCalls: ConnectionCallRegistry? = null
        var mcpHost: ClientAgentStdioMcpHost? = null
        var currentAcpHost: ClientAgentAcpHost? = null

        try {
            val agyAvailable = config.capabilities.agyAcp ||
                (defaultExecutor != null && isAgyExecutableAvailableOnPath(config.osPlatform))
            val hello = EnvironmentControlFrame.AgentHello(
                protocolVersion = EnvironmentControlProtocolVersion,
                expectedBackendInstanceId = config.expectedBackendInstanceId,
                environmentId = config.environmentId,
                displayName = config.displayName,
                osPlatform = config.osPlatform,
                hostname = config.hostname,
                capabilities = config.capabilities.copy(
                    mcpStdio = defaultExecutor != null,
                    agyAcp = agyAvailable,
                ),
            )
            sendFrame(hello)

            val welcome = awaitBackendWelcome(socket)
            if (welcome.environmentId != config.environmentId) {
                throw HandshakeTerminalRejection(
                    code = HandshakeErrorCode.ENVIRONMENT_MISMATCH,
                    reason = "Backend welcomed environment '${welcome.environmentId}' instead of '${config.environmentId}'",
                )
            }
            if (config.expectedBackendInstanceId != null &&
                welcome.backendInstanceId != config.expectedBackendInstanceId
            ) {
                throw HandshakeTerminalRejection(
                    code = HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH,
                    reason = "Expected backend '${config.expectedBackendInstanceId}', got '${welcome.backendInstanceId}'",
                )
            }

            activeGeneration = welcome.connectionGeneration
            mcpHost = defaultExecutor?.let { exec ->
                (stdioMcpHost ?: exec.createStdioMcpHost(daemonScope, config.environmentId).also { stdioMcpHost = it }).also { host ->
                    host.attachSession(welcome.connectionGeneration) { push ->
                        try {
                            sendFrame(push)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: ClosedSendChannelException) {
                            // The WebSocket receive loop owns teardown.
                        } catch (_: Exception) {
                            socket.cancel(CancellationException("Could not send stdio MCP state"))
                        }
                    }
                }
            }
            if (defaultExecutor != null || agyAvailable) {
                currentAcpHost = (acpHost ?: ClientAgentAcpHost(daemonScope).also { acpHost = it }).also { host ->
                    host.attachSession(welcome.connectionGeneration) { frame ->
                        try {
                            sendFrame(frame)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: ClosedSendChannelException) {
                            // The WebSocket receive loop owns teardown.
                        } catch (_: Exception) {
                            socket.cancel(CancellationException("Could not send ACP bridge frame"))
                        }
                    }
                }
            }
            // Fresh per-Welcome connection-scoped activeJobs + bounded recentCompletedIds (KX-R1-H7).
            val registry = ConnectionCallRegistry(
                maxConcurrentCalls = config.capabilities.maxConcurrentCalls,
                maxRecentCompletedIds = MaxRecentCompletedCallIds,
            )
            connectionCalls = registry

            mutableState.value = ClientAgentSessionState.Connected(
                backendInstanceId = welcome.backendInstanceId,
                generation = welcome.connectionGeneration,
            )

            var lastPeerActivity = TimeSource.Monotonic.markNow()
            val heartbeatInterval = welcome.heartbeatIntervalMillis.coerceAtLeast(25L)
            val deadTimeout = welcome.deadTimeoutMillis.coerceAtLeast(50L)

            callsScope.launch {
                while (true) {
                    delay(heartbeatInterval)
                    sendFrame(
                        EnvironmentControlFrame.Heartbeat(
                            generation = welcome.connectionGeneration,
                            timestampEpochMillis = Clock.System.now().toEpochMilliseconds(),
                        ),
                    )
                }
            }

            callsScope.launch {
                val pollInterval = (deadTimeout / 4L).coerceIn(20L, 1_000L)
                while (true) {
                    delay(pollInterval)
                    if (lastPeerActivity.elapsedNow().inWholeMilliseconds > deadTimeout) {
                        DaemonLogger.warn {
                            "ClientAgentDaemon (${config.environmentId}) peer silent > ${deadTimeout}ms; reconnecting"
                        }
                        socket.close(CloseReason(CloseReason.Codes.GOING_AWAY, "Heartbeat timeout"))
                        return@launch
                    }
                }
            }

            callsScope.launch {
                executor.terminalOutputPushes.collect { push ->
                    runCatching {
                        sendFrame(push.copy(generation = welcome.connectionGeneration))
                    }
                }
            }

            callsScope.launch {
                executor.terminalExitPushes.collect { push ->
                    runCatching {
                        sendFrame(push.copy(generation = welcome.connectionGeneration))
                    }
                }
            }

            for (rawFrame in socket.incoming) {
                if (rawFrame !is Frame.Text) continue
                lastPeerActivity = TimeSource.Monotonic.markNow()
                val text = rawFrame.readText()
                val decoded = try {
                    EnvironmentControlJson.decodeFromString(EnvironmentControlFrame.serializer(), text)
                } catch (_: Exception) {
                    // Serialization errors can quote portions of a config frame containing credentials.
                    DaemonLogger.warn { "Ignoring malformed control frame on ${config.environmentId}" }
                    continue
                }

                when (decoded) {
                    is EnvironmentControlFrame.Heartbeat -> Unit
                    is EnvironmentControlFrame.DispatchCall -> {
                        handleDispatchCall(
                            frame = decoded,
                            activeGeneration = welcome.connectionGeneration,
                            callsScope = callsScope,
                            registry = registry,
                            mcpHost = mcpHost,
                            sendFrame = ::sendFrame,
                        )
                    }
                    is EnvironmentControlFrame.CancelCall -> {
                        handleCancelCall(
                            frame = decoded,
                            activeGeneration = welcome.connectionGeneration,
                            registry = registry,
                        )
                    }
                    is EnvironmentControlFrame.HandshakeRejected -> {
                        throw HandshakeTerminalRejection(decoded.code, decoded.message)
                    }
                    is EnvironmentControlFrame.McpStdioConfigSync -> mcpHost?.apply(decoded)
                    is EnvironmentControlFrame.AcpBridgeOpen -> currentAcpHost?.handleOpen(decoded)
                    is EnvironmentControlFrame.AcpBridgeClose -> currentAcpHost?.handleClose(decoded)
                    is EnvironmentControlFrame.AcpStreamChunk -> currentAcpHost?.handleChunk(decoded)
                    is EnvironmentControlFrame.AgentDraining -> {
                        if (decoded.generation == welcome.connectionGeneration) break
                    }
                    is EnvironmentControlFrame.AgentHello,
                    is EnvironmentControlFrame.BackendWelcome,
                    is EnvironmentControlFrame.CallResult,
                    is EnvironmentControlFrame.TerminalOutputPush,
                    is EnvironmentControlFrame.TerminalExitedPush,
                    is EnvironmentControlFrame.McpStdioStatePush,
                    is EnvironmentControlFrame.AcpBridgeStatePush,
                    -> Unit
                }
            }
        } finally {
            withContext(NonCancellable) {
                callsScope.cancel()
                val draining = drainReason
                withTimeoutOrNull(SocketShutdownTimeoutMillis) {
                    if (draining != null && activeGeneration != null) {
                        runCatching {
                            sendFrame(
                                EnvironmentControlFrame.AgentDraining(
                                    generation = activeGeneration,
                                    reason = draining,
                                ),
                            )
                            // Shutdown may also close the HttpClient immediately after this session ends.
                            socket.flush()
                        }
                        runCatching {
                            socket.close(CloseReason(CloseReason.Codes.NORMAL, draining))
                        }
                    } else {
                        runCatching { socket.close() }
                    }
                    Unit
                } ?: socket.cancel()
                callsScope.cancelAndJoin()
                if (activeGeneration != null) {
                    mcpHost?.detachSession(activeGeneration)
                    currentAcpHost?.detachSession(activeGeneration)
                }
                connectionCalls?.clear()
                runCatching { executor.cleanupDisconnected() }
            }
        }
    }

    private suspend fun awaitBackendWelcome(
        socket: DefaultClientWebSocketSession,
    ): EnvironmentControlFrame.BackendWelcome = try {
        withTimeout(HandshakeTimeoutMillis) {
            for (frame in socket.incoming) {
                if (frame !is Frame.Text) continue
                val parsed = try {
                    EnvironmentControlJson.decodeFromString(
                        EnvironmentControlFrame.serializer(),
                        frame.readText(),
                    )
                } catch (_: Exception) {
                    throw IllegalStateException("Invalid control frame before BackendWelcome")
                }
                return@withTimeout when (parsed) {
                    is EnvironmentControlFrame.BackendWelcome -> parsed
                    is EnvironmentControlFrame.HandshakeRejected -> {
                        throw HandshakeTerminalRejection(parsed.code, parsed.message)
                    }
                    else -> {
                        throw IllegalStateException("Expected BackendWelcome or HandshakeRejected, got ${parsed::class.simpleName}")
                    }
                }
            }
            throw IllegalStateException("WebSocket closed before BackendWelcome was received")
        }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw IllegalStateException("Timed out waiting for BackendWelcome", timeout)
    }

    @OptIn(DelicateCoroutinesApi::class)
    private suspend fun handleDispatchCall(
        frame: EnvironmentControlFrame.DispatchCall,
        activeGeneration: ConnectionGeneration,
        callsScope: CoroutineScope,
        registry: ConnectionCallRegistry,
        mcpHost: ClientAgentStdioMcpHost?,
        sendFrame: suspend (EnvironmentControlFrame) -> Unit,
    ) {
        if (frame.generation != activeGeneration) {
            DaemonLogger.warn {
                "Ignoring DispatchCall ${frame.callId} for stale generation ${frame.generation} (active=$activeGeneration)"
            }
            return
        }

        val handle = ActiveCallHandle()
        when (registry.tryAdmit(frame.callId, handle)) {
            CallAdmission.Duplicate -> {
                sendFrame(
                    EnvironmentControlFrame.CallResult(
                        callId = frame.callId,
                        generation = activeGeneration,
                        outcome = EnvironmentCallOutcome.DuplicateRejected(
                            message = "Duplicate execution callId '${frame.callId}' rejected in generation $activeGeneration",
                        ),
                    ),
                )
                return
            }
            CallAdmission.ConcurrencyLimitReached -> {
                sendFrame(
                    EnvironmentControlFrame.CallResult(
                        callId = frame.callId,
                        generation = activeGeneration,
                        outcome = EnvironmentCallOutcome.ToolError(
                            message = "Concurrency limit reached (${config.capabilities.maxConcurrentCalls})",
                            code = "CONCURRENCY_LIMIT_REACHED",
                        ),
                    ),
                )
                return
            }
            CallAdmission.Admitted -> Unit
        }

        // Run the cancellation/registry path even if CancelCall arrives before the job is scheduled.
        val job = callsScope.launch(start = CoroutineStart.ATOMIC) {
            try {
                ensureActive()
                val effectiveInjectedEnv = if (
                    frame.operation is EnvironmentOperation.ExecCommand ||
                    frame.operation is EnvironmentOperation.InvokeEnvironmentHook
                ) {
                    buildClientAgentShellEnvironment(
                        frameInjectedEnv = frame.injectedEnv,
                        backendUrl = config.backendUrl,
                        osPlatform = config.osPlatform,
                        executableDir = currentExecutableDirectory(),
                        hostPath = environmentVariable("PATH"),
                    )
                } else {
                    frame.injectedEnv
                }
                val result = (executor as? DefaultClientAgentExecutor)?.execute(
                    callId = frame.callId,
                    agentId = frame.agentId,
                    operation = frame.operation,
                    injectedEnv = effectiveInjectedEnv,
                    mcpHost = mcpHost,
                ) ?: executor.execute(
                    callId = frame.callId,
                    agentId = frame.agentId,
                    operation = frame.operation,
                    injectedEnv = effectiveInjectedEnv,
                )
                val outcome = if (handle.cancelledByBackend) {
                    EnvironmentCallOutcome.Cancelled(handle.cancelReason)
                } else {
                    EnvironmentCallOutcome.Succeeded(result)
                }
                try {
                    // Known corner case: McpCallToolOutput with several huge images may exceed the
                    // 16 MiB WebSocket frame limit and disconnect control. Results currently use
                    // this one channel/frame; revisit splitting when a real workload needs it.
                    sendFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = frame.callId,
                            generation = activeGeneration,
                            outcome = outcome,
                        ),
                    )
                } finally {
                    executor.onCallResultSent(frame.callId)
                }
            } catch (cancelled: CancellationException) {
                executor.onCallResultSent(frame.callId)
                if (handle.cancelledByBackend) {
                    withContext(NonCancellable) {
                        runCatching { executor.cancelCall(frame.callId) }
                        runCatching {
                            sendFrame(
                                EnvironmentControlFrame.CallResult(
                                    callId = frame.callId,
                                    generation = activeGeneration,
                                    outcome = EnvironmentCallOutcome.Cancelled(handle.cancelReason),
                                ),
                            )
                        }
                    }
                } else {
                    throw cancelled
                }
            } catch (failure: Throwable) {
                executor.onCallResultSent(frame.callId)
                if (failure is Error) throw failure
                runCatching {
                    sendFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = frame.callId,
                            generation = activeGeneration,
                            outcome = EnvironmentCallOutcome.ToolError(
                                message = failure.message ?: failure::class.simpleName ?: "Execution failed",
                            ),
                        ),
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    registry.markCompleted(frame.callId, handle)
                }
            }
        }
        handle.jobReady.complete(job)
    }

    private suspend fun handleCancelCall(
        frame: EnvironmentControlFrame.CancelCall,
        activeGeneration: ConnectionGeneration,
        registry: ConnectionCallRegistry,
    ) {
        if (frame.generation != activeGeneration) return
        val handle = registry.findActive(frame.callId)
        if (handle != null) {
            handle.cancelledByBackend = true
            handle.cancelReason = frame.reason
            val job = handle.jobReady.await()
            job.cancel(CancellationException(frame.reason ?: "Cancelled by backend"))
            runCatching { executor.cancelCall(frame.callId) }
        } else {
            runCatching { executor.cancelCall(frame.callId) }
        }
    }
}

public actual fun CoroutineScope.ClientAgentDaemon(
    config: ClientAgentConfig,
    executor: ClientAgentExecutor?,
    httpClient: HttpClient?,
): ClientAgentDaemon = ClientAgentDaemon(
    parentScope = this,
    config = config,
    suppliedExecutor = executor,
    suppliedHttpClient = httpClient,
)

private enum class CallAdmission {
    Admitted,
    Duplicate,
    ConcurrencyLimitReached,
}

private class ConnectionCallRegistry(
    private val maxConcurrentCalls: Int,
    private val maxRecentCompletedIds: Int,
) {
    private val mutex = Mutex()
    private val activeJobs = linkedMapOf<ExecutionCallId, ActiveCallHandle>()
    private val recentCompletedIds = LinkedHashSet<ExecutionCallId>()

    suspend fun tryAdmit(callId: ExecutionCallId, handle: ActiveCallHandle): CallAdmission = mutex.withLock {
        if (callId in activeJobs || callId in recentCompletedIds) {
            return@withLock CallAdmission.Duplicate
        }
        if (activeJobs.size >= maxConcurrentCalls) {
            return@withLock CallAdmission.ConcurrencyLimitReached
        }
        activeJobs[callId] = handle
        CallAdmission.Admitted
    }

    suspend fun findActive(callId: ExecutionCallId): ActiveCallHandle? = mutex.withLock {
        activeJobs[callId]
    }

    suspend fun markCompleted(callId: ExecutionCallId, handle: ActiveCallHandle) {
        mutex.withLock {
            if (activeJobs[callId] === handle) {
                activeJobs.remove(callId)
            }
            recentCompletedIds.add(callId)
            while (recentCompletedIds.size > maxRecentCompletedIds) {
                val eldest = recentCompletedIds.firstOrNull() ?: break
                recentCompletedIds.remove(eldest)
            }
        }
    }

    suspend fun clear() {
        mutex.withLock {
            activeJobs.clear()
            recentCompletedIds.clear()
        }
    }
}

private class ActiveCallHandle {
    val jobReady: CompletableDeferred<Job> = CompletableDeferred()
    var cancelledByBackend: Boolean = false
    var cancelReason: String? = null
}

private class HandshakeTerminalRejection(
    val code: HandshakeErrorCode,
    val reason: String,
) : IllegalStateException("Handshake rejected ($code): $reason")

private fun classifyHttpUpgradeRejection(failure: Throwable): ClientAgentSessionState.Rejected? =
    when (classifyHttpUpgradeFailure(failure) { (it as? ResponseException)?.response?.status?.value }) {
        HttpUpgradeRejection.Unauthorized -> ClientAgentSessionState.Rejected(
            HandshakeErrorCode.UNAUTHORIZED,
            "Backend rejected authentication (HTTP 401)",
        )
        HttpUpgradeRejection.Forbidden -> ClientAgentSessionState.Rejected(
            HandshakeErrorCode.ROLE_FORBIDDEN,
            "Backend refused agent role (HTTP 403)",
        )
        HttpUpgradeRejection.UpgradeRequired -> ClientAgentSessionState.Rejected(
            HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
            "Backend rejected protocol version (HTTP 426)",
        )
        null -> null
    }

internal fun buildClientAgentShellEnvironment(
    frameInjectedEnv: Map<String, String>,
    backendUrl: String,
    osPlatform: OsPlatform,
    executableDir: String?,
    hostPath: String?,
): Map<String, String> = buildMap {
    putAll(frameInjectedEnv)
    if ("KODEX_BACKEND_TOKEN" in frameInjectedEnv) {
        httpBaseUrlFromAgentBackendUrl(backendUrl)?.let { derived ->
            put("KODEX_BACKEND_URL", derived)
        }
    }
    val nonBlankExeDir = executableDir?.trim()?.takeIf(String::isNotEmpty)
    if (nonBlankExeDir != null) {
        val separator = if (osPlatform == OsPlatform.Windows) ";" else ":"
        val basePath = this["PATH"] ?: hostPath.orEmpty()
        val entries = basePath.split(separator).filter(String::isNotEmpty)
        if (nonBlankExeDir !in entries) {
            put("PATH", if (basePath.isEmpty()) nonBlankExeDir else "$nonBlankExeDir$separator$basePath")
        }
    }
}

internal fun httpBaseUrlFromAgentBackendUrl(backendUrl: String): String? =
    runCatching {
        parseNormalizedBackendEndpoint(
            rawUrl = backendUrl,
            stripAgentConnectSuffix = true,
        ).httpBaseUrl
    }.getOrNull()

private val DaemonLogger = KotlinLogging.logger {}
private const val ConnectTimeoutMillis: Long = 10_000L
private const val HandshakeTimeoutMillis: Long = 15_000L
private const val SocketShutdownTimeoutMillis: Long = 1_000L
private const val MaxRecentCompletedCallIds: Int = 4096
