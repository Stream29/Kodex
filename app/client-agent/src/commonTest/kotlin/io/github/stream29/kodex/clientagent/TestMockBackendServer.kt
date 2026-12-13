package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.AgentFileTransferPathPrefix
import io.github.stream29.kodex.env.protocol.AgentTerminalReportPathPrefix
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.MaxTerminalReportDecodedBytes
import io.github.stream29.kodex.env.protocol.TerminalReportConflictResponse
import io.github.stream29.kodex.env.protocol.TerminalReportExitCodeHeader
import io.github.stream29.kodex.env.protocol.TerminalReportOffsetHeader
import io.github.stream29.kodex.env.protocol.TerminalReportResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.default
import io.github.stream29.kodex.utils.shellclient.toResolvedSpec
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.decompressBlockSuspending
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.readAvailable
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.io.readByteArray
import kotlin.random.Random

internal const val TestDaemonProtocolVersion = "1.2.3-test"

internal expect val mockWsServerSupportsFragmentedBinary: Boolean

internal data class ConnectedAgentSnapshot(
    val environmentId: EnvironmentId,
    val generation: ConnectionGeneration,
    val authorizationHeader: String?,
    val hello: EnvironmentControlFrame.AgentHello,
    val session: DefaultWebSocketServerSession,
)

internal data class MockTerminalExit(
    val exitCode: Int,
    val output: String,
)

internal class CapturedTerminalReport(
    val offset: ULong,
    val rawBytes: ByteArray,
    val wireBytesSize: Int,
    val contentType: String?,
    val contentEncoding: String?,
    val exitCode: Int?,
    val authorizationHeader: String?,
)

private class MockTerminalState {
    var buffer: ByteArray = ByteArray(0)
    var totalBytes: ULong = 0uL
    var exitCode: Int? = null
    var gone: Boolean = false
    var transientFailuresRemaining: Int = 0
    var injectedRejectionStatus: HttpStatusCode? = null
    val reports: MutableList<CapturedTerminalReport> = mutableListOf()
    val authHeaders: MutableList<String?> = mutableListOf()
    val exitDeferred: CompletableDeferred<MockTerminalExit> = CompletableDeferred()
    val reportNotifications: Channel<CapturedTerminalReport> = Channel(Channel.UNLIMITED)
}

internal class MockBackendWsServer(
    val backendInstanceId: BackendInstanceId = BackendInstanceId("backend-test-instance"),
    val heartbeatIntervalMillis: Long = 100L,
    val deadTimeoutMillis: Long = 10_000L,
    private val manifestHandler: (suspend (RoutingCall) -> Unit)? = null,
    private val httpUpgradeRejection: HttpStatusCode? = null,
    private val welcomeProtocolVersion: String = TestDaemonProtocolVersion,
    private val getFile: (suspend (RoutingCall) -> Unit)? = null,
    private val putFile: (suspend (RoutingCall) -> Unit)? = null,
    private val handshakeDecider: (
        authorizationHeader: String?,
        hello: EnvironmentControlFrame.AgentHello,
    ) -> HandshakeErrorCode? = { _, _ -> null },
) : AutoCloseable {
    private val stateMutex = Mutex()
    private val generations = mutableMapOf<EnvironmentId, Long>()
    private val activeConnections = mutableMapOf<EnvironmentId, ConnectedAgentSnapshot>()
    private val connectionAttempts = mutableMapOf<EnvironmentId, Int>()
    private val connectionNotifications = Channel<ConnectedAgentSnapshot>(Channel.UNLIMITED)
    private val heartbeats = mutableMapOf<EnvironmentId, Channel<EnvironmentControlFrame.Heartbeat>>()
    private val drainings = mutableMapOf<EnvironmentId, Channel<EnvironmentControlFrame.AgentDraining>>()
    private val mcpPushes = mutableMapOf<EnvironmentId, Channel<EnvironmentControlFrame.McpStdioStatePush>>()
    private val acpStates = mutableMapOf<EnvironmentId, Channel<EnvironmentControlFrame.AcpBridgeStatePush>>()
    private val acpBinaryFrames = mutableMapOf<EnvironmentId, Channel<ByteArray>>()
    private val callResults = mutableMapOf<ExecutionCallId, CompletableDeferred<EnvironmentControlFrame.CallResult>>()
    private val terminals = mutableMapOf<EnvironmentTerminalRef, MockTerminalState>()

    private val server: EmbeddedServer<*, *> = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        install(WebSockets) {
            maxFrameSize = 32L * 1024L * 1024L
        }
        routing {
            if (getFile != null) get("$AgentFileTransferPathPrefix/{transferId}") { getFile.invoke(call) }
            if (putFile != null) put("$AgentFileTransferPathPrefix/{transferId}") { putFile.invoke(call) }
            if (manifestHandler != null) {
                get(EnvironmentCliManifestPath) { manifestHandler.invoke(call) }
            }
            post("$AgentTerminalReportPathPrefix/{ref}/report") {
                val rawRef = call.parameters["ref"].orEmpty()
                if (!EnvironmentTerminalRef.isValid(rawRef)) {
                    call.respond(HttpStatusCode.BadRequest)
                    return@post
                }
                val ref = EnvironmentTerminalRef(rawRef)
                val auth = call.request.headers[HttpHeaders.Authorization]
                val contentTypeHeader = call.request.headers[HttpHeaders.ContentType]
                val contentEncodingHeader = call.request.headers[HttpHeaders.ContentEncoding]

                val wireBytes = readCallBodyBytes(call)

                val injectedStatus = stateMutex.withLock {
                    terminals.getOrPut(ref) { MockTerminalState() }.injectedRejectionStatus
                }
                if (injectedStatus != null) {
                    val captured = CapturedTerminalReport(
                        offset = call.request.headers[TerminalReportOffsetHeader]?.trim()?.toULongOrNull() ?: 0uL,
                        rawBytes = wireBytes,
                        wireBytesSize = wireBytes.size,
                        contentType = contentTypeHeader,
                        contentEncoding = contentEncodingHeader,
                        exitCode = call.request.headers[TerminalReportExitCodeHeader]?.trim()?.toIntOrNull(),
                        authorizationHeader = auth,
                    )
                    stateMutex.withLock {
                        val state = terminals.getOrPut(ref) { MockTerminalState() }
                        state.authHeaders += auth
                        state.reports += captured
                        state.reportNotifications.trySend(captured)
                    }
                    call.respondText("""{"error":"injected ${injectedStatus.value}"}""", ContentType.Application.Json, injectedStatus)
                    return@post
                }

                if (contentTypeHeader?.substringBefore(';')?.trim()?.lowercase() != "application/octet-stream") {
                    call.respondText("""{"error":"unsupported content type"}""", ContentType.Application.Json, HttpStatusCode.UnsupportedMediaType)
                    return@post
                }
                val offset = call.request.headers[TerminalReportOffsetHeader]?.trim()?.toULongOrNull()
                if (offset == null) {
                    call.respondText("""{"error":"invalid offset header"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                    return@post
                }
                val exitCodeHeader = call.request.headers[TerminalReportExitCodeHeader]
                val exitCode = if (exitCodeHeader == null) {
                    null
                } else {
                    exitCodeHeader.trim().toIntOrNull() ?: run {
                        call.respondText("""{"error":"invalid exit code header"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                        return@post
                    }
                }
                val delta = when (contentEncodingHeader?.trim()?.lowercase()) {
                    null, "identity" -> wireBytes
                    "gzip" -> decompressBlockSuspending(wireBytes, ZlibFormat.Gzip, MaxTerminalReportDecodedBytes)
                    else -> {
                        call.respondText("""{"error":"unsupported encoding"}""", ContentType.Application.Json, HttpStatusCode.UnsupportedMediaType)
                        return@post
                    }
                }
                val captured = CapturedTerminalReport(
                    offset = offset,
                    rawBytes = delta,
                    wireBytesSize = wireBytes.size,
                    contentType = contentTypeHeader,
                    contentEncoding = contentEncodingHeader,
                    exitCode = exitCode,
                    authorizationHeader = auth,
                )

                val (status, json) = stateMutex.withLock {
                    val state = terminals.getOrPut(ref) { MockTerminalState() }
                    state.authHeaders += auth
                    state.reports += captured
                    if (state.transientFailuresRemaining > 0) {
                        state.transientFailuresRemaining -= 1
                        return@withLock HttpStatusCode.ServiceUnavailable to """{"error":"injected transient error"}"""
                    }
                    if (state.gone) {
                        return@withLock HttpStatusCode.Gone to """{"error":"gone"}"""
                    }
                    if (state.exitCode != null) {
                        if (exitCode != null) {
                            return@withLock HttpStatusCode.OK to EnvironmentControlJson.encodeToString(
                                TerminalReportResponse.serializer(),
                                TerminalReportResponse(state.totalBytes, 60L),
                            )
                        }
                        return@withLock HttpStatusCode.Gone to """{"error":"already exited"}"""
                    }
                    if (offset > state.totalBytes) {
                        return@withLock HttpStatusCode.Conflict to EnvironmentControlJson.encodeToString(
                            TerminalReportConflictResponse.serializer(),
                            TerminalReportConflictResponse("offset ahead", state.totalBytes),
                        )
                    }
                    val end = offset + delta.size.toULong()
                    if (end > state.totalBytes) {
                        val skip = (state.totalBytes - offset).toInt()
                        val fresh = delta.copyOfRange(skip, delta.size)
                        state.buffer = state.buffer + fresh
                        state.totalBytes = end
                    }
                    if (exitCode != null) {
                        state.exitCode = exitCode
                        state.exitDeferred.complete(MockTerminalExit(exitCode, state.buffer.decodeToString()))
                    }
                    state.reportNotifications.trySend(captured)
                    HttpStatusCode.OK to EnvironmentControlJson.encodeToString(
                        TerminalReportResponse.serializer(),
                        TerminalReportResponse(state.totalBytes, 60L),
                    )
                }
                call.respondText(json, ContentType.Application.Json, status)
            }
            if (httpUpgradeRejection != null) {
                get(AgentConnectWebSocketPath) { call.respond(httpUpgradeRejection) }
                return@routing
            }
            webSocket(AgentConnectWebSocketPath) {
                val authHeader = call.request.headers[HttpHeaders.Authorization]
                val firstFrame = incoming.receive() as? Frame.Text ?: return@webSocket
                val hello = EnvironmentControlJson.decodeFromString(
                    EnvironmentControlFrame.serializer(),
                    firstFrame.readText(),
                ) as? EnvironmentControlFrame.AgentHello ?: return@webSocket

                stateMutex.withLock {
                    connectionAttempts[hello.environmentId] = (connectionAttempts[hello.environmentId] ?: 0) + 1
                }

                val rejectionCode = handshakeDecider(authHeader, hello)
                if (rejectionCode != null) {
                    val rejected = EnvironmentControlFrame.HandshakeRejected(
                        code = rejectionCode,
                        message = "Rejected for test: $rejectionCode",
                    )
                    send(Frame.Text(EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), rejected)))
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, rejectionCode.name))
                    return@webSocket
                }

                val generation = stateMutex.withLock {
                    val next = (generations[hello.environmentId] ?: 0L) + 1L
                    generations[hello.environmentId] = next
                    ConnectionGeneration(next)
                }

                val welcome = EnvironmentControlFrame.BackendWelcome(
                    protocolVersion = welcomeProtocolVersion,
                    backendInstanceId = backendInstanceId,
                    environmentId = hello.environmentId,
                    connectionGeneration = generation,
                    heartbeatIntervalMillis = heartbeatIntervalMillis,
                    deadTimeoutMillis = deadTimeoutMillis,
                )
                send(Frame.Text(EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), welcome)))

                val snapshot = ConnectedAgentSnapshot(
                    environmentId = hello.environmentId,
                    generation = generation,
                    authorizationHeader = authHeader,
                    hello = hello,
                    session = this,
                )
                stateMutex.withLock {
                    activeConnections[hello.environmentId] = snapshot
                }
                connectionNotifications.trySend(snapshot)

                try {
                    for (frame in incoming) {
                        when (frame) {
                            is Frame.Binary -> {
                                acpBinaryChannel(hello.environmentId).trySend(frame.data.copyOf())
                            }
                            is Frame.Text -> {
                                val decoded = EnvironmentControlJson.decodeFromString(
                                    EnvironmentControlFrame.serializer(),
                                    frame.readText(),
                                )
                                when (decoded) {
                                    is EnvironmentControlFrame.Heartbeat -> {
                                        heartbeatChannel(hello.environmentId).trySend(decoded)
                                    }
                                    is EnvironmentControlFrame.AgentDraining -> {
                                        drainingChannel(hello.environmentId).trySend(decoded)
                                    }
                                    is EnvironmentControlFrame.CallResult -> {
                                        resultDeferred(decoded.callId).complete(decoded)
                                    }
                                    is EnvironmentControlFrame.McpStdioStatePush -> {
                                        mcpPushChannel(hello.environmentId).trySend(decoded)
                                    }
                                    is EnvironmentControlFrame.AcpBridgeStatePush -> {
                                        acpStateChannel(hello.environmentId).trySend(decoded)
                                    }
                                    else -> Unit
                                }
                            }
                            else -> Unit
                        }
                    }
                } finally {
                    stateMutex.withLock {
                        if (activeConnections[hello.environmentId]?.generation == generation) {
                            activeConnections.remove(hello.environmentId)
                        }
                    }
                }
            }
        }
    }

    suspend fun start(): String {
        server.start(wait = false)
        val port = server.engine.resolvedConnectors().single().port
        return "http://127.0.0.1:$port"
    }

    suspend fun awaitConnection(
        environmentId: EnvironmentId,
        expectedGeneration: ConnectionGeneration? = null,
        timeoutMillis: Long = 10_000L,
    ): ConnectedAgentSnapshot = withTimeout(timeoutMillis) {
        val current = stateMutex.withLock { activeConnections[environmentId] }
        if (current != null && (expectedGeneration == null || current.generation == expectedGeneration)) {
            return@withTimeout current
        }
        while (true) {
            val next = connectionNotifications.receive()
            if (next.environmentId == environmentId &&
                (expectedGeneration == null || next.generation == expectedGeneration)
            ) {
                return@withTimeout next
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    suspend fun connectionAttempts(environmentId: EnvironmentId): Int =
        stateMutex.withLock { connectionAttempts[environmentId] ?: 0 }

    suspend fun sendFrame(environmentId: EnvironmentId, frame: EnvironmentControlFrame) {
        val snapshot = stateMutex.withLock {
            checkNotNull(activeConnections[environmentId]) {
                "Environment '$environmentId' is not connected to MockBackendWsServer"
            }
        }
        val encoded = EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame)
        snapshot.session.send(Frame.Text(encoded))
    }

    suspend fun sendRawWsFrame(environmentId: EnvironmentId, frame: Frame) {
        val snapshot = stateMutex.withLock {
            checkNotNull(activeConnections[environmentId]) {
                "Environment '$environmentId' is not connected to MockBackendWsServer"
            }
        }
        snapshot.session.send(frame)
    }

    suspend fun awaitAcpBinaryFrame(
        environmentId: EnvironmentId,
        timeoutMillis: Long = 5_000L,
    ): ByteArray = withTimeout(timeoutMillis) {
        acpBinaryChannel(environmentId).receive()
    }

    suspend fun awaitAcpState(
        environmentId: EnvironmentId,
        timeoutMillis: Long = 5_000L,
    ): EnvironmentControlFrame.AcpBridgeStatePush = withTimeout(timeoutMillis) {
        acpStateChannel(environmentId).receive()
    }

    suspend fun dispatch(
        environmentId: EnvironmentId,
        callId: ExecutionCallId,
        operation: EnvironmentOperation,
        agentId: AgentId? = null,
        injectedEnv: Map<String, String> = emptyMap(),
        generationOverride: ConnectionGeneration? = null,
    ): ConnectionGeneration {
        val snapshot = stateMutex.withLock {
            checkNotNull(activeConnections[environmentId]) {
                "Environment '$environmentId' is not connected to MockBackendWsServer"
            }
        }
        val gen = generationOverride ?: snapshot.generation
        stateMutex.withLock {
            if (callResults[callId]?.isCompleted == true) {
                callResults[callId] = CompletableDeferred()
            } else {
                callResults.getOrPut(callId) { CompletableDeferred() }
            }
        }
        sendFrame(
            environmentId = environmentId,
            frame = EnvironmentControlFrame.DispatchCall(
                callId = callId,
                generation = gen,
                agentId = agentId,
                operation = operation,
                injectedEnv = injectedEnv,
            ),
        )
        return gen
    }

    suspend fun cancelCall(
        environmentId: EnvironmentId,
        callId: ExecutionCallId,
        reason: String = "cancelled-by-test",
    ) {
        val snapshot = stateMutex.withLock {
            checkNotNull(activeConnections[environmentId]) {
                "Environment '$environmentId' is not connected"
            }
        }
        sendFrame(
            environmentId = environmentId,
            frame = EnvironmentControlFrame.CancelCall(
                callId = callId,
                generation = snapshot.generation,
                reason = reason,
            ),
        )
    }

    suspend fun awaitResult(
        callId: ExecutionCallId,
        timeoutMillis: Long = 15_000L,
    ): EnvironmentControlFrame.CallResult = withTimeout(timeoutMillis) {
        resultDeferred(callId).await()
    }

    suspend fun awaitHeartbeat(
        environmentId: EnvironmentId,
        timeoutMillis: Long = 5_000L,
    ): EnvironmentControlFrame.Heartbeat = withTimeout(timeoutMillis) {
        heartbeatChannel(environmentId).receive()
    }

    suspend fun awaitDraining(
        environmentId: EnvironmentId,
        timeoutMillis: Long = 5_000L,
    ): EnvironmentControlFrame.AgentDraining = withTimeout(timeoutMillis) {
        drainingChannel(environmentId).receive()
    }

    suspend fun markTerminalGone(ref: EnvironmentTerminalRef) {
        stateMutex.withLock {
            terminals.getOrPut(ref) { MockTerminalState() }.gone = true
        }
    }

    suspend fun failNextTerminalReports(ref: EnvironmentTerminalRef, count: Int) {
        stateMutex.withLock {
            terminals.getOrPut(ref) { MockTerminalState() }.transientFailuresRemaining = count
        }
    }

    suspend fun injectTerminalRejection(ref: EnvironmentTerminalRef, status: HttpStatusCode?) {
        stateMutex.withLock {
            terminals.getOrPut(ref) { MockTerminalState() }.injectedRejectionStatus = status
        }
    }

    suspend fun terminalReports(ref: EnvironmentTerminalRef): List<CapturedTerminalReport> =
        stateMutex.withLock { terminals[ref]?.reports?.toList().orEmpty() }

    suspend fun awaitTerminalExit(
        ref: EnvironmentTerminalRef,
        timeoutMillis: Long = 10_000L,
    ): MockTerminalExit = withTimeout(timeoutMillis) {
        val deferred = stateMutex.withLock { terminals.getOrPut(ref) { MockTerminalState() }.exitDeferred }
        deferred.await()
    }

    suspend fun awaitTerminalOutputContaining(
        ref: EnvironmentTerminalRef,
        needle: String,
        timeoutMillis: Long = 10_000L,
    ): String = withTimeout(timeoutMillis) {
        val state = stateMutex.withLock { terminals.getOrPut(ref) { MockTerminalState() } }
        while (true) {
            val snapshot = stateMutex.withLock { state.buffer.decodeToString() }
            if (needle in snapshot) return@withTimeout snapshot
            state.reportNotifications.receive()
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    suspend fun terminalAuthHeaders(ref: EnvironmentTerminalRef): List<String?> =
        stateMutex.withLock { terminals[ref]?.authHeaders?.toList().orEmpty() }

    suspend fun awaitMcpState(
        environmentId: EnvironmentId,
        predicate: (EnvironmentControlFrame.McpStdioStatePush) -> Boolean,
    ): EnvironmentControlFrame.McpStdioStatePush = withTimeout(10_000L) {
        val channel = mcpPushChannel(environmentId)
        var push = channel.receive()
        while (!predicate(push)) push = channel.receive()
        push
    }

    suspend fun forceDropConnection(environmentId: EnvironmentId) {
        val snapshot = stateMutex.withLock { activeConnections[environmentId] } ?: return
        snapshot.session.close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "forced drop"))
    }

    override fun close() {
        server.stop(gracePeriodMillis = 100L, timeoutMillis = 1_000L)
    }

    private suspend fun resultDeferred(callId: ExecutionCallId): CompletableDeferred<EnvironmentControlFrame.CallResult> =
        stateMutex.withLock { callResults.getOrPut(callId) { CompletableDeferred() } }

    private suspend fun heartbeatChannel(envId: EnvironmentId): Channel<EnvironmentControlFrame.Heartbeat> =
        stateMutex.withLock { heartbeats.getOrPut(envId) { Channel(Channel.UNLIMITED) } }

    private suspend fun drainingChannel(envId: EnvironmentId): Channel<EnvironmentControlFrame.AgentDraining> =
        stateMutex.withLock { drainings.getOrPut(envId) { Channel(Channel.UNLIMITED) } }

    private suspend fun mcpPushChannel(envId: EnvironmentId): Channel<EnvironmentControlFrame.McpStdioStatePush> =
        stateMutex.withLock { mcpPushes.getOrPut(envId) { Channel(Channel.UNLIMITED) } }

    private suspend fun acpStateChannel(envId: EnvironmentId): Channel<EnvironmentControlFrame.AcpBridgeStatePush> =
        stateMutex.withLock { acpStates.getOrPut(envId) { Channel(Channel.UNLIMITED) } }

    private suspend fun acpBinaryChannel(envId: EnvironmentId): Channel<ByteArray> =
        stateMutex.withLock { acpBinaryFrames.getOrPut(envId) { Channel(Channel.UNLIMITED) } }
}

private suspend fun readCallBodyBytes(call: RoutingCall): ByteArray {
    val channel = call.receiveChannel()
    val accumulator = Buffer()
    val scratch = ByteArray(8 * 1024)
    while (true) {
        val read = channel.readAvailable(scratch, 0, scratch.size)
        if (read < 0) break
        if (read > 0) accumulator.write(scratch, 0, read)
    }
    return accumulator.readByteArray()
}

internal fun testDirectShellSpec(login: Boolean = false): ResolvedShellSpec =
    Shell.default.toResolvedSpec(login = login)

internal suspend fun createTempTestDirectory(prefix: String): Path {
    val suffix = "${Random.nextInt(100_000, 999_999)}-${Random.nextInt(100_000, 999_999)}"
    val dir = Path(SystemTemporaryDirectory, "$prefix-$suffix")
    SystemCoroutineFileSystem.createDirectories(dir, mustCreate = false)
    return SystemCoroutineFileSystem.resolve(dir)
}

internal suspend fun deleteRecursively(path: Path) {
    val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) {
        for (child in SystemCoroutineFileSystem.list(path)) {
            deleteRecursively(child)
        }
    }
    SystemCoroutineFileSystem.delete(path, mustExist = false)
}
