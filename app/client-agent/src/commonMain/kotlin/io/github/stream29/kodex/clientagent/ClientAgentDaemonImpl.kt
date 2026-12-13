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
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.HttpUpgradeRejection
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.classifyHttpUpgradeFailure
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.shellclient.HostShellDiscovery
import io.github.stream29.kodex.utils.shellclient.discoverHostShells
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecodingException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
    private val protocolVersion: String,
    private val env: (String) -> String? = ::environmentVariable,
    createAutoUpdater: (HttpClient) -> ClientAgentAutoUpdater? = {
        ClientAgentAutoUpdater.create(config.backendUrl, it, env)
    },
    private val probeHostShells: suspend () -> HostShellDiscovery = ::discoverHostShells,
) : CoroutineScope, AutoCloseable {
    init {
        require(protocolVersion.isNotBlank()) { "Daemon protocol version must not be blank." }
    }

    private val pathResolver = ClientAgentPathResolver(config.osPlatform, SystemCoroutineFileSystem)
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

    private val autoUpdater = createAutoUpdater(httpClient)

    init {
        val httpBaseUrl = httpBaseUrlFromAgentBackendUrl(config.backendUrl)
        if (httpBaseUrl != null) {
            executor.attachTerminalReportHttpClient(
                httpClient = httpClient,
                backendHttpBaseUrl = httpBaseUrl,
                token = config.token,
            )
        }
    }

    private val mutableState: MutableStateFlow<ClientAgentSessionState> =
        MutableStateFlow(ClientAgentSessionState.Disconnected)
    public actual val state: StateFlow<ClientAgentSessionState> = mutableState.asStateFlow()

    private var stdioMcpHost: ClientAgentStdioMcpHost? = null
    private var acpHost: ClientAgentAcpHost? = null
    private val drainReason = MutableStateFlow<String?>(null)
    private val supervisorJob = daemonScope.launch(start = CoroutineStart.LAZY) {
        try {
            coroutineScope {
                val connectionJob = launch {
                    if (drainReason.value == null) runConnectionLoop()
                }
                drainReason.first { it != null }
                // The scope waits for both connected work and upgrades between sessions to be cancelled.
                connectionJob.cancel()
            }
        } finally {
            withContext(NonCancellable) {
                finalizeResources()
            }
        }
    }

    public actual fun start() {
        supervisorJob.start()
    }

    public actual suspend fun shutdown(reason: String) {
        requestShutdown(reason)
        supervisorJob.join()
    }

    public actual override fun close() {
        requestShutdown("shutdown")
    }

    // Session work can request the same graceful shutdown without joining its own supervisor.
    private fun requestShutdown(reason: String) {
        drainReason.compareAndSet(null, reason)
        supervisorJob.start()
    }

    private suspend fun finalizeResources() {
        diagnoseCleanup("clean up disconnected executor") { executor.cleanupDisconnected() }
        if (ownsExecutor) {
            diagnoseCleanup("close executor") { executor.close() }
        }
        if (ownsHttpClient) {
            diagnoseCleanup("close HTTP client") { httpClient.close() }
        }
        mutableState.value = ClientAgentSessionState.Closed
        daemonScope.cancel()
    }

    private suspend fun runConnectionLoop() {
        var reconnecting = false
        try {
            while (drainReason.value == null) {
                if (reconnecting && autoUpdater?.checkBeforeReconnect() == true) {
                    requestShutdown(AutoUpdateDrainReason)
                    return
                }
                currentCoroutineContext().ensureActive()
                if (drainReason.value != null) return
                mutableState.value = ClientAgentSessionState.Connecting
                var reconnectReason: String? = null
                val terminalRejection = try {
                    reconnectReason = runSingleSession()
                    null
                } catch (rejected: HandshakeTerminalRejection) {
                    ClientAgentSessionState.Rejected(rejected.code, rejected.reason)
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    reconnectReason = cancelled.safeClientAgentCause(listOf(config.token))
                    null
                } catch (failure: Exception) {
                    classifyHttpUpgradeRejection(failure) ?: run {
                        reconnectReason = failure.safeClientAgentCause(listOf(config.token))
                        DaemonLogger.warn {
                            "ClientAgentDaemon (${config.environmentId}) connection error: $reconnectReason"
                        }
                        null
                    }
                }

                if (drainReason.value != null) return
                if (terminalRejection != null) {
                    if ((terminalRejection.code == HandshakeErrorCode.UNSUPPORTED_PROTOCOL ||
                            terminalRejection.code == HandshakeErrorCode.INVALID_HELLO) &&
                        autoUpdater?.checkAndStageUpgrade(force = true) == true
                    ) {
                        requestShutdown(AutoUpdateDrainReason)
                    } else if (drainReason.value == null) {
                        mutableState.value = terminalRejection
                    }
                    return
                }
                val reason = reconnectReason ?: "Connection closed"
                mutableState.value = ClientAgentSessionState.Reconnecting(reason)
                reconnecting = true
                delay(config.reconnectDelayMillis)
            }
        } finally {
            withContext(NonCancellable) {
                diagnoseCleanup("release stdio MCP configuration") { stdioMcpHost?.releaseConfigurationAndJoin() }
                stdioMcpHost = null
                diagnoseCleanup("shut down ACP host") { acpHost?.shutdownAndJoin() }
                acpHost = null
            }
        }
    }

    private suspend fun runSingleSession(): String {
        val defaultExecutor = executor as? DefaultClientAgentExecutor
        val shellDiscovery = try {
            withTimeoutOrNull(ShellDiscoveryTimeoutMillis) { probeHostShells() } ?: run {
                DaemonLogger.warn {
                    "Host shell discovery timed out after ${ShellDiscoveryTimeoutMillis}ms on ${config.environmentId}"
                }
                HostShellDiscovery(emptyList(), null)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            DaemonLogger.warn {
                "Host shell discovery failed on ${config.environmentId}: ${failure.safeClientAgentCause(listOf(config.token))}"
            }
            HostShellDiscovery(emptyList(), null)
        }
        val agyAvailable = config.capabilities.agyAcp ||
            (defaultExecutor != null && isAgyExecutableAvailableOnPath(config.osPlatform))
        val resolvedKodexHome = pathResolver.resolveKodexHome(env("KODEX_HOME"))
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
        val sendFailure = MutableStateFlow<IllegalStateException?>(null)

        suspend fun sendFrame(frame: EnvironmentControlFrame) {
            try {
                val encoded = EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame)
                sendMutex.withLock { socket.send(Frame.Text(encoded)) }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                throw IllegalStateException("Could not send ${frame.diagnosticContext()}", cancelled)
            } catch (failure: Exception) {
                throw IllegalStateException("Could not send ${frame.diagnosticContext()}", failure)
            }
        }

        suspend fun sendPush(frame: EnvironmentControlFrame) {
            try {
                sendFrame(frame)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IllegalStateException) {
                DaemonLogger.warn { failure.safeClientAgentCause(listOf(config.token)) }
                sendFailure.compareAndSet(null, failure)
                socket.cancel(CancellationException("Control frame send failed", failure))
            }
        }

        var activeGeneration: ConnectionGeneration? = null
        val callsScope = CoroutineScope(currentCoroutineContext()).supervisorChildScope()
        var connectionCalls: ConnectionCallRegistry? = null
        var mcpHost: ClientAgentStdioMcpHost? = null
        var currentAcpHost: ClientAgentAcpHost? = null

        try {
            val hello = EnvironmentControlFrame.AgentHello(
                protocolVersion = protocolVersion,
                expectedBackendInstanceId = config.expectedBackendInstanceId,
                environmentId = config.environmentId,
                displayName = config.displayName,
                osPlatform = config.osPlatform,
                hostname = config.hostname,
                capabilities = config.capabilities.copy(
                    mcpStdio = defaultExecutor != null,
                    agyAcp = agyAvailable,
                ),
                kodexHome = resolvedKodexHome,
                discoveredShells = shellDiscovery.shells,
                hostDefaultShell = shellDiscovery.hostDefaultShell,
            )
            sendFrame(hello)

            val welcome = awaitBackendWelcome(socket)
            if (welcome.protocolVersion != protocolVersion) {
                throw HandshakeTerminalRejection(
                    code = HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
                    reason = "Backend control protocol does not match daemon version $protocolVersion.",
                )
            }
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
                    host.attachSession(welcome.connectionGeneration, ::sendPush)
                }
            }
            if (defaultExecutor != null) {
                currentAcpHost = (acpHost ?: ClientAgentAcpHost(daemonScope).also { acpHost = it }).also { host ->
                    host.attachSession(welcome.connectionGeneration, ::sendPush)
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

            if (autoUpdater != null) {
                callsScope.launch {
                    autoUpdater.awaitOnlineUpgrade()
                    requestShutdown(AutoUpdateDrainReason)
                }
            }

            var lastPeerActivity = TimeSource.Monotonic.markNow()
            val heartbeatInterval = welcome.heartbeatIntervalMillis.coerceAtLeast(25L)
            val deadTimeout = welcome.deadTimeoutMillis.coerceAtLeast(50L)

            callsScope.launch {
                while (true) {
                    delay(heartbeatInterval)
                    sendPush(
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
                        diagnoseCleanup("close WebSocket after heartbeat timeout") {
                            socket.close(CloseReason(CloseReason.Codes.GOING_AWAY, "Heartbeat timeout"))
                        }
                        return@launch
                    }
                }
            }

            for (rawFrame in socket.incoming) {
                if (rawFrame !is Frame.Text) continue
                lastPeerActivity = TimeSource.Monotonic.markNow()
                val decoded = try {
                    decodeDaemonControlFrame(rawFrame.readText())
                } catch (failure: Exception) {
                    DaemonLogger.warn {
                        "Ignoring malformed control frame on ${config.environmentId}: " +
                            failure.safeClientAgentCause(listOf(config.token))
                    }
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
                            sendFrame = ::sendPush,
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
                        throw HandshakeTerminalRejection(decoded.code, decoded.message.redactClientAgentCredentials(listOf(config.token)))
                    }
                    is EnvironmentControlFrame.McpStdioConfigSync -> mcpHost?.apply(decoded)
                    is EnvironmentControlFrame.AcpBridgeOpen -> currentAcpHost?.handleOpen(decoded)
                    is EnvironmentControlFrame.AcpBridgeClose -> currentAcpHost?.handleClose(decoded)
                    is EnvironmentControlFrame.AcpStreamChunk -> currentAcpHost?.handleChunk(decoded)
                    is EnvironmentControlFrame.AgentDraining -> {
                        if (decoded.generation == welcome.connectionGeneration) {
                            val reason = decoded.reason?.redactClientAgentCredentials(listOf(config.token))
                            return if (reason.isNullOrBlank()) "Backend draining" else "Backend draining: $reason"
                        }
                    }
                    is EnvironmentControlFrame.AgentHello,
                    is EnvironmentControlFrame.BackendWelcome,
                    is EnvironmentControlFrame.CallResult,
                    is EnvironmentControlFrame.McpStdioStatePush,
                    is EnvironmentControlFrame.AcpBridgeStatePush,
                    -> Unit
                }
            }
            sendFailure.value?.let { throw it }
            return peerCloseDiagnostic(socket) ?: "WebSocket receive channel closed without a close status"
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is HandshakeTerminalRejection) throw failure
            sendFailure.value?.let { throw it }
            // An abnormal close can also fail the receive channel. Keep both when Ktor
            // has already supplied the peer's close frame, without waiting during other errors.
            if (socket.closeReason.isCompleted) {
                val close = try {
                    peerCloseDiagnostic(socket)
                } catch (closeFailure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (closeFailure !== failure) failure.addSuppressed(closeFailure)
                    null
                }
                if (close != null) throw IllegalStateException(close, failure)
            }
            throw failure
        } finally {
            withContext(NonCancellable) {
                callsScope.cancel()
                val draining = drainReason.value
                withTimeoutOrNull(SocketShutdownTimeoutMillis) {
                    if (draining != null && activeGeneration != null) {
                        diagnoseCleanup("send AgentDraining and flush WebSocket") {
                            sendFrame(
                                EnvironmentControlFrame.AgentDraining(
                                    generation = activeGeneration,
                                    reason = draining,
                                ),
                            )
                            // Shutdown may also close the HttpClient immediately after this session ends.
                            socket.flush()
                        }
                        diagnoseCleanup("close draining WebSocket") {
                            socket.close(CloseReason(CloseReason.Codes.NORMAL, draining))
                        }
                    } else {
                        diagnoseCleanup("close WebSocket") { socket.close() }
                    }
                    Unit
                } ?: run {
                    DaemonLogger.warn { "Timed out closing WebSocket for ${config.environmentId} after ${SocketShutdownTimeoutMillis}ms" }
                    socket.cancel()
                }
                callsScope.cancelAndJoin()
                if (activeGeneration != null) {
                    diagnoseCleanup("detach stdio MCP session") { mcpHost?.detachSession(activeGeneration) }
                    diagnoseCleanup("detach ACP session") { currentAcpHost?.detachSession(activeGeneration) }
                }
                connectionCalls?.clear()
                if (defaultExecutor != null) {
                    // Running remote terminals survive short WS disconnects and keep reporting via HTTP.
                    diagnoseCleanup("cancel transient in-flight calls") { defaultExecutor.cancelInFlightCalls() }
                } else {
                    diagnoseCleanup("clean up disconnected executor") { executor.cleanupDisconnected() }
                }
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
                    decodeDaemonControlFrame(frame.readText())
                } catch (failure: Exception) {
                    throw IllegalStateException("Invalid control frame before BackendWelcome", failure)
                }
                return@withTimeout when (parsed) {
                    is EnvironmentControlFrame.BackendWelcome -> parsed
                    is EnvironmentControlFrame.HandshakeRejected -> {
                        throw HandshakeTerminalRejection(parsed.code, parsed.message.redactClientAgentCredentials(listOf(config.token)))
                    }
                    else -> {
                        throw IllegalStateException("Expected BackendWelcome or HandshakeRejected, got ${parsed.diagnosticContext()}")
                    }
                }
            }
            val close = peerCloseDiagnostic(socket) ?: "WebSocket receive channel closed without a close status"
            throw IllegalStateException("$close before BackendWelcome was received")
        }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw IllegalStateException("Timed out waiting for BackendWelcome", timeout)
    }

    private suspend fun peerCloseDiagnostic(socket: DefaultClientWebSocketSession): String? {
        val close = withTimeoutOrNull(SocketShutdownTimeoutMillis) { socket.closeReason.await() } ?: return null
        val reason = close.message.redactClientAgentCredentials(listOf(config.token))
        return "WebSocket closed (code ${close.code})" + if (reason.isBlank()) "" else ": $reason"
    }

    private inline fun diagnoseCleanup(action: String, block: () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            DaemonLogger.warn {
                "Could not $action for ${config.environmentId}: ${failure.safeClientAgentCause(listOf(config.token))}"
            }
        }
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
                    frame.operation is EnvironmentOperation.SpawnTerminal ||
                    frame.operation is EnvironmentOperation.InvokeEnvironmentHook
                ) {
                    buildClientAgentShellEnvironment(
                        frameInjectedEnv = frame.injectedEnv,
                        backendUrl = config.backendUrl,
                        osPlatform = config.osPlatform,
                        executableDir = resolveKodexCliDirectory(
                            launcherBin = environmentVariable("KODEX_LAUNCHER_BIN"),
                            fallbackExecutableDir = currentExecutableDirectory(),
                        ),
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
                sendFrame(EnvironmentControlFrame.CallResult(frame.callId, activeGeneration, outcome))
            } catch (cancelled: CancellationException) {
                if (handle.cancelledByBackend) {
                    withContext(NonCancellable) {
                        diagnoseCleanup("cancel call ${frame.callId}") { executor.cancelCall(frame.callId) }
                        sendFrame(
                            EnvironmentControlFrame.CallResult(
                                callId = frame.callId,
                                generation = activeGeneration,
                                outcome = EnvironmentCallOutcome.Cancelled(handle.cancelReason),
                            ),
                        )
                    }
                } else {
                    throw cancelled
                }
            } catch (failure: Throwable) {
                if (failure is Error) throw failure
                sendFrame(
                    EnvironmentControlFrame.CallResult(
                        callId = frame.callId,
                        generation = activeGeneration,
                        outcome = EnvironmentCallOutcome.ToolError(
                            message = failure.safeClientAgentCause(
                                listOf(config.token) + frame.injectedEnv.filterKeys(::isClientAgentCredentialKey).values,
                            ),
                            code = (failure as? ClientAgentToolException)?.code,
                        ),
                    ),
                )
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
        }
        diagnoseCleanup("cancel call ${frame.callId}") { executor.cancelCall(frame.callId) }
    }
}

public actual fun CoroutineScope.ClientAgentDaemon(
    config: ClientAgentConfig,
    executor: ClientAgentExecutor?,
    httpClient: HttpClient?,
    protocolVersion: String,
): ClientAgentDaemon = ClientAgentDaemon(
    parentScope = this,
    config = config,
    suppliedExecutor = executor,
    suppliedHttpClient = httpClient,
    protocolVersion = protocolVersion,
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

private fun EnvironmentControlFrame.diagnosticContext(): String = when (this) {
    is EnvironmentControlFrame.CallResult -> "CallResult (callId=$callId, generation=$generation)"
    is EnvironmentControlFrame.DispatchCall -> "DispatchCall (callId=$callId, generation=$generation)"
    is EnvironmentControlFrame.CancelCall -> "CancelCall (callId=$callId, generation=$generation)"
    is EnvironmentControlFrame.McpStdioStatePush -> "McpStdioStatePush (generation=$generation, revision=$revision)"
    is EnvironmentControlFrame.McpStdioConfigSync -> "McpStdioConfigSync (generation=$generation, revision=$revision)"
    is EnvironmentControlFrame.Heartbeat -> "Heartbeat (generation=$generation)"
    else -> this::class.simpleName ?: "control frame"
}

@OptIn(ExperimentalSerializationApi::class)
private val DaemonDecodeJson = Json(EnvironmentControlJson) { exceptionsWithDebugInfo = false }

@OptIn(ExperimentalSerializationApi::class)
private val DaemonFrameDescriptor = EnvironmentControlFrame.serializer().descriptor

@OptIn(ExperimentalSerializationApi::class)
private val DaemonFrameNames = DaemonFrameDescriptor.getElementDescriptor(1).let { types ->
    (0 until types.elementsCount).map(types::getElementName).toSet()
}

private val DaemonFieldNames by lazy { diagnosticFieldNames(DaemonFrameDescriptor) + "frame_type" }

internal fun decodeDaemonControlFrame(text: String): EnvironmentControlFrame = try {
    DaemonDecodeJson.decodeFromString(EnvironmentControlFrame.serializer(), text)
} catch (failure: Exception) {
    // Inspect only the discriminator on failure, never log the frame body or unknown values.
    val frameType = runCatching {
        ((DaemonDecodeJson.parseToJsonElement(text) as? JsonObject)?.get("frame_type") as? JsonPrimitive)
            ?.content?.takeIf { it in DaemonFrameNames }
    }.getOrNull()
    throw IllegalStateException(
        "Could not decode ${frameType ?: "control frame"}",
        safeClientAgentJsonCause(failure, DaemonFieldNames),
    )
}

@OptIn(ExperimentalSerializationApi::class)
internal fun diagnosticFieldNames(descriptor: SerialDescriptor): Set<String> = buildSet {
    val visited = mutableSetOf<String>()
    fun visit(current: SerialDescriptor) {
        if (current.kind != StructureKind.LIST && current.kind != StructureKind.MAP &&
            !visited.add(current.serialName)
        ) return
        for (index in 0 until current.elementsCount) {
            add(current.getElementName(index))
            visit(current.getElementDescriptor(index))
        }
    }
    visit(descriptor)
}

@OptIn(ExperimentalSerializationApi::class)
internal fun safeClientAgentJsonCause(failure: Exception, fields: Set<String>): Throwable {
    fun safeJsonPath(path: String): String = JsonFieldOrIndex.findAll(path.removePrefix("$")).joinToString("") {
        if (it.value.startsWith("[") || it.value.drop(1) in fields) it.value else ".<unknown>"
    }.let { if (it.isEmpty()) "$" else "$$it" }

    val reason = when (failure) {
        is MissingFieldException -> buildString {
            append("missing required fields: ").append(failure.missingFields.joinToString())
            failure.message?.substringAfterLast(" at path: ", "")?.takeIf { it.startsWith("$") }
                ?.let { append(" at ").append(safeJsonPath(it)) }
        }
        is JsonDecodingException -> buildString {
            val message = failure.shortMessage
            append(when {
                message.startsWith("Encountered an unknown key") -> "unknown JSON field"
                message.startsWith("Expected") -> message.substringBefore(", but").substringBefore(" at path")
                    .let { expected ->
                        // Expected punctuation, primitive types and parser syntax, never an input value.
                        if (expected in SafeJsonExpectations) expected else "unexpected JSON value or token"
                    }
                message.startsWith("Unexpected end") || message == "EOF" -> "unexpected end of JSON"
                message.startsWith("Failed to parse") || message.startsWith("Unexpected symbol") -> "invalid JSON literal"
                message.contains("Polymorphic serializer") || message.startsWith("Class discriminator") ->
                    "missing or unrecognized type discriminator"
                else -> "invalid JSON syntax or value"
            })
            failure.path?.let { append(" at ").append(safeJsonPath(it)) }
            if (failure.offset >= 0) append(" (offset ${failure.offset})")
        }
        else -> "invalid serialized value"
    }
    return IllegalArgumentException("${failure::class.simpleName}: $reason")
}

private val JsonFieldOrIndex = Regex("""\.[^.\[\]]+|\[\d+\]""")
private val SafeJsonExpectations = setOf(
    "Expected string literal", "Expected valid boolean literal prefix", "Expected closing quotation mark",
    "Expected end of the object", "Expected end of the array", "Expected start of the object",
    "Expected start of the array", "Expected quotation mark", "Expected beginning of the string",
    "Expected numeric literal", "Expected comma after the key-value pair",
)

internal fun isClientAgentCredentialKey(key: String): Boolean {
    val normalized = key.lowercase().replace('-', '_')
    return normalized in setOf("authorization", "cookie", "set_cookie", "authorization_code", "device_code", "user_code") ||
        listOf("token", "password", "passphrase", "secret", "api_key", "code_verifier", "private_key").any {
            normalized == it || normalized.endsWith("_$it")
        }
}

internal fun String.redactClientAgentCredentials(secrets: Collection<String> = emptyList()): String {
    var safe = this
    for (secret in secrets.filter(String::isNotBlank).sortedByDescending(String::length)) {
        safe = safe.replace(secret, "<redacted>")
        val escaped = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(secret)).removeSurrounding("\"")
        if (escaped != secret) safe = safe.replace(escaped, "<redacted>")
    }
    safe = CredentialAssignment.replace(safe) { "${it.groupValues[1]}<redacted>" }
    safe = BearerCredential.replace(safe, "$1<redacted>")
    safe = AuthHeaderInDiagnostic.replace(safe, "$1<redacted>")
    safe = ClientTokenInDiagnostic.replace(safe, "<redacted>")
    return UrlUserInfoInDiagnostic.replace(safe, "$1<redacted>@")
}

internal fun Throwable.safeClientAgentCause(
    secrets: Collection<String> = emptyList(),
    authTransport: Boolean = false,
): String {
    val seen = mutableSetOf<Throwable>()
    return generateSequence(this) { it.cause }.takeWhile { seen.add(it) }.joinToString("; caused by ") { failure ->
        val type = failure::class.simpleName ?: "Exception"
        val message = when {
            failure is ResponseException -> "HTTP ${failure.response.status.value}"
            authTransport -> failure.message?.orEmpty()?.substringBefore('\n')?.substringBefore('{')
                ?.substringBefore("<html")?.trimEnd()
            else -> failure.message
        }
        message?.takeIf(String::isNotBlank)?.let { "$type: ${it.redactClientAgentCredentials(secrets)}" } ?: type
    }
}

private val ClientTokenInDiagnostic = Regex("""kdx_[A-Za-z0-9_-]{43}""")
private val BearerCredential = Regex("""(?i)(\bBearer[ \t]+)[^\s"',;]+""")
private val AuthHeaderInDiagnostic = Regex("""(?i)(\b(?:Cookie|Set-Cookie)[ \t]*:[ \t]*)[^\r\n]+""")
private val UrlUserInfoInDiagnostic = Regex("""(?i)(\b[a-z][a-z0-9+.-]*://)[^/\s@]+@""")
private val CredentialAssignment = Regex(
    """(?i)((?:\b[A-Z0-9_-]*[A-Z0-9][_-])?(?:token|password|passphrase|secret|api[_-]?key|device[_-]code|user[_-]code|authorization[_-]code|code[_-]verifier|private[_-]key)["']?\s*[:=]\s*)(?:"(?:\\.|[^"\\])*"|'[^']*'|[^\s,;&}\]]+)""",
)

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

internal fun resolveKodexCliDirectory(
    launcherBin: String?,
    fallbackExecutableDir: String?,
): String? = parentDirectoryOf(launcherBin)
    ?: fallbackExecutableDir?.trim()?.takeIf(String::isNotEmpty)

internal fun parentDirectoryOf(path: String?): String? {
    val trimmed = path?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val normalized = trimmed.trimEnd('/', '\\')
    if (normalized.isEmpty()) return null
    val lastSep = maxOf(normalized.lastIndexOf('/'), normalized.lastIndexOf('\\'))
    return when {
        lastSep > 0 -> {
            val parent = normalized.substring(0, lastSep)
            if (parent.length == 2 && parent[1] == ':') "$parent\\" else parent
        }
        lastSep == 0 -> "/"
        else -> null
    }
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
private const val AutoUpdateDrainReason = "auto-update"
private const val ConnectTimeoutMillis: Long = 10_000L
private const val HandshakeTimeoutMillis: Long = 15_000L
private const val ShellDiscoveryTimeoutMillis: Long = 15_000L
private const val SocketShutdownTimeoutMillis: Long = 1_000L
private const val MaxRecentCompletedCallIds: Int = 4096
