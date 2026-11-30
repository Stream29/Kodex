@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.ChunkStream
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentControlProtocolVersion
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.LifecycleCallDeduplicator
import io.github.stream29.kodex.env.protocol.OsPlatform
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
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
import kotlin.coroutines.CoroutineContext
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.TimeSource

internal expect fun currentExecutableDirectory(): String?

internal fun createClientAgentHttpClient(
    maxFrameBytes: Long,
): HttpClient = HttpClient {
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
        localMcpServers = config.localMcpServers,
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
    private val deduplicatorMutex: Mutex = Mutex()
    private val deduplicator: LifecycleCallDeduplicator = LifecycleCallDeduplicator()

    private val mutableState: MutableStateFlow<ClientAgentSessionState> =
        MutableStateFlow(ClientAgentSessionState.Disconnected)
    public actual val state: StateFlow<ClientAgentSessionState> = mutableState.asStateFlow()

    private var supervisorJob: Job? = null
    private var activeSessionJob: Job? = null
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
                if (shuttingDown) {
                    runCatching { executor.cleanupDisconnected() }
                    mutableState.value = ClientAgentSessionState.Closed
                }
            }
        }
    }

    private suspend fun runSingleSession() {
        val socket = withTimeout(ConnectTimeoutMillis) {
            httpClient.webSocketSession(wsUrl) {
                header(HttpHeaders.Authorization, "Bearer ${config.token}")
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
        val callsScope = daemonScope.supervisorChildScope()
        val activeCallsMutex = Mutex()
        val activeCalls = linkedMapOf<ExecutionCallId, ActiveCallHandle>()
        var heartbeatJob: Job? = null
        var watchdogJob: Job? = null
        var terminalPushJob: Job? = null

        try {
            val hello = EnvironmentControlFrame.AgentHello(
                protocolVersion = EnvironmentControlProtocolVersion,
                expectedBackendInstanceId = config.expectedBackendInstanceId,
                environmentId = config.environmentId,
                displayName = config.displayName,
                osPlatform = config.osPlatform,
                hostname = config.hostname,
                capabilities = config.capabilities,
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
            deduplicatorMutex.withLock {
                val previous = deduplicator.currentGeneration
                if (previous == null || welcome.connectionGeneration > previous) {
                    deduplicator.reset(welcome.connectionGeneration)
                }
            }
            mutableState.value = ClientAgentSessionState.Connected(
                backendInstanceId = welcome.backendInstanceId,
                generation = welcome.connectionGeneration,
            )

            var lastPeerActivity = TimeSource.Monotonic.markNow()
            val heartbeatInterval = welcome.heartbeatIntervalMillis.coerceAtLeast(25L)
            val deadTimeout = welcome.deadTimeoutMillis.coerceAtLeast(50L)

            heartbeatJob = callsScope.launch {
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

            watchdogJob = callsScope.launch {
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

            terminalPushJob = callsScope.launch {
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
                } catch (error: Exception) {
                    DaemonLogger.warn(error) { "Ignoring malformed control frame on ${config.environmentId}" }
                    continue
                }

                when (decoded) {
                    is EnvironmentControlFrame.Heartbeat -> Unit
                    is EnvironmentControlFrame.DispatchCall -> {
                        handleDispatchCall(
                            frame = decoded,
                            activeGeneration = welcome.connectionGeneration,
                            callsScope = callsScope,
                            activeCallsMutex = activeCallsMutex,
                            activeCalls = activeCalls,
                            sendFrame = ::sendFrame,
                        )
                    }
                    is EnvironmentControlFrame.CancelCall -> {
                        handleCancelCall(
                            frame = decoded,
                            activeGeneration = welcome.connectionGeneration,
                            activeCallsMutex = activeCallsMutex,
                            activeCalls = activeCalls,
                        )
                    }
                    is EnvironmentControlFrame.HandshakeRejected -> {
                        throw HandshakeTerminalRejection(decoded.code, decoded.message)
                    }
                    is EnvironmentControlFrame.AgentHello,
                    is EnvironmentControlFrame.BackendWelcome,
                    is EnvironmentControlFrame.AgentDraining,
                    is EnvironmentControlFrame.CallChunk,
                    is EnvironmentControlFrame.CallResult,
                    is EnvironmentControlFrame.TerminalExitedPush,
                    -> Unit
                }
            }
        } finally {
            withContext(NonCancellable) {
                val draining = drainReason
                if (draining != null && activeGeneration != null) {
                    runCatching {
                        sendFrame(
                            EnvironmentControlFrame.AgentDraining(
                                generation = activeGeneration,
                                reason = draining,
                            ),
                        )
                    }
                    runCatching {
                        socket.close(CloseReason(CloseReason.Codes.NORMAL, draining))
                    }
                } else {
                    runCatching { socket.close() }
                }
                heartbeatJob?.cancelAndJoin()
                watchdogJob?.cancelAndJoin()
                terminalPushJob?.cancelAndJoin()
                callsScope.cancelAndJoin()
                activeCallsMutex.withLock { activeCalls.clear() }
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
                val parsed = EnvironmentControlJson.decodeFromString(
                    EnvironmentControlFrame.serializer(),
                    frame.readText(),
                )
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

    private suspend fun handleDispatchCall(
        frame: EnvironmentControlFrame.DispatchCall,
        activeGeneration: ConnectionGeneration,
        callsScope: CoroutineScope,
        activeCallsMutex: Mutex,
        activeCalls: MutableMap<ExecutionCallId, ActiveCallHandle>,
        sendFrame: suspend (EnvironmentControlFrame) -> Unit,
    ) {
        if (frame.generation != activeGeneration) {
            DaemonLogger.warn {
                "Ignoring DispatchCall ${frame.callId} for stale generation ${frame.generation} (active=$activeGeneration)"
            }
            return
        }

        val claimed = deduplicatorMutex.withLock {
            deduplicator.tryClaim(frame.generation, frame.callId)
        }
        if (!claimed) {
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

        val requiredCapability = frame.operation.requiredCapability
        if (!config.capabilities.supports(requiredCapability)) {
            sendFrame(
                EnvironmentControlFrame.CallResult(
                    callId = frame.callId,
                    generation = activeGeneration,
                    outcome = EnvironmentCallOutcome.ToolError(
                        message = "Capability $requiredCapability is not supported by environment '${config.environmentId}'",
                        code = "CAPABILITY_UNSUPPORTED",
                    ),
                ),
            )
            return
        }

        val handle = ActiveCallHandle()
        val admitted = activeCallsMutex.withLock {
            if (activeCalls.size >= config.capabilities.maxConcurrentCalls) {
                false
            } else {
                activeCalls[frame.callId] = handle
                true
            }
        }
        if (!admitted) {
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

        val job = callsScope.launch {
            var chunkSequence = 0L
            try {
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
                val result = executor.execute(
                    callId = frame.callId,
                    agentId = frame.agentId,
                    operation = frame.operation,
                    injectedEnv = effectiveInjectedEnv,
                ) { stream: ChunkStream, bytes: ByteArray ->
                    if (bytes.isNotEmpty()) {
                        sendFrame(
                            EnvironmentControlFrame.CallChunk(
                                callId = frame.callId,
                                generation = activeGeneration,
                                sequence = ++chunkSequence,
                                stream = stream,
                                dataBase64 = Base64.encode(bytes),
                            ),
                        )
                    }
                }
                val outcome = if (handle.cancelledByBackend) {
                    EnvironmentCallOutcome.Cancelled(handle.cancelReason)
                } else {
                    EnvironmentCallOutcome.Succeeded(result)
                }
                sendFrame(
                    EnvironmentControlFrame.CallResult(
                        callId = frame.callId,
                        generation = activeGeneration,
                        outcome = outcome,
                    ),
                )
            } catch (cancelled: CancellationException) {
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
                    activeCallsMutex.withLock {
                        if (activeCalls[frame.callId] === handle) {
                            activeCalls.remove(frame.callId)
                        }
                    }
                }
            }
        }
        handle.jobReady.complete(job)
    }

    private suspend fun handleCancelCall(
        frame: EnvironmentControlFrame.CancelCall,
        activeGeneration: ConnectionGeneration,
        activeCallsMutex: Mutex,
        activeCalls: MutableMap<ExecutionCallId, ActiveCallHandle>,
    ) {
        if (frame.generation != activeGeneration) return
        val handle = activeCallsMutex.withLock { activeCalls[frame.callId] }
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

private class ActiveCallHandle {
    val jobReady: CompletableDeferred<Job> = CompletableDeferred()
    var cancelledByBackend: Boolean = false
    var cancelReason: String? = null
}

private class HandshakeTerminalRejection(
    val code: HandshakeErrorCode,
    val reason: String,
) : IllegalStateException("Handshake rejected ($code): $reason")

private fun classifyHttpUpgradeRejection(failure: Throwable): ClientAgentSessionState.Rejected? {
    var current: Throwable? = failure
    while (current != null) {
        if (current is ResponseException) {
            return when (current.response.status.value) {
                401 -> ClientAgentSessionState.Rejected(
                    HandshakeErrorCode.UNAUTHORIZED,
                    "Backend rejected authentication (HTTP 401)",
                )
                403 -> ClientAgentSessionState.Rejected(
                    HandshakeErrorCode.ROLE_FORBIDDEN,
                    "Backend refused agent role (HTTP 403)",
                )
                else -> null
            }
        }
        val text = current.message.orEmpty()
        when {
            "401" in text && (
                "Unauthorized" in text ||
                    "status 401" in text ||
                    "received 401" in text ||
                    "was 401" in text
                ) -> {
                return ClientAgentSessionState.Rejected(
                    HandshakeErrorCode.UNAUTHORIZED,
                    "Backend rejected authentication (HTTP 401)",
                )
            }
            "403" in text && (
                "Forbidden" in text ||
                    "status 403" in text ||
                    "received 403" in text ||
                    "was 403" in text
                ) -> {
                return ClientAgentSessionState.Rejected(
                    HandshakeErrorCode.ROLE_FORBIDDEN,
                    "Backend refused agent role (HTTP 403)",
                )
            }
        }
        current = current.cause?.takeIf { it !== current }
    }
    return null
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
        val currentBackendUrl = this["KODEX_BACKEND_URL"].orEmpty()
        if (currentBackendUrl.isBlank() || "://0.0.0.0" in currentBackendUrl || "://[::]" in currentBackendUrl) {
            httpBaseUrlFromAgentBackendUrl(backendUrl)?.let { derived ->
                put("KODEX_BACKEND_URL", derived)
            }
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

internal fun httpBaseUrlFromAgentBackendUrl(backendUrl: String): String? {
    val trimmed = backendUrl.trim().trimEnd('/')
    val httpNormalized = when {
        trimmed.startsWith("https://") || trimmed.startsWith("http://") -> trimmed
        trimmed.startsWith("wss://") -> "https://" + trimmed.removePrefix("wss://")
        trimmed.startsWith("ws://") -> "http://" + trimmed.removePrefix("ws://")
        else -> return null
    }
    return httpNormalized.removeSuffix("/agent/v1/connect").trimEnd('/')
}

private val DaemonLogger = KotlinLogging.logger {}
private const val ConnectTimeoutMillis: Long = 10_000L
private const val HandshakeTimeoutMillis: Long = 15_000L
