package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.read.ListAppender
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliDrain
import io.github.stream29.kodex.app.cloudbackend.cli.core.installCloudCliRoute
import io.github.stream29.kodex.auth.ActiveAgentCliCredential
import io.github.stream29.kodex.auth.AgentCliCredentialRegistry
import io.github.stream29.kodex.auth.AgentCliCredentialStore
import io.github.stream29.kodex.auth.AgentCliHostLiveness
import io.github.stream29.kodex.auth.AuthenticatedPrincipal
import io.github.stream29.kodex.auth.TrustedProxyAllowlist
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.cli.server.core.CliCoreBackend
import io.github.stream29.kodex.cli.server.core.CliResult
import io.github.stream29.kodex.cli.server.core.createCliCoreEngine
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.util.pipeline.PipelinePhase
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.eclipse.jetty.http.HttpFields
import org.eclipse.jetty.http.MetaData
import org.eclipse.jetty.http2.hpack.HpackDecoder
import org.eclipse.jetty.io.EofException
import org.eclipse.jetty.server.HttpStream
import org.eclipse.jetty.util.Callback
import org.slf4j.LoggerFactory

private const val TestProtocolVersion: String = "1"
private const val CliFullPath: String = BusinessHttpPrefix + CliWireProtocol.Path

private val cliH2TestLogMutex = Mutex()
private val CliH2RouteOutcomeKey = AttributeKey<Result<Unit>>("CliH2RouteOutcome")

private object UnusedAgentCliCredentialStore : AgentCliCredentialStore {
    override suspend fun issue(
        digest: String,
        id: String,
        host: AgentCliHostKey,
        replicaId: String,
        ttl: Duration,
        rotate: Boolean,
    ): Pair<Instant, List<String>> = error("Unused in test")

    override suspend fun read(digest: String): ActiveAgentCliCredential? = null
    override suspend fun isActive(id: String): Boolean = false
    override suspend fun invocation(agentId: AgentId, invocationId: String): List<ActiveAgentCliCredential> = emptyList()
    override suspend fun revokeId(id: String): List<String> = emptyList()
    override suspend fun revokeIndex(index: String, generation: Long?): List<String> = emptyList()
    override suspend fun activeCount(): Int = 0
}

private fun defaultOperatorPrincipal(): AuthenticatedPrincipal = AuthenticatedPrincipal(
    tokenId = "tok-cli-h2-test",
    label = "cli-h2-test",
    device = DeviceTokenRecord(
        tokenId = "tok-cli-h2-test",
        label = "cli-h2-test",
        role = TokenRole.FrontendClient,
        createdAt = Instant.fromEpochSeconds(0),
    ),
    viaCookie = false,
)

private fun testCliAuthentication(
    protocolVersion: String = TestProtocolVersion,
    resolvePrincipal: suspend (RoutingCall) -> AuthenticatedPrincipal? = { defaultOperatorPrincipal() },
): CloudBusinessAuthentication = CloudBusinessAuthentication(
    protocolVersion = protocolVersion,
    config = CloudBackendServerConfig(insecureHttp = true),
    proxies = TrustedProxyAllowlist(emptyList()),
    agentCli = AgentCliCredentialRegistry(UnusedAgentCliCredentialStore, replicaId = "test-replica"),
    resolvePrincipal = resolvePrincipal,
    isBrowserActive = { false },
    isTokenActive = { true },
    isLiveHost = AgentCliHostLiveness { true },
)

private fun encodeEnvListCommand(): ByteArray =
    CliWireProtocol.encodeRequest(CliInvocation.Command(listOf("environment", "list"), cwd = "/work"))

private fun cliRequestHeaders(
    port: Int,
    contentType: String = CliWireProtocol.RequestContentType,
    protocolVersion: String? = TestProtocolVersion,
): List<Pair<String, String>> = buildList {
    add(":method" to "POST")
    add(":scheme" to "http")
    add(":authority" to "127.0.0.1:$port")
    add(":path" to CliFullPath)
    add(HttpHeaders.Authorization.lowercase() to "Bearer cli-h2-test-token")
    protocolVersion?.let { add(BusinessProtocolHeader.lowercase() to it) }
    add(HttpHeaders.ContentType.lowercase() to contentType)
    add(HttpHeaders.Accept.lowercase() to "${CliWireProtocol.SseContentType}, ${ContentType.Text.Plain}, ${ContentType.Application.Json}")
}

private class CapturedBackendLogs(
    private val logger: Logger,
    private val appender: ListAppender<ILoggingEvent>,
) : AutoCloseable {
    fun clear() {
        appender.list.clear()
    }

    fun errorEvents(): List<ILoggingEvent> =
        appender.list.toList().filter { event ->
            event.level == Level.ERROR &&
                (event.loggerName.endsWith("CloudCliRoute") || event.loggerName.endsWith("CloudBackendAuthAndPlugins"))
        }

    fun cliRouteErrors(): List<ILoggingEvent> =
        errorEvents().filter { it.loggerName.endsWith("CloudCliRoute") }

    fun statusPagesErrors(): List<ILoggingEvent> =
        errorEvents().filter { it.loggerName.endsWith("CloudBackendAuthAndPlugins") }

    override fun close() {
        logger.detachAppender(appender)
        appender.stop()
    }
}

private fun captureBackendLogs(): CapturedBackendLogs {
    val context = LoggerFactory.getILoggerFactory() as LoggerContext
    val logger = context.getLogger("io.github.stream29.kodex.app.cloudbackend")
    val appender = ListAppender<ILoggingEvent>().apply {
        this.context = context
        start()
    }
    logger.addAppender(appender)
    return CapturedBackendLogs(logger, appender)
}

private fun IThrowableProxy?.hasCauseMatching(typeName: String): Boolean {
    val simpleName = typeName.substringAfterLast('.')
    var current = this
    var depth = 0
    while (current != null && depth < 16) {
        if (current.className == typeName ||
            current.className.endsWith(".$simpleName") ||
            current.message?.contains(simpleName) == true
        ) {
            return true
        }
        current = current.cause
        depth++
    }
    return false
}

private suspend fun withCliH2Server(
    beforeRoute: Application.() -> Unit = {},
    installRoute: Application.() -> Unit,
    block: suspend (port: Int, outcomes: Channel<Result<Unit>>, logs: CapturedBackendLogs) -> Unit,
) {
    cliH2TestLogMutex.withLock {
        val outcomes = Channel<Result<Unit>>(Channel.UNLIMITED)
        captureBackendLogs().use { logs ->
            val server = embeddedServer(
                factory = Jetty,
                configure = {
                    configureCloudJetty(enableHttp2 = true)
                    connector {
                        host = "127.0.0.1"
                        port = 0
                    }
                },
            ) {
                val outerPhase = PipelinePhase("CliH2OuterObserve")
                insertPhaseBefore(ApplicationCallPipeline.Setup, outerPhase)
                intercept(outerPhase) {
                    var escaped: Throwable? = null
                    try {
                        proceed()
                    } catch (failure: Throwable) {
                        escaped = failure
                        throw failure
                    } finally {
                        val recorded = call.attributes.getOrNull(CliH2RouteOutcomeKey)
                            ?: escaped?.let { Result.failure<Unit>(it) }
                            ?: Result.success(Unit)
                        outcomes.trySend(recorded)
                    }
                }
                intercept(ApplicationCallPipeline.Setup) {
                    try {
                        proceed()
                        call.attributes.put(CliH2RouteOutcomeKey, Result.success(Unit))
                    } catch (failure: Throwable) {
                        call.attributes.put(CliH2RouteOutcomeKey, Result.failure(failure))
                        throw failure
                    }
                }
                beforeRoute()
                installCloudJsonAndStatusPages()
                installRoute()
            }.start(wait = false)
            try {
                val port = server.engine.resolvedConnectors().single().port
                block(port, outcomes, logs)
            } finally {
                server.stop(100, 1_000)
            }
        }
    }
}

private sealed interface H2Event {
    data class Headers(val status: Int, val fields: HttpFields) : H2Event
    class Data(val bytes: ByteArray) : H2Event
    data object EndStream : H2Event
    data class Reset(val errorCode: Int) : H2Event
}

private class H2Response(
    val status: Int,
    val fields: HttpFields,
    val body: ByteArray,
) {
    val bodyText: String get() = body.decodeToString()
}

private class H2TestClient private constructor(
    private val socket: Socket,
    private val output: OutputStream,
    private val input: InputStream,
) : AutoCloseable {
    private val writeLock = Any()
    private val hpackDecoder = HpackDecoder(65536, System::nanoTime)
    private val streams = ConcurrentHashMap<Int, Channel<H2Event>>()
    private val pings = ConcurrentHashMap<Long, CompletableDeferred<Unit>>()
    private val pingSeq = AtomicLong(0)
    private val serverSettingsReceived = CompletableDeferred<Unit>()
    private val clientSettingsAcked = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean(false)
    private val readerThread: Thread

    init {
        readerThread = Thread(::readLoop, "h2-test-client-reader").apply {
            isDaemon = true
            start()
        }
    }

    private fun streamChannel(streamId: Int): Channel<H2Event> =
        streams.computeIfAbsent(streamId) { Channel(Channel.UNLIMITED) }

    fun sendHeaders(streamId: Int, headers: List<Pair<String, String>>, endStream: Boolean) {
        val block = ByteArrayOutputStream()
        for ((name, value) in headers) {
            block.write(0x00)
            writeHpackString(block, name.lowercase())
            writeHpackString(block, value)
        }
        val flags = FlagEndHeaders or if (endStream) FlagEndStream else 0
        writeFrame(FrameHeaders, flags, streamId, block.toByteArray())
    }

    fun sendData(streamId: Int, data: ByteArray, endStream: Boolean) {
        if (data.isEmpty()) {
            writeFrame(FrameData, if (endStream) FlagEndStream else 0, streamId, ByteArray(0))
            return
        }
        var offset = 0
        while (offset < data.size) {
            val end = minOf(data.size, offset + MaxChunkBytes)
            val isLast = end == data.size && endStream
            writeFrame(FrameData, if (isLast) FlagEndStream else 0, streamId, data.copyOfRange(offset, end))
            offset = end
        }
    }

    fun sendReset(streamId: Int, errorCode: Int = ErrorCancel) {
        val payload = ByteArray(4)
        payload[0] = ((errorCode ushr 24) and 0xFF).toByte()
        payload[1] = ((errorCode ushr 16) and 0xFF).toByte()
        payload[2] = ((errorCode ushr 8) and 0xFF).toByte()
        payload[3] = (errorCode and 0xFF).toByte()
        writeFrame(FrameRstStream, 0, streamId, payload)
    }

    fun sendWindowUpdate(streamId: Int, increment: Int) {
        require(increment > 0) { "Window update increment must be positive." }
        val payload = ByteArray(4)
        payload[0] = ((increment ushr 24) and 0x7F).toByte()
        payload[1] = ((increment ushr 16) and 0xFF).toByte()
        payload[2] = ((increment ushr 8) and 0xFF).toByte()
        payload[3] = (increment and 0xFF).toByte()
        writeFrame(FrameWindowUpdate, 0, streamId, payload)
    }

    suspend fun ping() {
        val id = pingSeq.incrementAndGet()
        val deferred = CompletableDeferred<Unit>()
        pings[id] = deferred
        val payload = ByteBuffer.allocate(8).putLong(id).array()
        writeFrame(FramePing, 0, 0, payload)
        withTimeout(5.seconds) { deferred.await() }
    }

    suspend fun awaitHeaders(streamId: Int): H2Event.Headers = withTimeout(5.seconds) {
        var found: H2Event.Headers? = null
        while (found == null) {
            when (val event = streamChannel(streamId).receive()) {
                is H2Event.Headers -> found = event
                is H2Event.Reset -> error("Unexpected RST_STREAM(${event.errorCode}) while waiting for headers on stream $streamId.")
                is H2Event.Data, H2Event.EndStream -> Unit
            }
        }
        found
    }

    suspend fun awaitDataText(streamId: Int, minBytes: Int = 1): String = withTimeout(5.seconds) {
        val out = ByteArrayOutputStream()
        while (out.size() < minBytes) {
            when (val event = streamChannel(streamId).receive()) {
                is H2Event.Data -> out.write(event.bytes)
                is H2Event.Headers -> Unit
                H2Event.EndStream -> break
                is H2Event.Reset -> error("Unexpected RST_STREAM(${event.errorCode}) while reading DATA on stream $streamId.")
            }
        }
        out.toByteArray().decodeToString()
    }

    suspend fun readFullResponse(streamId: Int): H2Response = withTimeout(5.seconds) {
        var headers: H2Event.Headers? = null
        val body = ByteArrayOutputStream()
        val ch = streamChannel(streamId)
        while (true) {
            when (val event = ch.receive()) {
                is H2Event.Headers -> headers = event
                is H2Event.Data -> body.write(event.bytes)
                H2Event.EndStream -> break
                is H2Event.Reset -> error("Stream $streamId reset with error code ${event.errorCode}.")
            }
        }
        val receivedHeaders = checkNotNull(headers) { "Stream $streamId ended without response headers." }
        H2Response(receivedHeaders.status, receivedHeaders.fields, body.toByteArray())
    }

    fun tryDrainEvents(streamId: Int): List<H2Event> {
        val ch = streamChannel(streamId)
        val collected = mutableListOf<H2Event>()
        while (true) {
            val next = ch.tryReceive().getOrNull() ?: break
            collected += next
        }
        return collected
    }

    private fun writeFrame(type: Int, flags: Int, streamId: Int, payload: ByteArray) {
        val len = payload.size
        val header = byteArrayOf(
            ((len ushr 16) and 0xFF).toByte(),
            ((len ushr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte(),
            (type and 0xFF).toByte(),
            (flags and 0xFF).toByte(),
            ((streamId ushr 24) and 0x7F).toByte(),
            ((streamId ushr 16) and 0xFF).toByte(),
            ((streamId ushr 8) and 0xFF).toByte(),
            (streamId and 0xFF).toByte(),
        )
        synchronized(writeLock) {
            output.write(header)
            if (payload.isNotEmpty()) output.write(payload)
            output.flush()
        }
    }

    private fun readLoop() {
        val header = ByteArray(9)
        try {
            while (!closed.get()) {
                if (!readFully(header)) break
                val len = ((header[0].toInt() and 0xFF) shl 16) or
                    ((header[1].toInt() and 0xFF) shl 8) or
                    (header[2].toInt() and 0xFF)
                val type = header[3].toInt() and 0xFF
                val flags = header[4].toInt() and 0xFF
                val streamId = ((header[5].toInt() and 0x7F) shl 24) or
                    ((header[6].toInt() and 0xFF) shl 16) or
                    ((header[7].toInt() and 0xFF) shl 8) or
                    (header[8].toInt() and 0xFF)
                val payload = ByteArray(len)
                if (len > 0 && !readFully(payload)) break
                when (type) {
                    FrameSettings -> {
                        if ((flags and FlagAck) != 0) {
                            clientSettingsAcked.complete(Unit)
                        } else {
                            writeFrame(FrameSettings, FlagAck, 0, ByteArray(0))
                            serverSettingsReceived.complete(Unit)
                        }
                    }
                    FramePing -> {
                        if ((flags and FlagAck) != 0) {
                            val id = ByteBuffer.wrap(payload).long
                            pings.remove(id)?.complete(Unit)
                        } else {
                            writeFrame(FramePing, FlagAck, 0, payload)
                        }
                    }
                    FrameHeaders -> handleHeaders(streamId, flags, payload)
                    FrameData -> {
                        var pos = 0
                        var end = payload.size
                        if ((flags and FlagPadded) != 0) {
                            val padLen = payload[pos++].toInt() and 0xFF
                            end -= padLen
                        }
                        val dataLen = (end - pos).coerceAtLeast(0)
                        if (dataLen > 0) {
                            // Replenish only the connection window so per-stream window tests stay controlled.
                            sendWindowUpdate(0, dataLen)
                            streamChannel(streamId).trySend(H2Event.Data(payload.copyOfRange(pos, end)))
                        }
                        if ((flags and FlagEndStream) != 0) {
                            streamChannel(streamId).trySend(H2Event.EndStream)
                        }
                    }
                    FrameRstStream -> {
                        val code = if (payload.size >= 4) ByteBuffer.wrap(payload).int else -1
                        streamChannel(streamId).trySend(H2Event.Reset(code))
                    }
                    FrameGoAway -> break
                    else -> Unit
                }
            }
        } catch (_: Exception) {
            // Socket closed during teardown or remote close.
        } finally {
            serverSettingsReceived.cancel()
            clientSettingsAcked.cancel()
            pings.values.forEach { it.cancel() }
        }
    }

    private fun handleHeaders(streamId: Int, initialFlags: Int, initialPayload: ByteArray) {
        val block = ByteArrayOutputStream()
        var pos = 0
        var end = initialPayload.size
        if ((initialFlags and FlagPadded) != 0) {
            val padLen = initialPayload[pos++].toInt() and 0xFF
            end -= padLen
        }
        if ((initialFlags and FlagPriority) != 0) {
            pos += 5
        }
        if (end > pos) {
            block.write(initialPayload, pos, end - pos)
        }
        val endStream = (initialFlags and FlagEndStream) != 0
        var flags = initialFlags
        val contHeader = ByteArray(9)
        while ((flags and FlagEndHeaders) == 0) {
            if (!readFully(contHeader)) return
            val len = ((contHeader[0].toInt() and 0xFF) shl 16) or
                ((contHeader[1].toInt() and 0xFF) shl 8) or
                (contHeader[2].toInt() and 0xFF)
            flags = contHeader[4].toInt() and 0xFF
            val contPayload = ByteArray(len)
            if (len > 0 && !readFully(contPayload)) return
            block.write(contPayload)
        }
        val meta = hpackDecoder.decode(ByteBuffer.wrap(block.toByteArray())) as MetaData.Response
        streamChannel(streamId).trySend(H2Event.Headers(meta.status, meta.httpFields))
        if (endStream) {
            streamChannel(streamId).trySend(H2Event.EndStream)
        }
    }

    private fun readFully(destination: ByteArray): Boolean {
        var offset = 0
        while (offset < destination.size) {
            val count = input.read(destination, offset, destination.size - offset)
            if (count < 0) return false
            offset += count
        }
        return true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket.close() }
        readerThread.join(1_000)
    }

    companion object {
        private const val FrameData = 0x0
        private const val FrameHeaders = 0x1
        private const val FrameRstStream = 0x3
        private const val FrameSettings = 0x4
        private const val FramePing = 0x6
        private const val FrameGoAway = 0x7
        private const val FrameWindowUpdate = 0x8

        private const val FlagAck = 0x1
        private const val FlagEndStream = 0x1
        private const val FlagEndHeaders = 0x4
        private const val FlagPadded = 0x8
        private const val FlagPriority = 0x20

        private const val SettingInitialWindowSize = 0x4
        private const val ErrorCancel = 0x8
        private const val MaxChunkBytes = 16_384
        private val Preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(Charsets.US_ASCII)

        suspend fun connect(port: Int, initialWindowSize: Int? = null): H2TestClient {
            val socket = Socket("127.0.0.1", port).apply { tcpNoDelay = true }
            val client = H2TestClient(socket, socket.getOutputStream(), socket.getInputStream())
            try {
                synchronized(client.writeLock) {
                    client.output.write(Preface)
                    client.output.flush()
                }
                val settingsPayload = if (initialWindowSize != null) {
                    ByteBuffer.allocate(6)
                        .putShort(SettingInitialWindowSize.toShort())
                        .putInt(initialWindowSize)
                        .array()
                } else {
                    ByteArray(0)
                }
                client.writeFrame(FrameSettings, 0, 0, settingsPayload)
                withTimeout(5.seconds) {
                    client.serverSettingsReceived.await()
                    client.clientSettingsAcked.await()
                }
                return client
            } catch (failure: Throwable) {
                client.close()
                throw failure
            }
        }

        private fun writeHpackString(out: ByteArrayOutputStream, value: String) {
            val bytes = value.encodeToByteArray()
            writeHpackInt(out, bytes.size)
            out.write(bytes)
        }

        private fun writeHpackInt(out: ByteArrayOutputStream, value: Int) {
            if (value < 127) {
                out.write(value)
            } else {
                out.write(127)
                var remaining = value - 127
                while (remaining >= 128) {
                    out.write((remaining and 0x7F) or 0x80)
                    remaining = remaining ushr 7
                }
                out.write(remaining)
            }
        }
    }
}

val cloudCliRouteH2DisconnectTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("read disconnect mid-body does not execute command, logs no ERROR, and leaves CliDrain empty") {
        val authPassed = CompletableDeferred<Unit>()
        val executeCalls = AtomicInteger(0)
        val drain = CliDrain()
        val env = EnvironmentDescriptor(
            EnvironmentId("env-1"),
            "local",
            OsPlatform.Linux,
            "host-1",
            EnvironmentStatus.Online,
        )
        val engine = createCliCoreEngine(
            object : CliCoreBackend by unusedPorts {
                override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
                    executeCalls.incrementAndGet()
                    return listOf(env)
                }
            },
        )
        val auth = testCliAuthentication(
            resolvePrincipal = {
                authPassed.complete(Unit)
                defaultOperatorPrincipal()
            },
        )
        withCliH2Server(
            installRoute = {
                routing {
                    route(BusinessHttpPrefix) {
                        installCloudCliRoute(auth, engine, TestProtocolVersion, drain)
                    }
                }
            },
        ) { port, outcomes, logs ->
            H2TestClient.connect(port).use { client ->
                client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                client.sendData(1, """{"type":"command","args":""".encodeToByteArray(), endStream = false)
                withTimeout(5.seconds) { authPassed.await() }
                delay(50)
                client.sendReset(1)

                val outcome = withTimeout(5.seconds) { outcomes.receive() }
                assertIs<CancellationException>(outcome.exceptionOrNull())
                assertEquals(0, executeCalls.get())
                assertEquals(0, drain.activeCount())
                assertTrue(logs.errorEvents().isEmpty(), "Expected no ERROR logs, got: ${logs.errorEvents()}")
                val strayHeaders = client.tryDrainEvents(1).filterIsInstance<H2Event.Headers>()
                assertTrue(strayHeaders.none { it.status == 500 }, "Must not write 500 on read disconnect.")

                // A sibling stream on the same HTTP/2 connection still succeeds normally.
                client.sendHeaders(3, cliRequestHeaders(port), endStream = false)
                client.sendData(3, encodeEnvListCommand(), endStream = true)
                val ok = client.readFullResponse(3)
                assertEquals(200, ok.status)
                assertEquals("0", ok.fields.get(CliWireProtocol.ExitCodeHeader))
                assertContains(ok.bodyText, "local")
                assertEquals(1, executeCalls.get())
                assertTrue(withTimeout(5.seconds) { outcomes.receive() }.isSuccess)
                assertTrue(logs.errorEvents().isEmpty())
            }
        }
    }

    test("post-execute text write disconnect runs side effect once, logs no ERROR, and never writes 500") {
        val sideEffects = AtomicInteger(0)
        val executed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val mode = AtomicInteger(0)
        val drain = CliDrain()
        val env = EnvironmentDescriptor(
            EnvironmentId("env-1"),
            "local",
            OsPlatform.Linux,
            "host-1",
            EnvironmentStatus.Online,
        )
        val engine = createCliCoreEngine(
            object : CliCoreBackend by unusedPorts {
                override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
                    return if (mode.get() == 0) {
                        withContext(NonCancellable) {
                            sideEffects.incrementAndGet()
                            executed.complete(Unit)
                            release.await()
                        }
                        listOf(env)
                    } else {
                        sideEffects.incrementAndGet()
                        listOf(env)
                    }
                }
            },
        )
        withCliH2Server(
            installRoute = {
                routing {
                    route(BusinessHttpPrefix) {
                        installCloudCliRoute(testCliAuthentication(), engine, TestProtocolVersion, drain)
                    }
                }
            },
        ) { port, outcomes, logs ->
            // Case 1: peer resets after command side effect completes, before respondText starts.
            H2TestClient.connect(port).use { client ->
                client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                client.sendData(1, encodeEnvListCommand(), endStream = true)
                withTimeout(5.seconds) { executed.await() }
                client.sendReset(1)
                client.ping()
                release.complete(Unit)

                val outcome = withTimeout(5.seconds) { outcomes.receive() }
                assertIs<CancellationException>(outcome.exceptionOrNull())
                assertEquals(1, sideEffects.get())
                assertEquals(0, drain.activeCount())
                assertTrue(logs.errorEvents().isEmpty(), "Expected no ERROR logs, got: ${logs.errorEvents()}")
                assertTrue(client.tryDrainEvents(1).filterIsInstance<H2Event.Headers>().none { it.status == 500 })
            }

            // Case 2: peer resets while respondText body write is blocked on HTTP/2 flow-control window 0.
            mode.set(1)
            H2TestClient.connect(port, initialWindowSize = 0).use { client ->
                client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                client.sendData(1, encodeEnvListCommand(), endStream = true)
                val headers = client.awaitHeaders(1)
                assertEquals(200, headers.status)
                client.sendReset(1)

                val outcome = withTimeout(5.seconds) { outcomes.receive() }
                assertIs<CancellationException>(outcome.exceptionOrNull())
                assertEquals(2, sideEffects.get())
                assertEquals(0, drain.activeCount())
                assertTrue(logs.errorEvents().isEmpty(), "Expected no ERROR logs, got: ${logs.errorEvents()}")
            }
        }
    }

    test("415, BusinessRejected, real INTERNAL, and CliDrain 503 write disconnects do not leak to StatusPages") {
        val authGateEntered = CompletableDeferred<Unit>()
        val authGateRelease = CompletableDeferred<Unit>()
        val rejectUnauthenticated = AtomicBoolean(false)
        val failInternal = AtomicBoolean(false)
        val drain = CliDrain()
        val engine = createCliCoreEngine(
            object : CliCoreBackend by unusedPorts {
                override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
                    if (failInternal.get()) error("real backend internal boom")
                    return emptyList()
                }
            },
        )
        val auth = testCliAuthentication(
            resolvePrincipal = {
                if (rejectUnauthenticated.get()) {
                    withContext(NonCancellable) {
                        authGateEntered.complete(Unit)
                        authGateRelease.await()
                    }
                    null
                } else {
                    defaultOperatorPrincipal()
                }
            },
        )
        withCliH2Server(
            installRoute = {
                routing {
                    route(BusinessHttpPrefix) {
                        installCloudCliRoute(auth, engine, TestProtocolVersion, drain)
                    }
                }
            },
        ) { port, outcomes, logs ->
            H2TestClient.connect(port, initialWindowSize = 0).use { client ->
                // 415 UnsupportedMediaType write disconnect.
                client.sendHeaders(1, cliRequestHeaders(port, contentType = ContentType.Text.Plain.toString()), endStream = true)
                assertEquals(415, client.awaitHeaders(1).status)
                client.sendReset(1)
                assertIs<CancellationException>(withTimeout(5.seconds) { outcomes.receive() }.exceptionOrNull())
                assertTrue(logs.errorEvents().isEmpty(), "415 write disconnect logged ERROR: ${logs.errorEvents()}")

                // BusinessRejected (400 INVALID_REQUEST) write disconnect.
                client.sendHeaders(3, cliRequestHeaders(port), endStream = false)
                client.sendData(3, "{not-valid-json".encodeToByteArray(), endStream = true)
                assertEquals(400, client.awaitHeaders(3).status)
                client.sendReset(3)
                assertIs<CancellationException>(withTimeout(5.seconds) { outcomes.receive() }.exceptionOrNull())
                assertTrue(logs.errorEvents().isEmpty(), "400 write disconnect logged ERROR: ${logs.errorEvents()}")

                // BusinessRejected (401 UNAUTHENTICATED) pre-write disconnect before respondText starts.
                rejectUnauthenticated.set(true)
                client.sendHeaders(5, cliRequestHeaders(port), endStream = false)
                client.sendData(5, encodeEnvListCommand(), endStream = true)
                withTimeout(5.seconds) { authGateEntered.await() }
                client.sendReset(5)
                client.ping()
                authGateRelease.complete(Unit)
                assertIs<CancellationException>(withTimeout(5.seconds) { outcomes.receive() }.exceptionOrNull())
                assertTrue(logs.errorEvents().isEmpty(), "401 pre-write disconnect logged ERROR: ${logs.errorEvents()}")
                rejectUnauthenticated.set(false)

                // Real INTERNAL (500) write disconnect: logs Unhandled /api/cli failure once, never leaks to StatusPages.
                failInternal.set(true)
                client.sendHeaders(7, cliRequestHeaders(port), endStream = false)
                client.sendData(7, encodeEnvListCommand(), endStream = true)
                assertEquals(500, client.awaitHeaders(7).status)
                client.sendReset(7)
                assertIs<CancellationException>(withTimeout(5.seconds) { outcomes.receive() }.exceptionOrNull())
                assertEquals(1, logs.cliRouteErrors().size, "Expected exactly 1 CloudCliRoute ERROR.")
                assertContains(logs.cliRouteErrors().single().formattedMessage, "Unhandled /api/cli failure")
                assertTrue(logs.statusPagesErrors().isEmpty(), "Must not leak INTERNAL write disconnect to StatusPages.")
                logs.clear()
                failInternal.set(false)

                // CliDrain 503 UNAVAILABLE write disconnect.
                drain.drain()
                client.sendHeaders(9, cliRequestHeaders(port), endStream = false)
                client.sendData(9, encodeEnvListCommand(), endStream = true)
                assertEquals(503, client.awaitHeaders(9).status)
                client.sendReset(9)
                assertIs<CancellationException>(withTimeout(5.seconds) { outcomes.receive() }.exceptionOrNull())
                assertEquals(0, drain.activeCount())
                assertTrue(logs.errorEvents().isEmpty(), "503 drain write disconnect logged ERROR: ${logs.errorEvents()}")
            }
        }
    }

    test("SSE first frame, subsequent frame, OutputStream.close, and async write callback disconnects clean up and isolate streams") {
        val frame1 = CliStreamFrame.Stdout("frame-one\n")
        val frame1WireSize = CliWireProtocol.encodeSseFrame(frame1).encodeToByteArray().size
        val frame2 = CliStreamFrame.Stdout("frame-two\n")
        val terminalFrame = CliStreamFrame.TerminalResult("all-done\n", "", 0)

        // Subcases 1 & 2: real HTTP/2 RST_STREAM on first frame and subsequent frame.
        run {
            val drain = CliDrain()
            val scenario = AtomicInteger(0)
            var framesCancelled = CompletableDeferred<Unit>()
            val onDisconnectCalls = AtomicInteger(0)
            withCliH2Server(
                installRoute = {
                    routing {
                        route(BusinessHttpPrefix) {
                            installCloudCliRoute(
                                authentication = testCliAuthentication(),
                                protocolVersion = TestProtocolVersion,
                                drain = drain,
                            ) {
                                when (scenario.get()) {
                                    0 -> CliResult.Stream(
                                        frames = flow {
                                            try {
                                                emit(frame1)
                                                awaitCancellation()
                                            } finally {
                                                framesCancelled.complete(Unit)
                                            }
                                        },
                                        onDisconnect = { onDisconnectCalls.incrementAndGet() },
                                    )
                                    1 -> CliResult.Stream(
                                        frames = flow {
                                            try {
                                                emit(frame1)
                                                emit(frame2)
                                                awaitCancellation()
                                            } finally {
                                                framesCancelled.complete(Unit)
                                            }
                                        },
                                        onDisconnect = { onDisconnectCalls.incrementAndGet() },
                                    )
                                    else -> CliResult.Stream(
                                        frames = flow { emit(terminalFrame) },
                                        onDisconnect = { onDisconnectCalls.incrementAndGet() },
                                    )
                                }
                            }
                        }
                    }
                },
            ) { port, outcomes, logs ->
                // First frame write disconnect (window = 0).
                H2TestClient.connect(port, initialWindowSize = 0).use { client ->
                    client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                    client.sendData(1, encodeEnvListCommand(), endStream = true)
                    assertEquals(200, client.awaitHeaders(1).status)
                    client.sendReset(1)

                    assertIs<CancellationException>(withTimeout(5.seconds) { outcomes.receive() }.exceptionOrNull())
                    withTimeout(5.seconds) { framesCancelled.await() }
                    assertEquals(1, onDisconnectCalls.get())
                    assertEquals(0, drain.activeCount())
                    assertTrue(logs.errorEvents().isEmpty(), "First-frame disconnect logged ERROR: ${logs.errorEvents()}")
                }

                // Subsequent frame write disconnect (window == frame1 size so frame1 flushes and frame2 stalls).
                scenario.set(1)
                framesCancelled = CompletableDeferred()
                onDisconnectCalls.set(0)
                H2TestClient.connect(port, initialWindowSize = frame1WireSize).use { client ->
                    client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                    client.sendData(1, encodeEnvListCommand(), endStream = true)
                    assertEquals(200, client.awaitHeaders(1).status)
                    val firstChunk = client.awaitDataText(1, minBytes = frame1WireSize)
                    assertContains(firstChunk, "frame-one")
                    delay(50)
                    client.sendReset(1)

                    assertIs<CancellationException>(withTimeout(5.seconds) { outcomes.receive() }.exceptionOrNull())
                    withTimeout(5.seconds) { framesCancelled.await() }
                    assertEquals(1, onDisconnectCalls.get())
                    assertEquals(0, drain.activeCount())
                    assertTrue(logs.errorEvents().isEmpty(), "Subsequent-frame disconnect logged ERROR: ${logs.errorEvents()}")

                    // Sibling stream on the same HTTP/2 connection finishes cleanly and does NOT invoke onDisconnect.
                    scenario.set(2)
                    onDisconnectCalls.set(0)
                    client.sendHeaders(3, cliRequestHeaders(port), endStream = false)
                    client.sendData(3, encodeEnvListCommand(), endStream = true)
                    client.sendWindowUpdate(3, 65_536)
                    val completed = client.readFullResponse(3)
                    assertEquals(200, completed.status)
                    assertContains(completed.bodyText, "all-done")
                    assertTrue(withTimeout(5.seconds) { outcomes.receive() }.isSuccess)
                    assertEquals(0, onDisconnectCalls.get())
                    assertTrue(logs.errorEvents().isEmpty())
                }
            }
        }

        // Subcase 3: OutputStream.close() write disconnect after writeCliStream returned terminal = true.
        run {
            val drain = CliDrain()
            val closeWriteReached = CompletableDeferred<Unit>()
            val allowCloseWrite = CountDownLatch(1)
            val onDisconnectCalls = AtomicInteger(0)
            withCliH2Server(
                beforeRoute = {
                    intercept(ApplicationCallPipeline.Setup) {
                        call.jettyRequestOrNull()?.addHttpStreamWrapper { stream ->
                            object : HttpStream.Wrapper(stream) {
                                override fun send(
                                    request: MetaData.Request?,
                                    response: MetaData.Response?,
                                    last: Boolean,
                                    content: ByteBuffer?,
                                    callback: Callback,
                                ) {
                                    if (last) {
                                        closeWriteReached.complete(Unit)
                                        allowCloseWrite.await(5, TimeUnit.SECONDS)
                                    }
                                    super.send(request, response, last, content, callback)
                                }
                            }
                        }
                    }
                },
                installRoute = {
                    routing {
                        route(BusinessHttpPrefix) {
                            installCloudCliRoute(
                                authentication = testCliAuthentication(),
                                protocolVersion = TestProtocolVersion,
                                drain = drain,
                            ) {
                                CliResult.Stream(
                                    frames = flow { emit(terminalFrame) },
                                    onDisconnect = { onDisconnectCalls.incrementAndGet() },
                                )
                            }
                        }
                    }
                },
            ) { port, outcomes, logs ->
                H2TestClient.connect(port).use { client ->
                    try {
                        client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                        client.sendData(1, encodeEnvListCommand(), endStream = true)
                        assertEquals(200, client.awaitHeaders(1).status)
                        withTimeout(5.seconds) { closeWriteReached.await() }
                        client.sendReset(1)
                        client.ping()
                    } finally {
                        allowCloseWrite.countDown()
                    }

                    assertIs<CancellationException>(withTimeout(5.seconds) { outcomes.receive() }.exceptionOrNull())
                    assertEquals(1, onDisconnectCalls.get(), "Failed close() must still invoke onDisconnect().")
                    assertEquals(0, drain.activeCount())
                    assertTrue(logs.errorEvents().isEmpty(), "close() disconnect logged ERROR: ${logs.errorEvents()}")
                }
            }
        }

        // Subcase 4: async Jetty write callback failure (without request.addFailureListener) + sibling stream isolation.
        run {
            val drain = CliDrain()
            val framesCancelled = CompletableDeferred<Unit>()
            val onDisconnectCalls = AtomicInteger(0)
            val requestIndex = AtomicInteger(0)
            withCliH2Server(
                beforeRoute = {
                    intercept(ApplicationCallPipeline.Setup) {
                        val currentRequest = requestIndex.incrementAndGet()
                        if (currentRequest == 1) {
                            val simulatedFailed = AtomicBoolean(false)
                            call.jettyRequestOrNull()?.addHttpStreamWrapper { stream ->
                                object : HttpStream.Wrapper(stream) {
                                    override fun send(
                                        request: MetaData.Request?,
                                        response: MetaData.Response?,
                                        last: Boolean,
                                        content: ByteBuffer?,
                                        callback: Callback,
                                    ) {
                                        if (simulatedFailed.get()) {
                                            callback.failed(EofException("Reset cancel_stream_error"))
                                            return
                                        }
                                        val payloadText = content?.let { buf ->
                                            val dup = buf.duplicate()
                                            ByteArray(dup.remaining()).also(dup::get).decodeToString()
                                        }.orEmpty()
                                        if (!last && "frame-two" in payloadText) {
                                            simulatedFailed.set(true)
                                            Thread({
                                                Thread.sleep(30)
                                                callback.failed(EofException("Reset cancel_stream_error"))
                                            }, "h2-async-write-fail-test").apply {
                                                isDaemon = true
                                                start()
                                            }
                                            return
                                        }
                                        super.send(request, response, last, content, callback)
                                    }
                                }
                            }
                        }
                    }
                },
                installRoute = {
                    routing {
                        route(BusinessHttpPrefix) {
                            installCloudCliRoute(
                                authentication = testCliAuthentication(),
                                protocolVersion = TestProtocolVersion,
                                drain = drain,
                            ) {
                                if (requestIndex.get() == 1) {
                                    CliResult.Stream(
                                        frames = flow {
                                            try {
                                                emit(frame1)
                                                emit(frame2)
                                                awaitCancellation()
                                            } finally {
                                                framesCancelled.complete(Unit)
                                            }
                                        },
                                        onDisconnect = { onDisconnectCalls.incrementAndGet() },
                                    )
                                } else {
                                    CliResult.Text("sibling-ok\n", exitCode = 0, status = HttpStatusCode.OK)
                                }
                            }
                        }
                    }
                },
            ) { port, outcomes, logs ->
                H2TestClient.connect(port).use { client ->
                    client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                    client.sendData(1, encodeEnvListCommand(), endStream = true)
                    assertEquals(200, client.awaitHeaders(1).status)
                    assertContains(client.awaitDataText(1, minBytes = frame1WireSize), "frame-one")

                    assertIs<CancellationException>(withTimeout(5.seconds) { outcomes.receive() }.exceptionOrNull())
                    withTimeout(5.seconds) { framesCancelled.await() }
                    assertEquals(1, onDisconnectCalls.get())
                    assertEquals(0, drain.activeCount())
                    assertTrue(logs.errorEvents().isEmpty(), "Async write callback disconnect logged ERROR: ${logs.errorEvents()}")

                    // Sibling stream on the same HTTP/2 connection still succeeds.
                    client.sendHeaders(3, cliRequestHeaders(port), endStream = false)
                    client.sendData(3, encodeEnvListCommand(), endStream = true)
                    val sibling = client.readFullResponse(3)
                    assertEquals(200, sibling.status)
                    assertEquals("0", sibling.fields.get(CliWireProtocol.ExitCodeHeader))
                    assertEquals("sibling-ok\n", sibling.bodyText)
                    assertTrue(withTimeout(5.seconds) { outcomes.receive() }.isSuccess)
                    assertTrue(logs.errorEvents().isEmpty())
                }
            }
        }
    }

    test("negative cases preserve 426, original CancellationException, business EOF/ClosedChannel, stream.frames EOF, and BusinessSlowWriter") {
        // 1) RpcProtocolVersionPlugin 426 rejection + engine.execute business EOFException & ClosedChannelException.
        run {
            val executeCalls = AtomicInteger(0)
            val failureKind = AtomicInteger(0)
            val drain = CliDrain()
            val engine = createCliCoreEngine(
                object : CliCoreBackend by unusedPorts {
                    override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
                        executeCalls.incrementAndGet()
                        when (failureKind.get()) {
                            1 -> throw EOFException("postgres connection eof")
                            2 -> throw ClosedChannelException()
                            else -> return emptyList()
                        }
                    }
                },
            )
            withCliH2Server(
                installRoute = {
                    routing {
                        route(BusinessHttpPrefix) {
                            installCloudCliRoute(testCliAuthentication(), engine, TestProtocolVersion, drain)
                        }
                    }
                },
            ) { port, outcomes, logs ->
                H2TestClient.connect(port).use { client ->
                    // 426 UpgradeRequired when protocol header is missing.
                    client.sendHeaders(1, cliRequestHeaders(port, protocolVersion = null), endStream = false)
                    client.sendData(1, encodeEnvListCommand(), endStream = true)
                    val rejected426 = client.readFullResponse(1)
                    assertEquals(426, rejected426.status)
                    assertContains(rejected426.bodyText, "Incompatible business protocol")
                    assertTrue(withTimeout(5.seconds) { outcomes.receive() }.isSuccess)
                    assertEquals(0, executeCalls.get())
                    assertTrue(logs.errorEvents().isEmpty())

                    // Business-source EOFException from engine.execute still logs ERROR and returns 500 INTERNAL.
                    failureKind.set(1)
                    client.sendHeaders(3, cliRequestHeaders(port), endStream = false)
                    client.sendData(3, encodeEnvListCommand(), endStream = true)
                    val eofResponse = client.readFullResponse(3)
                    assertEquals(500, eofResponse.status)
                    assertEquals("1", eofResponse.fields.get(CliWireProtocol.ExitCodeHeader))
                    assertEquals("INTERNAL\n", eofResponse.bodyText)
                    assertTrue(withTimeout(5.seconds) { outcomes.receive() }.isSuccess)
                    assertEquals(1, logs.cliRouteErrors().size)
                    assertTrue(logs.cliRouteErrors().single().throwableProxy.hasCauseMatching(EOFException::class.java.name))
                    assertTrue(logs.statusPagesErrors().isEmpty())
                    logs.clear()

                    // Business-source ClosedChannelException from engine.execute still logs ERROR and returns 500 INTERNAL.
                    failureKind.set(2)
                    client.sendHeaders(5, cliRequestHeaders(port), endStream = false)
                    client.sendData(5, encodeEnvListCommand(), endStream = true)
                    val closedResponse = client.readFullResponse(5)
                    assertEquals(500, closedResponse.status)
                    assertEquals("1", closedResponse.fields.get(CliWireProtocol.ExitCodeHeader))
                    assertEquals("INTERNAL\n", closedResponse.bodyText)
                    assertTrue(withTimeout(5.seconds) { outcomes.receive() }.isSuccess)
                    assertEquals(1, logs.cliRouteErrors().size)
                    assertTrue(logs.cliRouteErrors().single().throwableProxy.hasCauseMatching(ClosedChannelException::class.java.name))
                    assertTrue(logs.statusPagesErrors().isEmpty())
                    assertEquals(0, drain.activeCount())
                }
            }
        }

        // 2) Original CancellationException (CliDrain timeout cancellation) is preserved untouched.
        run {
            val drain = CliDrain(drainTimeout = 100.milliseconds)
            val commandEntered = CompletableDeferred<Unit>()
            val caughtCancellation = CompletableDeferred<CancellationException>()
            val engine = createCliCoreEngine(
                object : CliCoreBackend by unusedPorts {
                    override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
                        commandEntered.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (cancelled: CancellationException) {
                            caughtCancellation.complete(cancelled)
                            throw cancelled
                        }
                    }
                },
            )
            withCliH2Server(
                installRoute = {
                    routing {
                        route(BusinessHttpPrefix) {
                            installCloudCliRoute(testCliAuthentication(), engine, TestProtocolVersion, drain)
                        }
                    }
                },
            ) { port, outcomes, logs ->
                H2TestClient.connect(port).use { client ->
                    client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                    client.sendData(1, encodeEnvListCommand(), endStream = true)
                    withTimeout(5.seconds) { commandEntered.await() }

                    drain.drain()
                    val cancelled = withTimeout(5.seconds) { caughtCancellation.await() }
                    assertNotEquals("Client disconnected", cancelled.message)
                    val pipelineFailure = assertIs<CancellationException>(
                        withTimeout(5.seconds) { outcomes.receive() }.exceptionOrNull(),
                    )
                    assertNotEquals("Client disconnected", pipelineFailure.message)
                    assertEquals(0, drain.activeCount())
                    assertTrue(logs.errorEvents().isEmpty(), "Drain cancellation must not log ERROR: ${logs.errorEvents()}")
                }
            }
        }

        // 3) stream.frames throwing business-source EOFException / EofException is never misclassified.
        run {
            val drain = CliDrain()
            val frameFailureMode = AtomicInteger(0)
            val onDisconnectCalls = AtomicInteger(0)
            withCliH2Server(
                installRoute = {
                    routing {
                        route(BusinessHttpPrefix) {
                            installCloudCliRoute(
                                authentication = testCliAuthentication(),
                                protocolVersion = TestProtocolVersion,
                                drain = drain,
                            ) {
                                CliResult.Stream(
                                    frames = flow {
                                        when (frameFailureMode.get()) {
                                            0 -> throw EOFException("upstream daemon eof")
                                            1 -> {
                                                emit(CliStreamFrame.Stdout("partial-chunk\n"))
                                                throw EOFException("upstream daemon eof")
                                            }
                                            else -> {
                                                emit(CliStreamFrame.Stdout("partial-chunk\n"))
                                                throw EofException("upstream jetty mcp eof")
                                            }
                                        }
                                    },
                                    onDisconnect = { onDisconnectCalls.incrementAndGet() },
                                )
                            }
                        }
                    }
                },
            ) { port, outcomes, logs ->
                // EOFException before first frame.
                H2TestClient.connect(port).use { client ->
                    client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                    client.sendData(1, encodeEnvListCommand(), endStream = true)
                    val firstOutcome = withTimeout(5.seconds) { outcomes.receive() }
                    assertFalse(firstOutcome.exceptionOrNull() is CancellationException)
                    assertEquals(1, onDisconnectCalls.get())
                    assertTrue(
                        logs.errorEvents().any { it.throwableProxy.hasCauseMatching(EOFException::class.java.name) },
                        "Expected ERROR log for stream.frames EOFException before first frame, got: ${logs.errorEvents()}",
                    )
                    logs.clear()
                }

                // EOFException after first frame.
                frameFailureMode.set(1)
                onDisconnectCalls.set(0)
                H2TestClient.connect(port).use { client ->
                    client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                    client.sendData(1, encodeEnvListCommand(), endStream = true)
                    val secondOutcome = withTimeout(5.seconds) { outcomes.receive() }
                    assertFalse(secondOutcome.exceptionOrNull() is CancellationException)
                    assertEquals(1, onDisconnectCalls.get())
                    assertTrue(
                        logs.errorEvents().any { it.throwableProxy.hasCauseMatching(EOFException::class.java.name) },
                        "Expected ERROR log for stream.frames EOFException after first frame, got: ${logs.errorEvents()}",
                    )
                    logs.clear()
                }

                // Upstream Jetty EofException thrown by stream.frames (not by client response write).
                frameFailureMode.set(2)
                onDisconnectCalls.set(0)
                H2TestClient.connect(port).use { client ->
                    client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                    client.sendData(1, encodeEnvListCommand(), endStream = true)
                    val thirdOutcome = withTimeout(5.seconds) { outcomes.receive() }
                    assertFalse(thirdOutcome.exceptionOrNull() is CancellationException)
                    assertEquals(1, onDisconnectCalls.get())
                    assertTrue(
                        logs.errorEvents().any { it.throwableProxy.hasCauseMatching(EofException::class.java.name) },
                        "Expected ERROR log for stream.frames business-source EofException, got: ${logs.errorEvents()}",
                    )
                    assertEquals(0, drain.activeCount())
                }
            }
        }

        // 4) BusinessSlowWriter (open HTTP/2 stream with window 0 and no reset) is preserved and logged as ERROR.
        run {
            val drain = CliDrain()
            val framesCancelled = CompletableDeferred<Unit>()
            val onDisconnectCalls = AtomicInteger(0)
            withCliH2Server(
                installRoute = {
                    routing {
                        route(BusinessHttpPrefix) {
                            installCloudCliRoute(
                                authentication = testCliAuthentication(),
                                protocolVersion = TestProtocolVersion,
                                drain = drain,
                                sseWriteTimeout = 150.milliseconds,
                            ) {
                                CliResult.Stream(
                                    frames = flow {
                                        try {
                                            emit(CliStreamFrame.Stdout("x".repeat(4096)))
                                            awaitCancellation()
                                        } finally {
                                            framesCancelled.complete(Unit)
                                        }
                                    },
                                    onDisconnect = { onDisconnectCalls.incrementAndGet() },
                                )
                            }
                        }
                    }
                },
            ) { port, outcomes, logs ->
                H2TestClient.connect(port, initialWindowSize = 0).use { client ->
                    client.sendHeaders(1, cliRequestHeaders(port), endStream = false)
                    client.sendData(1, encodeEnvListCommand(), endStream = true)
                    assertEquals(200, client.awaitHeaders(1).status)

                    val slowOutcome = withTimeout(5.seconds) { outcomes.receive() }
                    assertFalse(slowOutcome.exceptionOrNull() is CancellationException)
                    withTimeout(5.seconds) { framesCancelled.await() }
                    assertEquals(1, onDisconnectCalls.get())
                    assertEquals(0, drain.activeCount())
                    assertTrue(
                        logs.errorEvents().any { it.throwableProxy.hasCauseMatching(BusinessSlowWriter::class.java.name) },
                        "Expected ERROR log for BusinessSlowWriter, got: ${logs.errorEvents()}",
                    )
                }
            }
        }
    }
}
