@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxFrameBytes
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.HttpUpgradeRejection
import io.github.stream29.kodex.env.protocol.MaxDaemonTerminalPulls
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TerminalOutputPullError
import io.github.stream29.kodex.env.protocol.TerminalOutputPullTimeoutMillis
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
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.url
import io.ktor.client.statement.HttpStatement
import io.ktor.http.HttpHeaders
import io.ktor.http.URLProtocol
import io.ktor.http.takeFrom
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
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
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.TimeSource

internal expect fun currentExecutableDirectory(): String?

internal expect fun installDaemonShutdownSignalHandler(): AutoCloseable

internal expect fun isDaemonShutdownSignalRequested(): Boolean

internal expect fun createPlatformClientAgentHttpClient(
    block: io.ktor.client.HttpClientConfig<*>.() -> Unit,
): HttpClient

internal fun createClientAgentHttpClient(): HttpClient = createPlatformClientAgentHttpClient {
    followRedirects = false
    install(WebSockets) {
        maxFrameSize = DefaultEnvironmentMaxFrameBytes.toLong()
    }
}

public actual class ClientAgentDaemon internal constructor(
    parentScope: CoroutineScope,
    public actual val config: ClientAgentConfig,
    suppliedExecutor: ClientAgentExecutor?,
    suppliedHttpClient: HttpClient?,
    private val protocolVersion: String,
    private val env: (String) -> String? = ::environmentVariable,
    createAutoUpdater: (HttpClient) -> ClientAgentAutoUpdater? = { null },
    fixedExecutableDir: String? = currentExecutableDirectory()?.trim()?.takeIf(String::isNotEmpty),
    private val probeHostShells: suspend () -> HostShellDiscovery = ::discoverHostShells,
    private val createAcpHost: (CoroutineScope) -> ClientAgentAcpHost = { ClientAgentAcpHost(it) },
    oneShotWarning: ((String) -> Unit)? = null,
    onUpdateSummary: ((String) -> Unit)? = null,
) : CoroutineScope, AutoCloseable {
    init {
        require(protocolVersion.isNotBlank()) { "Daemon protocol version must not be blank." }
    }

    private val pathResolver = ClientAgentPathResolver(config.osPlatform, SystemCoroutineFileSystem)
    private val daemonScope: CoroutineScope = parentScope.supervisorChildScope()
    public actual override val coroutineContext: CoroutineContext = daemonScope.coroutineContext

    private val ownsExecutor: Boolean = suppliedExecutor == null
    private val executor: ClientAgentExecutor = suppliedExecutor ?: DefaultClientAgentExecutor(
        parentScope = daemonScope,
        osPlatform = config.osPlatform,
        oneShotWarning = oneShotWarning,
    )

    private val wsUrl: String = clientAgentWebSocketUrl(
        backendUrl = config.backendUrl,
        allowInsecureLoopback = config.allowInsecureLoopback,
    )
    private val ownsHttpClient: Boolean = suppliedHttpClient == null
    private val httpClient: HttpClient = suppliedHttpClient ?: createClientAgentHttpClient()

    private val autoUpdater = createAutoUpdater(httpClient)
    // Fixed once at startup so terminal PATH does not drift after binary replacement or consult legacy launcher env (§3).
    private val fixedCliDirectory: String? = fixedExecutableDir?.trim()?.takeIf(String::isNotEmpty)
    private val emitUpdateSummary: (String) -> Unit = onUpdateSummary ?: { summary -> DaemonLogger.info { summary } }

    init {
        val httpBaseUrl = httpBaseUrlFromAgentBackendUrl(config.backendUrl)
        if (httpBaseUrl != null) {
            executor.attachTerminalReportHttpClient(
                environmentId = config.environmentId,
                httpClient = httpClient,
                backendHttpBaseUrl = httpBaseUrl,
                token = config.token,
            )
        }
    }

    private val mutableState: MutableStateFlow<ClientAgentSessionState> =
        MutableStateFlow(ClientAgentSessionState.Disconnected)
    public actual val state: StateFlow<ClientAgentSessionState> = mutableState.asStateFlow()

    @Volatile
    private var stdioMcpHost: ClientAgentStdioMcpHost? = null
    private var acpHost: ClientAgentAcpHost? = null
    private val drainReason = MutableStateFlow<String?>(null)
    internal val acceptedShutdownReason: String? get() = drainReason.value
    private val cleanupLock = SynchronizedObject()
    private var cleanupFailure: Throwable? = null
    @Volatile
    private var supervisorCancelled: Boolean = false
    internal val wasSupervisorCancelled: Boolean get() = supervisorCancelled
    @Volatile
    private var terminalExitCategory: KodexManagedExitCategory = KodexManagedExitCategory.CleanStop
    internal val lastTerminalExitCategory: KodexManagedExitCategory get() = terminalExitCategory
    @Volatile
    private var protocolRejectionNeedsInstallCheck: Boolean = false
    internal val requiresPostProtocolRejectionInstallCheck: Boolean get() = protocolRejectionNeedsInstallCheck
    internal fun localCleanupFailure(): Throwable? = synchronized(cleanupLock) { cleanupFailure }
    internal fun stagedAutoUpdateHandoff(): KodexInstallationHandoffExpectation? = autoUpdater?.stagedHandoffTarget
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
        } catch (cancelled: CancellationException) {
            supervisorCancelled = true
            throw cancelled
        } catch (failure: Throwable) {
            terminalExitCategory = KodexManagedExitCategory.GeneralFailure
            recordLocalCleanupFailure("run daemon loop", failure)
            if (failure is Error) throw failure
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
        stdioMcpHost?.releaseConfigurationNow()
        supervisorJob.start()
    }

    private fun recordLocalCleanupFailure(action: String, failure: Throwable) {
        if (failure !is Error) {
            DaemonLogger.warn {
                "Could not $action for ${config.environmentId}: ${failure.safeClientAgentCause(listOf(config.token))}"
            }
        }
        synchronized(cleanupLock) {
            val current = cleanupFailure
            if (current == null) {
                cleanupFailure = failure
            } else if (current !== failure &&
                current.suppressedExceptions.none { it === failure } &&
                failure.suppressedExceptions.none { it === current }
            ) {
                current.addSuppressed(failure)
            }
        }
    }

    private suspend fun releaseHosts(): Error? {
        var fatal: Error? = null
        val mcp = stdioMcpHost
        stdioMcpHost = null
        if (mcp != null) {
            try {
                mcp.releaseConfigurationAndJoin()?.let { failure ->
                    recordLocalCleanupFailure("release stdio MCP configuration", failure)
                    if (fatal == null) fatal = failure as? Error ?: failure.suppressedExceptions.firstOrNull { it is Error } as? Error
                }
            } catch (failure: Throwable) {
                recordLocalCleanupFailure("release stdio MCP configuration", failure)
                if (failure is Error && fatal == null) fatal = failure
            }
        }
        val acp = acpHost
        acpHost = null
        if (acp != null) {
            try {
                acp.shutdownAndJoin()?.let { failure ->
                    recordLocalCleanupFailure("shut down ACP host", failure)
                    if (fatal == null) fatal = failure as? Error ?: failure.suppressedExceptions.firstOrNull { it is Error } as? Error
                }
            } catch (failure: Throwable) {
                recordLocalCleanupFailure("shut down ACP host", failure)
                if (failure is Error && fatal == null) fatal = failure
            }
        }
        return fatal
    }

    private suspend fun finalizeResources() {
        var fatal: Error? = null
        fun captureFatal(failure: Throwable) {
            if (fatal == null) {
                fatal = failure as? Error ?: failure.suppressedExceptions.firstOrNull { it is Error } as? Error
            }
        }
        releaseHosts()?.let { if (fatal == null) fatal = it }
        try {
            if (executor is DefaultClientAgentExecutor) {
                executor.cleanupDisconnectedCollectingFailures()?.let { failure ->
                    recordLocalCleanupFailure("clean up disconnected executor", failure)
                    captureFatal(failure)
                }
            } else {
                executor.cleanupDisconnected()
            }
        } catch (failure: Throwable) {
            recordLocalCleanupFailure("clean up disconnected executor", failure)
            captureFatal(failure)
        }
        if (ownsExecutor) {
            try {
                if (executor is DefaultClientAgentExecutor) {
                    executor.closeAndJoin()?.let { failure ->
                        recordLocalCleanupFailure("close executor", failure)
                        captureFatal(failure)
                    }
                } else {
                    executor.close()
                }
            } catch (failure: Throwable) {
                recordLocalCleanupFailure("close executor", failure)
                captureFatal(failure)
            }
        }
        if (ownsHttpClient) {
            val clientJob = httpClient.coroutineContext[Job]
            val engineJob = httpClient.engine.coroutineContext[Job]
            var closedInTime = false
            try {
                // Terminal reports, transfers and updates also use this client.
                // Wait for their requests and the engine only when we own it.
                httpClient.close()
                closedInTime = withTimeoutOrNull(SocketShutdownTimeoutMillis) {
                    clientJob?.join()
                    engineJob?.join()
                    true
                } == true
                if (!closedInTime) {
                    recordLocalCleanupFailure(
                        "close HTTP client",
                        IllegalStateException(
                            "Timed out closing HTTP client for ${config.environmentId} after ${SocketShutdownTimeoutMillis}ms",
                        ),
                    )
                }
            } catch (failure: Throwable) {
                recordLocalCleanupFailure("close HTTP client", failure)
                captureFatal(failure)
            } finally {
                if (!closedInTime) {
                    try {
                        engineJob?.cancel()
                        clientJob?.cancel()
                        engineJob?.join()
                        clientJob?.join()
                    } catch (failure: Throwable) {
                        recordLocalCleanupFailure("join HTTP client", failure)
                        captureFatal(failure)
                    }
                }
            }
        }
        try {
            val siblings = daemonScope.coroutineContext[Job]?.children?.filter { it !== supervisorJob }?.toList().orEmpty()
            siblings.forEach { it.cancel() }
            siblings.forEach { it.join() }
        } catch (failure: Throwable) {
            recordLocalCleanupFailure("join daemon child tasks", failure)
            captureFatal(failure)
        }
        mutableState.value = ClientAgentSessionState.Closed
        daemonScope.cancel()
        fatal?.let { throw it }
    }

    private suspend fun runConnectionLoop() {
        val policy = SupersededReconnectPolicy(config.reconnectDelayMillis)
        var reconnecting = false
        try {
            while (drainReason.value == null) {
                if (reconnecting && autoUpdater?.checkBeforeReconnect(emitUpdateSummary) == true) {
                    requestShutdown(AutoUpdateDrainReason)
                    return
                }
                currentCoroutineContext().ensureActive()
                if (drainReason.value != null) return
                mutableState.value = ClientAgentSessionState.Connecting
                val disconnect = try {
                    runSingleSession()
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (drainReason.value != null) return
                    val rejection = when (failure) {
                        is HandshakeTerminalRejection -> ClientAgentSessionState.Rejected(failure.code, failure.reason)
                        is CancellationException -> null
                        else -> classifyHttpUpgradeRejection(failure)
                    }
                    if (rejection != null) {
                        var managedProtocolTerminal = false
                        if (rejection.code == HandshakeErrorCode.UNSUPPORTED_PROTOCOL ||
                            rejection.code == HandshakeErrorCode.INVALID_HELLO
                        ) {
                            val rejectCode = rejection.code.name.lowercase()
                            val updater = autoUpdater
                            if (updater != null) {
                                when (val action = updater.handleProtocolRejection(rejection.code, emitUpdateSummary)) {
                                    DaemonProtocolRejectionAction.DrainForUpdate -> {
                                        requestShutdown(AutoUpdateDrainReason)
                                        return
                                    }
                                    is DaemonProtocolRejectionAction.RetryHandshake -> {
                                        if (drainReason.value != null) return
                                        mutableState.value = ClientAgentSessionState.Reconnecting(action.reason)
                                        reconnecting = false
                                        delay(action.delayMillis)
                                        continue
                                    }
                                    DaemonProtocolRejectionAction.TerminalReject -> {
                                        managedProtocolTerminal = true
                                    }
                                }
                            } else {
                                emitUpdateSummary(
                                    formatUnavailableDaemonUpdateSummary(
                                        trigger = DaemonUpdateTrigger.ProtocolRejected,
                                        rejectCode = rejectCode,
                                    ),
                                )
                            }
                        }
                        if (drainReason.value == null) {
                            terminalExitCategory = KodexManagedExitCategory.GeneralFailure
                            protocolRejectionNeedsInstallCheck = managedProtocolTerminal
                            mutableState.value = rejection
                        }
                        return
                    }
                    SessionDisconnectResult(connectionError(failure))
                }

                if (drainReason.value != null) return
                val nextDelayMillis = policy.nextDelayMillis(disconnect.superseded, disconnect.connectedUptimeMillis)
                var reason = disconnect.reason
                if (disconnect.superseded && policy.consecutiveSuperseded >= 2) {
                    reason += "; superseded ${policy.consecutiveSuperseded} times; another daemon may be using " +
                        "the same environment credentials; backing off for ${nextDelayMillis}ms"
                    DaemonLogger.warn { "ClientAgentDaemon (${config.environmentId}): $reason" }
                }
                mutableState.value = ClientAgentSessionState.Reconnecting(reason)
                reconnecting = true
                delay(nextDelayMillis)
            }
        } finally {
            withContext(NonCancellable) {
                releaseHosts()?.let { throw it }
            }
        }
    }

    private fun connectionError(failure: Exception): String {
        val reason = failure.safeClientAgentCause(listOf(config.token))
        if (failure !is CancellationException) {
            DaemonLogger.warn { "ClientAgentDaemon (${config.environmentId}) connection error: $reason" }
        }
        return reason
    }

    private suspend fun runSingleSession(): SessionDisconnectResult {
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
        val resolvedKodexHome = pathResolver.resolveKodexHome(env("KODEX_HOME"))
        httpClient.plugin(WebSockets)
        val attempt = WebSocketAttempt(
            httpClient.prepareRequest {
                url {
                    protocol = URLProtocol.WS
                    port = protocol.defaultPort
                }
                url.takeFrom(wsUrl)
                header(HttpHeaders.Authorization, "Bearer ${config.token}")
                headers.remove(BusinessProtocolHeader)
                header(BusinessProtocolHeader, protocolVersion)
            },
        )
        try {
            val socket = withTimeout(ConnectTimeoutMillis) { attempt.handoff.await() }
            currentCoroutineContext().ensureActive()
            return runSocketSession(attempt, socket, shellDiscovery, resolvedKodexHome)
        } finally {
            // Also covers cancellation between delivery of the socket and entry into the session.
            attempt.abortIfPending()
        }
    }

    // Keep the request a sibling of the reader: cancelling the reader must leave the
    // transport available for AgentDraining, but abandoning an upgrade must cancel the call.
    private inner class WebSocketAttempt(statement: HttpStatement) {
        val handoff = CompletableDeferred<DefaultClientWebSocketSession>()
        private val releaseRequest = CompletableDeferred<Unit>()
        private val requestJob = daemonScope.launch {
            try {
                statement.body<DefaultClientWebSocketSession, Unit> { socket ->
                    if (!handoff.complete(socket)) {
                        val abort = CancellationException("WebSocket upgrade abandoned")
                        socket.abort(abort)
                        throw abort
                    }
                    releaseRequest.await()
                }
            } catch (cause: Throwable) {
                val delivered = handoff.completeExceptionally(cause)
                if (cause is Error || cause is CancellationException) throw cause
                if (!delivered) DaemonLogger.warn {
                    "WebSocket request failed for ${config.environmentId}: ${cause.safeClientAgentCause(listOf(config.token))}"
                }
            }
        }.also { job ->
            job.invokeOnCompletion { cause ->
                handoff.completeExceptionally(cause ?: CancellationException("WebSocket upgrade ended before handoff"))
            }
        }

        // Peer Close, watchdog and session cleanup all spend the same deadline.
        private val shutdownStarted by lazy { TimeSource.Monotonic.markNow() }
        private val remainingMillis: Long
            get() = SocketShutdownTimeoutMillis - shutdownStarted.elapsedNow().inWholeMilliseconds
        private var finished = false

        suspend fun awaitPeerClose(socket: DefaultClientWebSocketSession): CloseReason? =
            withTimeoutOrNull(remainingMillis) { socket.closeReason.await() }

        suspend fun finish(socket: DefaultClientWebSocketSession, close: suspend () -> Unit) {
            if (finished) return
            val closed = try {
                withTimeoutOrNull(remainingMillis) {
                    close()
                    // Ktor close swallows cancellation; Native engines can still have queued writes.
                    currentCoroutineContext().ensureActive()
                    val socketJob = socket.coroutineContext[Job] ?: return@withTimeoutOrNull false
                    socketJob.join()
                    releaseRequest.complete(Unit)
                    requestJob.join()
                    true
                }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                DaemonLogger.warn {
                    "Could not close WebSocket for ${config.environmentId}: ${failure.safeClientAgentCause(listOf(config.token))}"
                }
                false
            }
            currentCoroutineContext().ensureActive()
            if (closed == true) {
                finished = true
            } else {
                if (closed == null) DaemonLogger.warn {
                    "Timed out closing WebSocket for ${config.environmentId} after ${SocketShutdownTimeoutMillis}ms"
                }
                abortIfPending()
            }
        }

        suspend fun abortIfPending() {
            if (finished) return
            withContext(NonCancellable) {
                val abort = CancellationException("WebSocket attempt cancelled")
                if (!handoff.completeExceptionally(abort)) {
                    // The producer may have won the race even though await never returned the socket.
                    runCatching { handoff.await() }.getOrNull()?.abort(abort)
                }
                releaseRequest.complete(Unit)
                requestJob.cancel(abort)
                val remaining = remainingMillis
                if (remaining > 0 && withTimeoutOrNull(remaining) { requestJob.join() } == null) {
                    DaemonLogger.warn { "Timed out cancelling WebSocket request for ${config.environmentId}" }
                }
                finished = true
            }
        }
    }

    private fun DefaultClientWebSocketSession.abort(cause: CancellationException) {
        cancel(cause)
        call.cancel(cause)
    }

    private suspend fun runSocketSession(
        attempt: WebSocketAttempt,
        socket: DefaultClientWebSocketSession,
        shellDiscovery: HostShellDiscovery,
        resolvedKodexHome: String,
    ): SessionDisconnectResult {
        val sendMutex = Mutex()
        val sessionTermination = MutableStateFlow<SessionTermination?>(null)
        val acpAdmissionOpen = MutableStateFlow(true)
        val connectionJob = currentCoroutineContext().job
        var activeGeneration: ConnectionGeneration? = null
        var currentAcpHost: ClientAgentAcpHost? = null

        suspend fun revokePendingAcpOpenings() {
            // Normal EOF can precede peer-close diagnostics and detach by a suspension.
            acpAdmissionOpen.value = false
            val generation = activeGeneration ?: return
            val host = currentAcpHost ?: return
            withContext(NonCancellable) {
                diagnoseCleanup("cancel pending ACP openings") { host.cancelOpenings(generation) }
            }
        }

        suspend fun failSend(failure: IllegalStateException) {
            if (!sessionTermination.compareAndSet(null, SessionTermination.SendFailure(failure))) return
            DaemonLogger.warn { failure.safeClientAgentCause(listOf(config.token)) }
            socket.cancel(CancellationException("WebSocket send failed", failure))
            revokePendingAcpOpenings()
        }

        val outgoing = DaemonOutgoingQueue()
        val pullLimiter = DaemonTerminalPullLimiter(MaxDaemonTerminalPulls)

        suspend fun writeEncodedText(frame: EnvironmentControlFrame, label: String) {
            try {
                val encoded = EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame)
                sendMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    socket.send(Frame.Text(encoded))
                }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                throw IllegalStateException("Could not send $label", cancelled)
            } catch (failure: Exception) {
                throw IllegalStateException("Could not send $label", failure)
            }
        }

        suspend fun sendFrame(frame: EnvironmentControlFrame) {
            writeEncodedText(frame, frame.diagnosticContext())
        }

        suspend fun sendPush(frame: EnvironmentControlFrame) {
            // The ACP host uses local send outcomes to retain failed retirement reports, release undelivered leases, and stop stalled streams.
            val isAcpTracked = frame is EnvironmentControlFrame.AcpBridgeStatePush ||
                frame is EnvironmentControlFrame.AcpLocalProbeResult ||
                frame is EnvironmentControlFrame.AcpLocalAcquireResult ||
                frame is EnvironmentControlFrame.AcpLocalPromptStageResult ||
                frame is EnvironmentControlFrame.AcpLocalPromptCancelAck ||
                frame is EnvironmentControlFrame.AcpLocalConfigWriteResult ||
                frame is EnvironmentControlFrame.AcpLocalEventChunk
            val failure = outgoing.enqueueControl(frame, awaitCompletion = isAcpTracked)
            if (failure != null) {
                currentCoroutineContext().ensureActive()
                if (failure is IllegalStateException) {
                    failSend(failure)
                    if (isAcpTracked) throw failure
                } else {
                    throw failure
                }
            }
        }

        suspend fun sendPullReply(
            callId: ExecutionCallId,
            reply: EnvironmentControlFrame.CallResult,
            isCancelled: () -> Boolean,
        ) {
            outgoing.enqueuePullReply(callId, reply, isCancelled)
        }

        var connectedAt: TimeSource.Monotonic.ValueTimeMark? = null
        val callsScope = CoroutineScope(currentCoroutineContext()).supervisorChildScope()
        var watchdog: Job? = null
        var connectionCalls: ConnectionCallRegistry? = null
        var mcpHost: ClientAgentStdioMcpHost? = null

        try {
            val hello = EnvironmentControlFrame.AgentHello(
                protocolVersion = protocolVersion,
                expectedBackendInstanceId = config.expectedBackendInstanceId,
                environmentId = config.environmentId,
                displayName = config.displayName,
                osPlatform = config.osPlatform,
                hostname = config.hostname,
                kodexHome = resolvedKodexHome,
                discoveredShells = shellDiscovery.shells,
                hostDefaultShell = shellDiscovery.hostDefaultShell,
            )
            sendFrame(hello)

            val welcome = awaitBackendWelcome(socket, attempt)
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
            if (executor.supportsHostBridges) {
                if (drainReason.value == null) {
                    mcpHost = (stdioMcpHost ?: ClientAgentStdioMcpHost(
                        daemonScope,
                        config.environmentId,
                        executor.hostUserHomeDirectory(),
                    ).also { stdioMcpHost = it }).also { host ->
                        host.attachSession(welcome.connectionGeneration, ::sendPush)
                    }
                }
                currentAcpHost = (acpHost ?: createAcpHost(daemonScope).also { acpHost = it }).also { host ->
                    host.attachSession(
                        generation = welcome.connectionGeneration,
                        sendControl = ::sendPush,
                        isAccepting = { connectionJob.isActive && sessionTermination.value == null && acpAdmissionOpen.value },
                    )
                }
            }
            val registry = ConnectionCallRegistry()
            connectionCalls = registry

            connectedAt = TimeSource.Monotonic.markNow()
            mutableState.value = ClientAgentSessionState.Connected(
                backendInstanceId = welcome.backendInstanceId,
                generation = welcome.connectionGeneration,
            )

            if (autoUpdater != null) {
                autoUpdater.onSessionConnected()
                callsScope.launch {
                    autoUpdater.awaitOnlineUpgrade(emitUpdateSummary)
                    requestShutdown(AutoUpdateDrainReason)
                }
            }

            val lastPeerActivity = PeerActivity()
            val heartbeatInterval = welcome.heartbeatIntervalMillis.coerceAtLeast(25L)
            val deadTimeout = welcome.deadTimeoutMillis.coerceAtLeast(50L)

            callsScope.launch {
                while (true) {
                    val item = outgoing.nextItemOrNull() ?: break
                    when (item) {
                        is DaemonOutboundItem.Control -> {
                            val sendFailure = try {
                                writeEncodedText(item.frame, item.frame.diagnosticContext())
                                null
                            } catch (cancelled: CancellationException) {
                                item.settled?.complete(cancelled)
                                throw cancelled
                            } catch (failure: IllegalStateException) {
                                item.settled?.complete(failure)
                                failSend(failure)
                                return@launch
                            }
                            item.settled?.complete(sendFailure)
                        }
                        is DaemonOutboundItem.PullReply -> {
                            try {
                                writeEncodedText(item.frame, item.frame.diagnosticContext())
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: IllegalStateException) {
                                failSend(failure)
                                return@launch
                            }
                        }
                    }
                }
            }

            val heartbeatJob = callsScope.launch {
                while (true) {
                    delay(heartbeatInterval)
                    outgoing.requestHeartbeat(
                        EnvironmentControlFrame.Heartbeat(
                            generation = welcome.connectionGeneration,
                            timestampEpochMillis = Clock.System.now().toEpochMilliseconds(),
                        ),
                    )
                }
            }

            watchdog = callsScope.launch {
                val pollInterval = (deadTimeout / 4L).coerceIn(20L, 1_000L)
                while (true) {
                    delay(pollInterval)
                    if (lastPeerActivity.elapsedMillis() > deadTimeout) {
                        val timeout = SessionTermination.HeartbeatTimeout("Heartbeat timeout (peer silent > ${deadTimeout}ms)")
                        if (!sessionTermination.compareAndSet(null, timeout)) return@launch
                        heartbeatJob.cancel()
                        revokePendingAcpOpenings()
                        DaemonLogger.warn {
                            "ClientAgentDaemon (${config.environmentId}) peer silent > ${deadTimeout}ms; reconnecting"
                        }
                        // A stalled writer can hold sendMutex. Close directly and force cancellation on timeout.
                        attempt.finish(socket) {
                            socket.close(CloseReason(CloseReason.Codes.GOING_AWAY, "Heartbeat timeout"))
                        }
                        return@launch
                    }
                }
            }

            try {
                for (rawFrame in socket.incoming) {
                    when (rawFrame) {
                        is Frame.Ping, is Frame.Pong -> {
                            lastPeerActivity.markNow()
                            continue
                        }
                        is Frame.Binary -> {
                            lastPeerActivity.markNow()
                            DaemonLogger.warn {
                                "Ignoring unsupported binary frame on ${config.environmentId}"
                            }
                            continue
                        }
                        is Frame.Text -> lastPeerActivity.markNow()
                        else -> continue
                    }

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
                                pullLimiter = pullLimiter,
                                sendPullReply = ::sendPullReply,
                            )
                        }
                        is EnvironmentControlFrame.CancelCall -> {
                            handleCancelCall(
                                frame = decoded,
                                activeGeneration = welcome.connectionGeneration,
                                callsScope = callsScope,
                                registry = registry,
                                onCancelPullReply = outgoing::cancelPullReply,
                            )
                        }
                        is EnvironmentControlFrame.HandshakeRejected -> {
                            stdioMcpHost?.releaseConfigurationNow()
                            throw HandshakeTerminalRejection(decoded.code, decoded.message.redactClientAgentCredentials(listOf(config.token)))
                        }
                        is EnvironmentControlFrame.McpStdioConfigSync -> mcpHost?.apply(decoded)
                        is EnvironmentControlFrame.AcpBridgeClose -> currentAcpHost?.handleClose(decoded)
                        is EnvironmentControlFrame.AcpLocalProbe -> currentAcpHost?.handleLocalProbe(decoded)
                        is EnvironmentControlFrame.AcpLocalAcquire -> currentAcpHost?.handleLocalAcquire(decoded, config.environmentId.value)
                        is EnvironmentControlFrame.AcpLocalRelease -> currentAcpHost?.handleLocalRelease(decoded)
                        is EnvironmentControlFrame.AcpLocalPromptStageChunk -> currentAcpHost?.handleLocalStageChunk(decoded)
                        is EnvironmentControlFrame.AcpLocalPromptStageAbort -> currentAcpHost?.handleLocalStageAbort(decoded)
                        is EnvironmentControlFrame.AcpLocalPromptAuthorize -> currentAcpHost?.handleLocalPromptAuthorize(decoded)
                        is EnvironmentControlFrame.AcpLocalPromptCancel -> currentAcpHost?.handleLocalPromptCancel(decoded)
                        is EnvironmentControlFrame.AcpLocalConfigWrite -> currentAcpHost?.handleLocalConfigWrite(decoded)
                        is EnvironmentControlFrame.AcpLocalEventAck -> currentAcpHost?.handleLocalEventAck(decoded)
                        is EnvironmentControlFrame.AgentDraining -> {
                            if (decoded.generation == welcome.connectionGeneration) {
                                val reason = decoded.reason?.redactClientAgentCredentials(listOf(config.token))
                                return SessionDisconnectResult(
                                    reason = if (reason.isNullOrBlank()) "Backend draining" else "Backend draining: $reason",
                                    connectedUptimeMillis = connectedAt.elapsedNow().inWholeMilliseconds,
                                )
                            }
                        }
                        is EnvironmentControlFrame.AgentHello,
                        is EnvironmentControlFrame.BackendWelcome,
                        is EnvironmentControlFrame.CallResult,
                        is EnvironmentControlFrame.McpStdioStatePush,
                        is EnvironmentControlFrame.AcpBridgeStatePush,
                        is EnvironmentControlFrame.AcpLocalProbeResult,
                        is EnvironmentControlFrame.AcpLocalAcquireResult,
                        is EnvironmentControlFrame.AcpLocalPromptStageResult,
                        is EnvironmentControlFrame.AcpLocalPromptCancelAck,
                        is EnvironmentControlFrame.AcpLocalConfigWriteResult,
                        is EnvironmentControlFrame.AcpLocalEventChunk,
                        -> Unit
                    }
                }
            } finally {
                revokePendingAcpOpenings()
            }
            currentCoroutineContext().ensureActive()
            val uptime = connectedAt.elapsedNow().inWholeMilliseconds
            when (val termination = sessionTermination.value) {
                is SessionTermination.SendFailure -> throw termination.failure
                is SessionTermination.HeartbeatTimeout ->
                    return SessionDisconnectResult(termination.reason, connectedUptimeMillis = uptime)
                null -> Unit
            }
            val close = attempt.awaitPeerClose(socket)
            return SessionDisconnectResult(
                reason = close?.diagnostic() ?: "WebSocket receive channel closed without a close status",
                superseded = close.isSuperseded(),
                connectedUptimeMillis = uptime,
            )
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is HandshakeTerminalRejection) throw failure
            val uptime = connectedAt?.elapsedNow()?.inWholeMilliseconds
            val error = when (val termination = sessionTermination.value) {
                is SessionTermination.SendFailure -> termination.failure
                is SessionTermination.HeartbeatTimeout ->
                    return SessionDisconnectResult(termination.reason, connectedUptimeMillis = uptime)
                null -> failure
            }
            // A failed send can race a peer Close. Prefer an available frame, never wait on error.
            val close = if (socket.closeReason.isCompleted) {
                try {
                    socket.closeReason.await()
                } catch (closeFailure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (closeFailure !== error) error.addSuppressed(closeFailure)
                    null
                }
            } else null
            val cause = if (close == null) error else IllegalStateException(close.diagnostic(), error)
            if (activeGeneration == null) throw cause
            return SessionDisconnectResult(connectionError(cause), close.isSuperseded(), uptime)
        } finally {
            withContext(NonCancellable) {
                outgoing.close(CancellationException("WebSocket session closed"))
                revokePendingAcpOpenings()
                callsScope.cancel()
                // Only the reader may continue shutdown after taking it back from the watchdog.
                watchdog?.join()
                val draining = drainReason.value
                attempt.finish(socket) {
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
                    } else if (sessionTermination.value !is SessionTermination.HeartbeatTimeout) {
                        diagnoseCleanup("close WebSocket") { socket.close() }
                    }
                }
                callsScope.cancelAndJoin()
                if (activeGeneration != null) {
                    diagnoseCleanup("detach stdio MCP session") { mcpHost?.detachSession(activeGeneration) }
                    diagnoseCleanup("detach ACP session") { currentAcpHost?.detachSession(activeGeneration) }
                }
                connectionCalls?.clear()
                diagnoseCleanup("cancel transient in-flight calls") { executor.cancelInFlightCalls() }
            }
        }
    }

    private suspend fun awaitBackendWelcome(
        socket: DefaultClientWebSocketSession,
        attempt: WebSocketAttempt,
    ): EnvironmentControlFrame.BackendWelcome = try {
        withTimeout(HandshakeTimeoutMillis) {
            for (frame in socket.incoming) {
                if (frame is Frame.Ping || frame is Frame.Pong) continue
                if (frame !is Frame.Text) {
                    throw IllegalStateException("Unexpected ${frame::class.simpleName} frame before BackendWelcome")
                }
                val parsed = try {
                    decodeDaemonControlFrame(frame.readText())
                } catch (failure: Exception) {
                    throw IllegalStateException("Invalid control frame before BackendWelcome", failure)
                }
                return@withTimeout when (parsed) {
                    is EnvironmentControlFrame.BackendWelcome -> parsed
                    is EnvironmentControlFrame.HandshakeRejected -> {
                        stdioMcpHost?.releaseConfigurationNow()
                        throw HandshakeTerminalRejection(parsed.code, parsed.message.redactClientAgentCredentials(listOf(config.token)))
                    }
                    else -> {
                        throw IllegalStateException("Expected BackendWelcome or HandshakeRejected, got ${parsed.diagnosticContext()}")
                    }
                }
            }
            val close = attempt.awaitPeerClose(socket)?.diagnostic() ?: "WebSocket receive channel closed without a close status"
            throw IllegalStateException("$close before BackendWelcome was received")
        }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw IllegalStateException("Timed out waiting for BackendWelcome", timeout)
    }

    private fun CloseReason?.isSuperseded(): Boolean =
        this?.code == CloseReason.Codes.GOING_AWAY.code && message == DisconnectReason.GenerationSuperseded.name

    private fun CloseReason.diagnostic(): String {
        val reason = message.redactClientAgentCredentials(listOf(config.token))
        return "WebSocket closed (code $code)" + if (reason.isBlank()) "" else ": $reason"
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
    internal suspend fun handleDispatchCall(
        frame: EnvironmentControlFrame.DispatchCall,
        activeGeneration: ConnectionGeneration,
        callsScope: CoroutineScope,
        registry: ConnectionCallRegistry,
        mcpHost: ClientAgentStdioMcpHost?,
        sendFrame: suspend (EnvironmentControlFrame) -> Unit,
        pullLimiter: DaemonTerminalPullLimiter? = null,
        sendPullReply: (suspend (ExecutionCallId, EnvironmentControlFrame.CallResult, () -> Boolean) -> Unit)? = null,
    ): Job? {
        if (frame.generation != activeGeneration) {
            DaemonLogger.warn {
                "Ignoring DispatchCall ${frame.callId} for stale generation ${frame.generation} (active=$activeGeneration)"
            }
            return null
        }

        val isTerminalPull = frame.operation is EnvironmentOperation.ReadTerminalOutput
        if (isTerminalPull && pullLimiter != null && !pullLimiter.tryAcquire()) {
            sendFrame(
                EnvironmentControlFrame.CallResult(
                    frame.callId,
                    activeGeneration,
                    EnvironmentCallOutcome.ToolError(
                        message = "Daemon terminal output pull capacity exhausted.",
                        code = TerminalOutputPullError.Busy,
                    ),
                ),
            )
            return null
        }

        val handle = ActiveCallHandle()
        if (!registry.tryAdmit(frame.callId, handle)) {
            if (isTerminalPull) pullLimiter?.release()
            DaemonLogger.warn {
                "Ignoring already active DispatchCall ${frame.callId} in generation $activeGeneration"
            }
            return null
        }

        // Capture SessionBinding, HostedServer slot, and coalesced attempt before scheduling.
        val admittedMcpCall: AdmittedMcpCall<EnvironmentOperationResult>? = when (val operation = frame.operation) {
            is EnvironmentOperation.McpCallTool -> mcpHost?.admitToolCall(operation)
            is EnvironmentOperation.McpReconnect -> mcpHost?.admitReconnect(operation)
            else -> null
        }

        // Run the cancellation/registry path even if CancelCall arrives before the job is scheduled.
        val job = try {
            callsScope.launch(start = CoroutineStart.ATOMIC) {
                suspend fun deliver(outcome: EnvironmentCallOutcome) {
                    var reply = EnvironmentControlFrame.CallResult(frame.callId, activeGeneration, outcome)
                    if (frame.operation is EnvironmentOperation.RunOneShotCommand &&
                        outcome is EnvironmentCallOutcome.ToolError &&
                        outcome.message.length.toLong() + outcome.code.orEmpty().length > MaxOneShotOutputBytes
                    ) {
                        // Short diagnostics fit even fully escaped. Measure the rest after redaction.
                        val encoded = EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), reply)
                        if (encoded.length > DefaultEnvironmentMaxFrameBytes || encoded.encodeToByteArray().size > DefaultEnvironmentMaxFrameBytes) {
                            reply = reply.copy(outcome = EnvironmentCallOutcome.ToolError("One-shot diagnostic exceeds frame limit"))
                        }
                    }
                    ensureActive()
                    if (handle.cancelledByBackend) return
                    if (isTerminalPull && sendPullReply != null) {
                        sendPullReply(frame.callId, reply) { handle.cancelledByBackend }
                    } else {
                        sendFrame(reply)
                    }
                }

                try {
                    ensureActive()
                    val effectiveInjectedEnv = if (
                        frame.operation is EnvironmentOperation.SpawnTerminal ||
                        frame.operation is EnvironmentOperation.InvokeEnvironmentHook
                    ) {
                        buildClientAgentShellEnvironment(
                            frameInjectedEnv = frame.injectedEnv,
                            backendUrl = config.backendUrl,
                            allowInsecureLoopback = config.allowInsecureLoopback,
                            osPlatform = config.osPlatform,
                            executableDir = fixedCliDirectory,
                            hostPath = environmentVariable("PATH"),
                        )
                    } else {
                        frame.injectedEnv
                    }
                    val result = when (val operation = frame.operation) {
                        is EnvironmentOperation.McpCallTool,
                        is EnvironmentOperation.McpReconnect,
                        -> {
                            val admitted = admittedMcpCall ?: error("Stdio MCP requires an active control session.")
                            admitted.execute()
                        }
                        is EnvironmentOperation.ReadTerminalOutput -> {
                            withTimeout(TerminalOutputPullTimeoutMillis) {
                                executor.execute(
                                    callId = frame.callId,
                                    agentId = frame.agentId,
                                    operation = operation,
                                    injectedEnv = effectiveInjectedEnv,
                                )
                            }
                        }
                        else -> executor.execute(
                            callId = frame.callId,
                            agentId = frame.agentId,
                            operation = operation,
                            injectedEnv = effectiveInjectedEnv,
                        )
                    }
                    deliver(EnvironmentCallOutcome.Succeeded(result))
                } catch (timeout: TimeoutCancellationException) {
                    if (isTerminalPull && !handle.cancelledByBackend) {
                        ensureActive()
                        deliver(
                            EnvironmentCallOutcome.ToolError(
                                message = "Terminal output pull timed out on daemon.",
                                code = TerminalOutputPullError.Unavailable,
                            ),
                        )
                    } else if (handle.cancelledByBackend) {
                        withContext(NonCancellable) {
                            diagnoseCleanup("cancel call ${frame.callId}") { executor.cancelCall(frame.callId) }
                        }
                    } else {
                        throw timeout
                    }
                } catch (cancelled: CancellationException) {
                    if (handle.cancelledByBackend) {
                        withContext(NonCancellable) {
                            diagnoseCleanup("cancel call ${frame.callId}") { executor.cancelCall(frame.callId) }
                        }
                    } else {
                        throw cancelled
                    }
                } catch (failure: Throwable) {
                    if (failure is Error) throw failure
                    deliver(
                        EnvironmentCallOutcome.ToolError(
                            message = failure.safeClientAgentCause(
                                listOf(config.token) + frame.injectedEnv.filterKeys(::isClientAgentCredentialKey).values,
                            ),
                            code = (failure as? ClientAgentToolException)?.code,
                        ),
                    )
                } finally {
                    if (isTerminalPull) pullLimiter?.release()
                    withContext(NonCancellable) {
                        admittedMcpCall?.abortIfUnused()
                        registry.markCompleted(frame.callId, handle)
                    }
                }
            }
        } catch (failure: Throwable) {
            if (isTerminalPull) pullLimiter?.release()
            admittedMcpCall?.abortIfUnused()
            registry.markCompleted(frame.callId, handle)
            throw failure
        }
        handle.jobReady.complete(job)
        return job
    }

    @OptIn(DelicateCoroutinesApi::class)
    internal suspend fun handleCancelCall(
        frame: EnvironmentControlFrame.CancelCall,
        activeGeneration: ConnectionGeneration,
        callsScope: CoroutineScope,
        registry: ConnectionCallRegistry,
        onCancelPullReply: ((ExecutionCallId) -> Unit)? = null,
    ): Job? {
        if (frame.generation != activeGeneration) return null
        val handle = registry.findActive(frame.callId)
        if (handle != null) {
            handle.cancelledByBackend = true
            onCancelPullReply?.invoke(frame.callId)
            val job = handle.jobReady.await()
            job.cancel(CancellationException(frame.reason ?: "Cancelled by backend"))
        } else {
            onCancelPullReply?.invoke(frame.callId)
        }
        return callsScope.launch(start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) {
                diagnoseCleanup("cancel call ${frame.callId}") { executor.cancelCall(frame.callId) }
            }
        }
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

internal class ConnectionCallRegistry {
    private val mutex = Mutex()
    private val activeJobs = linkedMapOf<ExecutionCallId, ActiveCallHandle>()

    suspend fun tryAdmit(callId: ExecutionCallId, handle: ActiveCallHandle): Boolean = mutex.withLock {
        if (callId in activeJobs) return@withLock false
        activeJobs[callId] = handle
        true
    }

    suspend fun findActive(callId: ExecutionCallId): ActiveCallHandle? = mutex.withLock {
        activeJobs[callId]
    }

    suspend fun markCompleted(callId: ExecutionCallId, handle: ActiveCallHandle) {
        mutex.withLock {
            if (activeJobs[callId] === handle) {
                activeJobs.remove(callId)
            }
        }
    }

    suspend fun clear() {
        mutex.withLock {
            activeJobs.clear()
        }
    }
}

internal class ActiveCallHandle {
    val jobReady: CompletableDeferred<Job> = CompletableDeferred()

    @Volatile
    var cancelledByBackend: Boolean = false
}

@OptIn(ExperimentalAtomicApi::class)
internal class DaemonTerminalPullLimiter(private val maxConcurrent: Int) {
    private val active = AtomicInt(0)

    fun tryAcquire(): Boolean {
        while (true) {
            val current = active.load()
            if (current >= maxConcurrent) return false
            if (active.compareAndSet(current, current + 1)) return true
        }
    }

    fun release() {
        while (true) {
            val current = active.load()
            if (current <= 0) return
            if (active.compareAndSet(current, current - 1)) return
        }
    }
}

internal sealed interface DaemonOutboundItem {
    class Control(
        val frame: EnvironmentControlFrame,
        val settled: CompletableDeferred<Throwable?>? = null,
    ) : DaemonOutboundItem

    class PullReply(
        val callId: ExecutionCallId,
        val frame: EnvironmentControlFrame.CallResult,
    ) : DaemonOutboundItem
}

/**
 * Single-writer outbound queue for Daemon WebSocket sessions:
 * heartbeat > normal/ACP control (preserving FIFO across ACP frames) > cancellable terminal pull replies.
 */
internal class DaemonOutgoingQueue(
    private val maxPullReplies: Int = MaxDaemonTerminalPulls,
) {
    private val lock = SynchronizedObject()
    private val wakeup = Channel<Unit>(Channel.CONFLATED)
    private var heartbeat: EnvironmentControlFrame.Heartbeat? = null
    private val controlQueue = ArrayDeque<DaemonOutboundItem.Control>()
    private val pullReplies = LinkedHashMap<ExecutionCallId, EnvironmentControlFrame.CallResult>()
    private var closed = false

    fun requestHeartbeat(frame: EnvironmentControlFrame.Heartbeat) {
        val wake = synchronized(lock) {
            if (closed) false else {
                heartbeat = frame
                true
            }
        }
        if (wake) wakeup.trySend(Unit)
    }

    suspend fun enqueueControl(frame: EnvironmentControlFrame, awaitCompletion: Boolean): Throwable? {
        val settled = if (awaitCompletion) CompletableDeferred<Throwable?>() else null
        val accepted = synchronized(lock) {
            if (closed) false else {
                controlQueue.addLast(DaemonOutboundItem.Control(frame, settled))
                true
            }
        }
        if (!accepted) return CancellationException("WebSocket outgoing queue closed")
        wakeup.trySend(Unit)
        return settled?.await()
    }

    fun enqueuePullReply(
        callId: ExecutionCallId,
        frame: EnvironmentControlFrame.CallResult,
        isCancelled: () -> Boolean,
    ): Boolean {
        val accepted = synchronized(lock) {
            if (closed || isCancelled()) return@synchronized false
            if (callId !in pullReplies && pullReplies.size >= maxPullReplies) return@synchronized false
            pullReplies[callId] = frame
            true
        }
        if (accepted) wakeup.trySend(Unit)
        return accepted
    }

    fun cancelPullReply(callId: ExecutionCallId): Boolean = synchronized(lock) {
        pullReplies.remove(callId) != null
    }

    suspend fun nextItemOrNull(): DaemonOutboundItem? {
        while (true) {
            currentCoroutineContext().ensureActive()
            var next: DaemonOutboundItem? = null
            val isClosed = synchronized(lock) {
                val hb = heartbeat
                when {
                    hb != null -> {
                        heartbeat = null
                        next = DaemonOutboundItem.Control(hb)
                    }
                    controlQueue.isNotEmpty() -> {
                        next = controlQueue.removeFirst()
                    }
                    pullReplies.isNotEmpty() -> {
                        val iterator = pullReplies.entries.iterator()
                        val entry = iterator.next()
                        // Kotlin/Native invalidates the entry when the iterator removes it.
                        next = DaemonOutboundItem.PullReply(entry.key, entry.value)
                        iterator.remove()
                    }
                }
                closed && next == null
            }
            if (next != null) return next
            if (isClosed) return null
            if (wakeup.receiveCatching().isClosed) return null
        }
    }

    fun close(cause: Throwable) {
        val waiters = mutableListOf<CompletableDeferred<Throwable?>>()
        synchronized(lock) {
            if (closed) return
            closed = true
            heartbeat = null
            for (item in controlQueue) item.settled?.let(waiters::add)
            controlQueue.clear()
            pullReplies.clear()
        }
        waiters.forEach { it.complete(cause) }
        wakeup.close()
    }
}

private sealed interface SessionTermination {
    class SendFailure(val failure: IllegalStateException) : SessionTermination
    class HeartbeatTimeout(val reason: String) : SessionTermination
}

private class PeerActivity {
    private val origin = TimeSource.Monotonic.markNow()

    @Volatile
    private var lastElapsedMillis = 0L

    fun markNow() {
        lastElapsedMillis = origin.elapsedNow().inWholeMilliseconds
    }

    fun elapsedMillis(): Long = origin.elapsedNow().inWholeMilliseconds - lastElapsedMillis
}

private class SessionDisconnectResult(
    val reason: String,
    val superseded: Boolean = false,
    val connectedUptimeMillis: Long? = null,
)

internal class SupersededReconnectPolicy(
    baseDelayMillis: Long,
    private val sample: (LongRange) -> Long = { it.random() },
) {
    private val base = baseDelayMillis.coerceAtLeast(1L)
    private val cap = maxOf(base, 60_000L)
    // A peer backing off at the cap must not look like a stable connection.
    private val stableResetWindow = if (cap > (Long.MAX_VALUE - 30_000L) / 2L) {
        Long.MAX_VALUE
    } else {
        maxOf(cap * 2L + 30_000L, 150_000L)
    }
    private var ceiling = base
    var consecutiveSuperseded: Long = 0L
        private set

    fun nextDelayMillis(superseded: Boolean, connectedUptimeMillis: Long?): Long {
        if (connectedUptimeMillis != null && connectedUptimeMillis >= stableResetWindow) {
            consecutiveSuperseded = 0L
            ceiling = base
        }
        if (!superseded) return base
        if (consecutiveSuperseded < Long.MAX_VALUE) consecutiveSuperseded++
        if (consecutiveSuperseded == 1L) return base
        ceiling = if (ceiling > cap - ceiling) cap else ceiling * 2L
        return sample(maxOf(base, ceiling / 2L)..ceiling)
    }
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
    is EnvironmentControlFrame.AcpLocalProbe -> "AcpLocalProbe (generation=$generation, probeId=$probeId)"
    is EnvironmentControlFrame.AcpLocalProbeResult -> "AcpLocalProbeResult (generation=$generation, probeId=$probeId)"
    is EnvironmentControlFrame.AcpLocalAcquire -> "AcpLocalAcquire (agent=${target.call.agentId}, generation=${target.call.generation}, callId=${target.call.callId})"
    is EnvironmentControlFrame.AcpLocalRelease -> "AcpLocalRelease (agent=${call.agentId}, generation=${call.generation}, callId=${call.callId}, retireAfterUse=$retireAfterUse)"
    is EnvironmentControlFrame.AcpLocalAcquireResult -> "AcpLocalAcquireResult (agent=${call.agentId}, generation=${call.generation}, callId=${call.callId})"
    is EnvironmentControlFrame.AcpLocalPromptStageChunk -> "AcpLocalPromptStageChunk (agent=${call.agentId}, callId=${call.callId}, stageId=$stageId, chunkSeq=$chunkSeq)"
    is EnvironmentControlFrame.AcpLocalPromptStageAbort -> "AcpLocalPromptStageAbort (agent=${call.agentId}, callId=${call.callId}, stageId=$stageId)"
    is EnvironmentControlFrame.AcpLocalPromptStageResult -> "AcpLocalPromptStageResult (agent=${call.agentId}, callId=${call.callId}, stageId=${outcome.stageId})"
    is EnvironmentControlFrame.AcpLocalPromptAuthorize -> "AcpLocalPromptAuthorize (agent=${authorization.binding.call.agentId}, callId=${authorization.binding.call.callId}, stageId=${authorization.stageId}, step=${authorization.step.index}, kind=${authorization.step.kind})"
    is EnvironmentControlFrame.AcpLocalPromptCancel -> "AcpLocalPromptCancel (agent=${binding.call.agentId}, callId=${binding.call.callId}, cancelSeq=$cancelSeq, fenced=$cancelUnfencedConfirmed)"
    is EnvironmentControlFrame.AcpLocalPromptCancelAck -> "AcpLocalPromptCancelAck (agent=${call.agentId}, callId=${call.callId}, cancelSeq=$cancelSeq, status=$status)"
    is EnvironmentControlFrame.AcpLocalConfigWrite -> "AcpLocalConfigWrite (agent=${binding.call.agentId}, callId=${binding.call.callId}, opId=$opId, configId=$configId)"
    is EnvironmentControlFrame.AcpLocalConfigWriteResult -> "AcpLocalConfigWriteResult (agent=${call.agentId}, callId=${call.callId}, opId=$opId)"
    is EnvironmentControlFrame.AcpLocalEventChunk -> "AcpLocalEventChunk (agent=${call.agentId}, callId=${call.callId}, eventSeq=$eventSeq, chunkSeq=$chunkSeq, terminal=$terminal)"
    is EnvironmentControlFrame.AcpLocalEventAck -> "AcpLocalEventAck (agent=${call.agentId}, callId=${call.callId}, ackedChunks=$ackedChunks)"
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

private val ClientTokenInDiagnostic =
    Regex("""\b(?:kdx_(?:cli_)?[A-Za-z0-9_-]{43}|kdex_enr_[A-Za-z0-9_-]{32})(?![A-Za-z0-9_-])""")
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
    allowInsecureLoopback: Boolean = false,
): Map<String, String> = buildMap {
    putAll(frameInjectedEnv)
    remove(AllowInsecureLoopbackEnvironmentVariable)
    if ("KODEX_BACKEND_TOKEN" in frameInjectedEnv) {
        httpBaseUrlFromAgentBackendUrl(backendUrl)?.let { derived ->
            put("KODEX_BACKEND_URL", derived)
            if (allowInsecureLoopback && derived.startsWith("http://")) {
                put(AllowInsecureLoopbackEnvironmentVariable, "1")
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

internal fun httpBaseUrlFromAgentBackendUrl(backendUrl: String): String? =
    runCatching {
        parseNormalizedBackendEndpoint(
            rawUrl = backendUrl,
            stripAgentConnectSuffix = true,
        ).httpBaseUrl
    }.getOrNull()

private val DaemonLogger = KotlinLogging.logger {}
internal const val AutoUpdateDrainReason = "auto-update"
private const val ConnectTimeoutMillis: Long = 10_000L
private const val HandshakeTimeoutMillis: Long = 15_000L
private const val ShellDiscoveryTimeoutMillis: Long = 15_000L
private const val SocketShutdownTimeoutMillis: Long = 1_000L
