@file:OptIn(InternalAPI::class)

package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.backend.persistence.BusinessCommandAdmission
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.AccessDeviceToken
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.cio.ChannelReadException
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.InternalAPI
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.ClosedChannelException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.Source
import org.eclipse.jetty.io.EofException
import org.slf4j.LoggerFactory

private const val TestReadFaultHeader = "X-Test-Read-Fault"
private const val TestWriteFaultHeader = "X-Test-Write-Fault"
private const val TestHandlerModeHeader = "X-Test-Handler-Mode"

private class FailingByteReadChannel(
    prefix: ByteArray = ByteArray(0),
    private val failWith: suspend () -> Nothing,
) : ByteReadChannel {
    private val buffer = Buffer().apply {
        if (prefix.isNotEmpty()) write(prefix, 0, prefix.size)
    }

    override val closedCause: Throwable? = null
    override val isClosedForRead: Boolean = false
    override val readBuffer: Source get() = buffer

    override suspend fun awaitContent(min: Int): Boolean {
        failWith()
    }

    override fun cancel(cause: Throwable?) = Unit
}

private class ObservationRecorder {
    val events = CopyOnWriteArrayList<BusinessObservationEvent>()
    private val waiters = ConcurrentHashMap<Pair<String, BusinessStage>, CompletableDeferred<BusinessObservationEvent>>()

    fun record(event: BusinessObservationEvent) {
        events.add(event)
        logBusinessObservation(event)
        waiters.computeIfAbsent(event.requestId to event.stage) { CompletableDeferred() }.complete(event)
    }

    suspend fun awaitStage(
        requestId: String,
        stage: BusinessStage,
        timeout: Duration = 5.seconds,
    ): BusinessObservationEvent = withTimeout(timeout) {
        waiters.computeIfAbsent(requestId to stage) { CompletableDeferred() }.await()
    }

    fun eventsFor(requestId: String): List<BusinessObservationEvent> =
        events.filter { it.requestId == requestId }
}

private data class Http1Response(
    val status: Int,
    val body: String,
)

private fun parseHttp1Response(raw: ByteArray): Http1Response {
    val text = raw.decodeToString()
    val headerEnd = text.indexOf("\r\n\r\n")
    assertTrue(headerEnd >= 0, "Expected HTTP/1.1 header delimiter in response: $text")
    val statusLine = text.substringBefore("\r\n")
    val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
    assertNotNull(status, "Could not parse HTTP status line: $statusLine")
    return Http1Response(status, text.substring(headerEnd + 4))
}

private fun sendRawHttp1(
    port: Int,
    rawRequest: String,
    soTimeoutMs: Int = 5_000,
): ByteArray {
    Socket().use { socket ->
        socket.connect(InetSocketAddress("127.0.0.1", port), 3_000)
        socket.soTimeout = soTimeoutMs
        socket.tcpNoDelay = true
        try {
            socket.getOutputStream().apply {
                write(rawRequest.toByteArray(Charsets.UTF_8))
                flush()
            }
        } catch (_: IOException) {
            // The server may reject and close early (for example 413 or transport abort).
        }
        return readAllAvailable(socket)
    }
}

private fun readAllAvailable(socket: Socket): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    try {
        val input = socket.getInputStream()
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
        }
    } catch (_: IOException) {
        // Transport reset or abrupt close yields whatever bytes arrived before termination.
    }
    return output.toByteArray()
}

private inline fun <T> withCapturedLogs(block: (List<ILoggingEvent>) -> T): T {
    val logger = LoggerFactory.getLogger("io.github.stream29.kodex.app.cloudbackend") as Logger
    val previousLevel = logger.level
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    logger.level = Level.DEBUG
    logger.addAppender(appender)
    return try {
        block(appender.list)
    } finally {
        logger.detachAppender(appender)
        appender.stop()
        logger.level = previousLevel
    }
}

private fun List<ILoggingEvent>.forRequest(requestId: String): List<ILoggingEvent> =
    filter { it.formattedMessage.contains("requestId=$requestId") }

private fun buildInjectedReadFailure(kind: String): Throwable = when (kind) {
    "closed-byte-channel" -> ClosedByteChannelException(EofException("Reset cancel_stream_error"))
    "eof-jetty" -> EofException("Early EOF")
    "eof-io" -> EOFException("Unexpected EOF")
    "closed-channel" -> ClosedChannelException()
    "channel-read-peer-closed" -> ChannelReadException("Channel read failed", IOException("peer reset"))
    "channel-read-no-peer-close" -> ChannelReadException("Channel read failed", IOException("local decode fault"))
    "cancel" -> CancellationException("Caller cancelled request read")
    else -> error("Unknown read fault kind: $kind")
}

private class TestBusinessServer(
    val port: Int,
    val recorder: ObservationRecorder,
    val handlerCalls: AtomicInteger,
    val admissionCalls: AtomicInteger,
    val peerClosedObserved: ConcurrentHashMap<String, Boolean>,
    val siblingEntered: CompletableDeferred<Unit>,
    val releaseSibling: CompletableDeferred<Unit>,
    private val closeServer: () -> Unit,
) : AutoCloseable {
    override fun close() = closeServer()
}

private suspend fun ApplicationCall.failJettyRequestAndAwaitPeerClosed(cause: Throwable) {
    // Jetty 12's Request.fail() dispatches failure listeners through _readInvoker (SerializedInvoker);
    // when Jetty's I/O thread is still draining the invoker, delivery completes asynchronously.
    // Await trackBusinessDisconnect()'s listener before throwing the synthetic channel exception.
    jettyRequestOrNull()?.fail(cause)
    withTimeout(5.seconds) {
        while (!peerClosed()) {
            delay(1.milliseconds)
        }
    }
}

private suspend fun withTestBusinessServer(
    scope: CoroutineScope,
    block: suspend (TestBusinessServer) -> Unit,
) {
    val recorder = ObservationRecorder()
    val handlerCalls = AtomicInteger(0)
    val admissionCalls = AtomicInteger(0)
    val peerClosedObserved = ConcurrentHashMap<String, Boolean>()
    val siblingEntered = CompletableDeferred<Unit>()
    val releaseSibling = CompletableDeferred<Unit>()
    val subscriptions = CloudBusinessSubscriptions(scope, CloudBackendServerConfig())
    val credential = BusinessCredential(BusinessCredentialKey.Device("read-500-test"), null, null) { true }
    val auth = BusinessAuthenticator { call ->
        val fault = call.request.headers[TestReadFaultHeader]
        if (fault != null && fault.endsWith(":channel-read-peer-closed")) {
            // Fail the Jetty request after trackBusinessDisconnect() and before receiveChannel()
            // registers a demand callback, then wait for Jetty's failure listener to mark peerClosed.
            call.failJettyRequestAndAwaitPeerClosed(EofException("peer reset"))
        }
        CloudBusinessIdentity(BusinessCaller.OperatorBearer, credential)
    }
    val admission = BusinessCommandAdmission { admissionCalls.incrementAndGet() }

    val server = embeddedServer(
        Jetty,
        configure = {
            configureCloudJetty(enableHttp2 = true)
            connector {
                host = "127.0.0.1"
                port = 0
            }
        },
    ) {
        installCloudJsonAndStatusPages()
        installCloudCallObservabilityAndCompression()

        receivePipeline.intercept(ApplicationReceivePipeline.After) {
            val spec = context.request.headers[TestReadFaultHeader] ?: return@intercept
            val parts = spec.split(':', limit = 2)
            val stage = parts[0]
            val kind = parts[1]
            val requestId = context.request.headers[HttpHeaders.XRequestId]
            if (requestId != null) {
                peerClosedObserved[requestId] = context.peerClosed()
            }
            val failure = buildInjectedReadFailure(kind)
            when (stage) {
                "channel" -> throw failure
                "probe" -> proceedWith(FailingByteReadChannel { throw failure })
                "midbody" -> proceedWith(FailingByteReadChannel(prefix = "{\"agentIds\":".encodeToByteArray()) { throw failure })
                else -> error("Unknown read fault stage: $stage")
            }
        }

        sendPipeline.intercept(ApplicationSendPipeline.After) {
            val writeFault = context.request.headers[TestWriteFaultHeader] ?: return@intercept
            (subject as? OutgoingContent)?.status?.let { context.response.status(it) }
            context.failJettyRequestAndAwaitPeerClosed(EofException("peer write reset"))
            context.request.headers[HttpHeaders.XRequestId]?.let { requestId ->
                peerClosedObserved[requestId] = context.peerClosed()
            }
            throw when (writeFault) {
                "closed-byte-channel" -> ClosedByteChannelException(EofException("reset"))
                "channel-write" -> ChannelWriteException("Channel write failed", IOException("peer reset"))
                else -> error("Unknown write fault: $writeFault")
            }
        }

        routing {
            route(BusinessHttpPrefix) {
                val routes = CloudBusinessRoutes(
                    root = this,
                    authentication = auth,
                    subscriptions = subscriptions,
                    commandAdmission = admission,
                    observe = recorder::record,
                )
                routes.unary(GlobalBusinessRoutes.readTabs) { _, _ ->
                    handlerCalls.incrementAndGet()
                    when (requestCall.request.headers[TestHandlerModeHeader]) {
                        "bad-request" -> throw BusinessRejected(BusinessErrorCode.INVALID_REQUEST, BusinessEffect.NotApplied, message = "bad tabs")
                        "app-eof" -> throw EOFException("corrupted local snapshot")
                        "internal" -> throw IllegalStateException("database exploded")
                        else -> TabsSnapshot(emptyList(), emptyList())
                    }
                }
                routes.unary(GlobalBusinessRoutes.listDeviceTokens) { _, _ ->
                    handlerCalls.incrementAndGet()
                    if (requestCall.request.headers[TestHandlerModeHeader] == "hold-sibling") {
                        siblingEntered.complete(Unit)
                        releaseSibling.await()
                    }
                    emptyList<AccessDeviceToken>()
                }
                routes.unary(GlobalBusinessRoutes.reportFrontendError) { _, _ ->
                    handlerCalls.incrementAndGet()
                    when (requestCall.request.headers[TestHandlerModeHeader]) {
                        "stopping" -> {
                            val stoppedScope = CoroutineScope(Job().apply { cancel() })
                            CloudAdmission(stoppedScope) {}.run(cancelWithCaller = false) {}
                        }
                        else -> Unit
                    }
                }
            }
        }
    }.start(wait = false)

    val boundPort = withTimeout(5.seconds) {
        while (true) {
            val candidate = server.engine.resolvedConnectors().singleOrNull()?.port ?: 0
            if (candidate > 0) return@withTimeout candidate
            delay(5.milliseconds)
        }
        error("Unreachable")
    }
    val handle = TestBusinessServer(
        port = boundPort,
        recorder = recorder,
        handlerCalls = handlerCalls,
        admissionCalls = admissionCalls,
        peerClosedObserved = peerClosedObserved,
        siblingEntered = siblingEntered,
        releaseSibling = releaseSibling,
        closeServer = { server.stop(100, 1_000) },
    )
    try {
        block(handle)
    } finally {
        handle.close()
    }
}

private class ReadDisconnectH2cStreamState {
    val headerBlocks = CopyOnWriteArrayList<ByteArray>()
    val body = ByteArrayOutputStream()
    val done = CompletableDeferred<Unit>()
}

private class ReadDisconnectH2cTestClient(
    private val serverPort: Int,
) : AutoCloseable {
    private val socket = Socket().apply {
        require(serverPort > 0) { "Expected positive server port, got $serverPort" }
        connect(InetSocketAddress("127.0.0.1", serverPort), 3_000)
        tcpNoDelay = true
        soTimeout = 10_000
    }
    private val input = DataInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()
    private val writeLock = Any()
    private val streams = ConcurrentHashMap<Int, ReadDisconnectH2cStreamState>()
    val goAwayReceived = AtomicBoolean(false)
    private var readerJob: Job? = null

    fun handshake() {
        synchronized(writeLock) {
            output.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(Charsets.US_ASCII))
            // SETTINGS_HEADER_TABLE_SIZE (0x0001) = 0 so server uses static table for :status.
            sendFrameLocked(TYPE_SETTINGS, 0, 0, byteArrayOf(0, 1, 0, 0, 0, 0))
        }
        var gotSettings = false
        var gotAck = false
        while (!gotSettings || !gotAck) {
            val frame = readFrame()
            when {
                frame.type == TYPE_SETTINGS && (frame.flags and FLAG_ACK) == 0 -> {
                    gotSettings = true
                    sendFrame(TYPE_SETTINGS, FLAG_ACK, 0, ByteArray(0))
                }
                frame.type == TYPE_SETTINGS && (frame.flags and FLAG_ACK) != 0 -> {
                    gotAck = true
                }
                frame.type == TYPE_PING && (frame.flags and FLAG_ACK) == 0 -> {
                    sendFrame(TYPE_PING, FLAG_ACK, 0, frame.payload)
                }
                frame.type == TYPE_GOAWAY -> error("Received unexpected GOAWAY during HTTP/2 handshake")
            }
        }
    }

    fun startReader(scope: CoroutineScope) {
        readerJob = scope.launch(Dispatchers.IO) {
            try {
                while (true) {
                    val frame = readFrame()
                    when (frame.type) {
                        TYPE_SETTINGS -> if ((frame.flags and FLAG_ACK) == 0) {
                            sendFrame(TYPE_SETTINGS, FLAG_ACK, 0, ByteArray(0))
                        }
                        TYPE_PING -> if ((frame.flags and FLAG_ACK) == 0) {
                            sendFrame(TYPE_PING, FLAG_ACK, 0, frame.payload)
                        }
                        TYPE_GOAWAY -> {
                            goAwayReceived.set(true)
                            break
                        }
                        TYPE_RST_STREAM -> Unit
                        TYPE_HEADERS -> {
                            val state = streamState(frame.streamId)
                            state.headerBlocks.add(stripFramePayload(frame.flags, frame.payload, allowPriority = true))
                            if ((frame.flags and FLAG_END_STREAM) != 0) state.done.complete(Unit)
                        }
                        TYPE_DATA -> {
                            val state = streamState(frame.streamId)
                            val data = stripFramePayload(frame.flags, frame.payload, allowPriority = false)
                            if (data.isNotEmpty()) {
                                synchronized(state.body) { state.body.write(data) }
                                sendWindowUpdate(0, data.size)
                                if ((frame.flags and FLAG_END_STREAM) == 0) {
                                    sendWindowUpdate(frame.streamId, data.size)
                                }
                            }
                            if ((frame.flags and FLAG_END_STREAM) != 0) state.done.complete(Unit)
                        }
                    }
                }
            } catch (_: IOException) {
                // Socket closed during teardown.
            }
        }
    }

    fun sendHeaders(
        streamId: Int,
        method: String,
        path: String,
        headers: List<Pair<String, String>>,
        endStream: Boolean,
    ) {
        val block = ByteArrayOutputStream().apply {
            writeHpackLiteral(":method", method)
            writeHpackLiteral(":scheme", "http")
            writeHpackLiteral(":authority", "127.0.0.1:$serverPort")
            writeHpackLiteral(":path", path)
            for ((name, value) in headers) {
                writeHpackLiteral(name.lowercase(), value)
            }
        }.toByteArray()
        val flags = FLAG_END_HEADERS or if (endStream) FLAG_END_STREAM else 0
        sendFrame(TYPE_HEADERS, flags, streamId, block)
    }

    fun sendData(streamId: Int, data: ByteArray, endStream: Boolean) {
        val flags = if (endStream) FLAG_END_STREAM else 0
        sendFrame(TYPE_DATA, flags, streamId, data)
    }

    fun sendRstStream(streamId: Int, errorCode: Int = ERROR_CANCEL) {
        val payload = byteArrayOf(
            ((errorCode ushr 24) and 0xFF).toByte(),
            ((errorCode ushr 16) and 0xFF).toByte(),
            ((errorCode ushr 8) and 0xFF).toByte(),
            (errorCode and 0xFF).toByte(),
        )
        sendFrame(TYPE_RST_STREAM, 0, streamId, payload)
    }

    fun streamState(streamId: Int): ReadDisconnectH2cStreamState =
        streams.computeIfAbsent(streamId) { ReadDisconnectH2cStreamState() }

    private fun sendWindowUpdate(streamId: Int, increment: Int) {
        val payload = byteArrayOf(
            ((increment ushr 24) and 0x7F).toByte(),
            ((increment ushr 16) and 0xFF).toByte(),
            ((increment ushr 8) and 0xFF).toByte(),
            (increment and 0xFF).toByte(),
        )
        sendFrame(TYPE_WINDOW_UPDATE, 0, streamId, payload)
    }

    private fun sendFrame(type: Int, flags: Int, streamId: Int, payload: ByteArray) {
        synchronized(writeLock) {
            sendFrameLocked(type, flags, streamId, payload)
        }
    }

    private fun sendFrameLocked(type: Int, flags: Int, streamId: Int, payload: ByteArray) {
        val length = payload.size
        val header = byteArrayOf(
            ((length ushr 16) and 0xFF).toByte(),
            ((length ushr 8) and 0xFF).toByte(),
            (length and 0xFF).toByte(),
            (type and 0xFF).toByte(),
            (flags and 0xFF).toByte(),
            ((streamId ushr 24) and 0x7F).toByte(),
            ((streamId ushr 16) and 0xFF).toByte(),
            ((streamId ushr 8) and 0xFF).toByte(),
            (streamId and 0xFF).toByte(),
        )
        output.write(header)
        if (payload.isNotEmpty()) output.write(payload)
        output.flush()
    }

    private fun readFrame(): H2Frame {
        val header = ByteArray(9)
        input.readFully(header)
        val length = ((header[0].toInt() and 0xFF) shl 16) or
            ((header[1].toInt() and 0xFF) shl 8) or
            (header[2].toInt() and 0xFF)
        val type = header[3].toInt() and 0xFF
        val flags = header[4].toInt() and 0xFF
        val streamId = ((header[5].toInt() and 0x7F) shl 24) or
            ((header[6].toInt() and 0xFF) shl 16) or
            ((header[7].toInt() and 0xFF) shl 8) or
            (header[8].toInt() and 0xFF)
        val payload = ByteArray(length)
        if (length > 0) input.readFully(payload)
        return H2Frame(type, flags, streamId, payload)
    }

    override fun close() {
        readerJob?.cancel()
        runCatching { socket.close() }
    }

    private class H2Frame(val type: Int, val flags: Int, val streamId: Int, val payload: ByteArray)

    companion object {
        const val TYPE_DATA = 0x00
        const val TYPE_HEADERS = 0x01
        const val TYPE_RST_STREAM = 0x03
        const val TYPE_SETTINGS = 0x04
        const val TYPE_PING = 0x06
        const val TYPE_GOAWAY = 0x07
        const val TYPE_WINDOW_UPDATE = 0x08

        const val FLAG_END_STREAM = 0x01
        const val FLAG_ACK = 0x01
        const val FLAG_END_HEADERS = 0x04
        const val FLAG_PADDED = 0x08
        const val FLAG_PRIORITY = 0x20

        const val ERROR_CANCEL = 0x08
    }
}

private fun ByteArrayOutputStream.writeHpackLiteral(name: String, value: String) {
    // RFC 7541 section 6.2.2: Literal Header Field without Indexing - New Name.
    write(0x00)
    writeHpackString(name)
    writeHpackString(value)
}

private fun ByteArrayOutputStream.writeHpackString(text: String) {
    val bytes = text.toByteArray(Charsets.UTF_8)
    val length = bytes.size
    if (length < 127) {
        write(length)
    } else {
        write(127)
        var remaining = length - 127
        while (remaining >= 128) {
            write((remaining and 0x7F) or 0x80)
            remaining = remaining ushr 7
        }
        write(remaining)
    }
    write(bytes)
}

private fun stripFramePayload(flags: Int, payload: ByteArray, allowPriority: Boolean): ByteArray {
    var start = 0
    var end = payload.size
    if ((flags and ReadDisconnectH2cTestClient.FLAG_PADDED) != 0) {
        val padLength = payload[start++].toInt() and 0xFF
        end -= padLength
    }
    if (allowPriority && (flags and ReadDisconnectH2cTestClient.FLAG_PRIORITY) != 0) {
        start += 5
    }
    return payload.copyOfRange(start, end)
}

private fun decodeHpackStatus(block: ByteArray): Int? {
    var offset = 0
    while (offset < block.size) {
        val first = block[offset].toInt() and 0xFF
        // Dynamic table size update (RFC 7541 section 6.3): 001xxxxx
        if ((first and 0xE0) == 0x20) {
            offset++
            if ((first and 0x1F) == 0x1F) {
                while (offset < block.size && (block[offset++].toInt() and 0x80) != 0) {
                    // skip varint continuation bytes
                }
            }
            continue
        }
        // Static indexed header field (RFC 7541 section 6.1): 1xxxxxxx
        if ((first and 0x80) != 0) {
            return when (first and 0x7F) {
                8 -> 200
                9 -> 204
                10 -> 206
                11 -> 304
                12 -> 400
                13 -> 404
                14 -> 500
                else -> null
            }
        }
        return null
    }
    return null
}

private fun assertSingleRequestReadDisconnect(
    requestId: String,
    recorder: ObservationRecorder,
    logs: List<ILoggingEvent>,
    expectedProto: String,
    expectedFailureToken: String,
) {
    val events = recorder.eventsFor(requestId)
    val readEvents = events.filter { it.stage == BusinessStage.RequestRead }
    val endEvents = events.filter { it.stage == BusinessStage.End }
    assertEquals(1, readEvents.size, "Expected single RequestRead event for $requestId: $events")
    assertEquals(1, endEvents.size, "Expected single End event for $requestId: $events")
    assertTrue(events.none { it.stage == BusinessStage.Admission }, "Admission must not run on read disconnect: $events")
    assertTrue(events.none { it.stage == BusinessStage.Handler }, "Handler must not run on read disconnect: $events")
    assertTrue(events.none { it.stage == BusinessStage.ResponseWrite }, "ResponseWrite must not run on read disconnect: $events")

    val readEvent = readEvents.single()
    assertEquals(BusinessOutcome.Cancelled, readEvent.outcome)
    assertNull(readEvent.status)
    assertNull(readEvent.code)
    assertNull(readEvent.writeFailure)
    val readFailure = assertNotNull(readEvent.readFailure)
    assertTrue(readFailure.contains(expectedFailureToken), "Expected $expectedFailureToken in readFailure=$readFailure")

    val endEvent = endEvents.single()
    assertEquals(BusinessOutcome.Cancelled, endEvent.outcome)
    assertNull(endEvent.status)
    assertNull(endEvent.code)
    assertNull(endEvent.readFailure)
    assertNull(endEvent.writeFailure)
    assertEquals(expectedProto, endEvent.proto)

    val reqLogs = logs.forRequest(requestId)
    assertTrue(reqLogs.none { it.level == Level.ERROR }, "Unexpected ERROR log for $requestId: $reqLogs")
    val readLog = reqLogs.singleOrNull { it.formattedMessage.contains("stage=RequestRead ") }
    assertNotNull(readLog, "Expected INFO log for RequestRead ($requestId): $reqLogs")
    assertEquals(Level.INFO, readLog.level)
    assertTrue(readLog.formattedMessage.contains("outcome=Cancelled"))
    assertTrue(readLog.formattedMessage.contains("readFailure="))
    assertFalse(readLog.formattedMessage.contains("writeFailure="))

    val endLog = reqLogs.singleOrNull { it.formattedMessage.contains("stage=End ") }
    assertNotNull(endLog, "Expected formatted End log ($requestId): $reqLogs")
    assertTrue(endLog.formattedMessage.contains("outcome=Cancelled"))
    assertTrue(endLog.formattedMessage.contains("status=null code=null"))
    assertTrue(endLog.formattedMessage.contains("writeFailure=none"))
}

val cloudBusinessRequestReadDisconnectTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("readBody transport close exceptions across all three read boundaries classify as single RequestRead/Cancelled") {
        coroutineScope {
            withCapturedLogs { logs ->
                withTestBusinessServer(this) { server ->
                    val disconnectCases = listOf(
                        "closed-byte-channel" to "ClosedByteChannelException",
                        "eof-jetty" to "EofException",
                        "eof-io" to "EOFException",
                        "closed-channel" to "ClosedChannelException",
                        "channel-read-peer-closed" to "ChannelReadException",
                    )

                    for ((kind, token) in disconnectCases) {
                        // 1. Bodyless route 1-byte probe (G01)
                        run {
                            val requestId = UUID.randomUUID().toString()
                            val raw = "GET /api/access/device-tokens HTTP/1.1\r\n" +
                                "Host: 127.0.0.1:${server.port}\r\n" +
                                "X-Request-Id: $requestId\r\n" +
                                "$TestReadFaultHeader: probe:$kind\r\n" +
                                "Connection: close\r\n\r\n"
                            val response = withContext(Dispatchers.IO) { sendRawHttp1(server.port, raw) }
                            server.recorder.awaitStage(requestId, BusinessStage.End)
                            assertEquals(0, response.size, "Bodyless probe disconnect ($kind) must not emit HTTP 200 or 500")
                            if (kind == "channel-read-peer-closed") {
                                assertEquals(true, server.peerClosedObserved[requestId])
                            }
                            assertSingleRequestReadDisconnect(requestId, server.recorder, logs, "h1", token)
                        }

                        // 2. Body route receiveChannel() acquisition (G121)
                        run {
                            val requestId = UUID.randomUUID().toString()
                            val body = """{"agentIds":[]}"""
                            val raw = "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                "Host: 127.0.0.1:${server.port}\r\n" +
                                "X-Request-Id: $requestId\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${body.length}\r\n" +
                                "$TestReadFaultHeader: channel:$kind\r\n" +
                                "Connection: close\r\n\r\n" +
                                body
                            val response = withContext(Dispatchers.IO) { sendRawHttp1(server.port, raw) }
                            server.recorder.awaitStage(requestId, BusinessStage.End)
                            assertEquals(0, response.size, "receiveChannel disconnect ($kind) must not emit HTTP 200 or 500")
                            if (kind == "channel-read-peer-closed") {
                                assertEquals(true, server.peerClosedObserved[requestId])
                            }
                            assertSingleRequestReadDisconnect(requestId, server.recorder, logs, "h1", token)
                        }

                        // 3. Body route read loop + NeverReplay command admission gate (G26)
                        run {
                            val requestId = UUID.randomUUID().toString()
                            val body = """{"message":"frontend error"}"""
                            val raw = "POST /api/frontend-errors HTTP/1.1\r\n" +
                                "Host: 127.0.0.1:${server.port}\r\n" +
                                "X-Request-Id: $requestId\r\n" +
                                "$BusinessCommandNonceHeader: nonce-$requestId\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${body.length}\r\n" +
                                "$TestReadFaultHeader: midbody:$kind\r\n" +
                                "Connection: close\r\n\r\n" +
                                body
                            val response = withContext(Dispatchers.IO) { sendRawHttp1(server.port, raw) }
                            server.recorder.awaitStage(requestId, BusinessStage.End)
                            assertEquals(0, response.size, "Mid-body read disconnect ($kind) must not emit HTTP 200 or 500")
                            assertSingleRequestReadDisconnect(requestId, server.recorder, logs, "h1", token)
                        }
                    }

                    assertEquals(0, server.admissionCalls.get(), "Read disconnect must never invoke command admission")
                    assertEquals(0, server.handlerCalls.get(), "Read disconnect must never enter Handler")

                    // Negative control: ChannelReadException without peerClosed() stays 500 INTERNAL + ERROR.
                    val nonDisconnectId = UUID.randomUUID().toString()
                    val body = """{"agentIds":[]}"""
                    val nonDisconnectRaw = "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:${server.port}\r\n" +
                        "X-Request-Id: $nonDisconnectId\r\n" +
                        "Content-Type: application/json; charset=utf-8\r\n" +
                        "Content-Length: ${body.length}\r\n" +
                        "$TestReadFaultHeader: midbody:channel-read-no-peer-close\r\n" +
                        "Connection: close\r\n\r\n" +
                        body
                    val nonDisconnectReply = parseHttp1Response(
                        withContext(Dispatchers.IO) { sendRawHttp1(server.port, nonDisconnectRaw) },
                    )
                    server.recorder.awaitStage(nonDisconnectId, BusinessStage.End)
                    assertEquals(false, server.peerClosedObserved[nonDisconnectId])
                    assertEquals(500, nonDisconnectReply.status)
                    val nonDisconnectError = BusinessJson.decode(BusinessError.serializer(), nonDisconnectReply.body.encodeToByteArray())
                    assertEquals(BusinessErrorCode.INTERNAL, nonDisconnectError.code)
                    val nonDisconnectEvents = server.recorder.eventsFor(nonDisconnectId)
                    assertTrue(nonDisconnectEvents.none { it.stage == BusinessStage.RequestRead })
                    assertEquals(BusinessErrorCode.INTERNAL, nonDisconnectEvents.single { it.stage == BusinessStage.End }.code)
                    assertTrue(logs.forRequest(nonDisconnectId).any { it.level == Level.ERROR })
                }
            }
        }
    }

    test("real HTTP/1.1 half-closed truncated request body aborts transport without writing 200 or 500") {
        coroutineScope {
            withCapturedLogs { logs ->
                withTestBusinessServer(this) { server ->
                    val requestId = UUID.randomUUID().toString()
                    val response = withContext(Dispatchers.IO) {
                        Socket().use { socket ->
                            socket.connect(InetSocketAddress("127.0.0.1", server.port), 3_000)
                            socket.soTimeout = 5_000
                            socket.tcpNoDelay = true
                            val partial = "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                "Host: 127.0.0.1:${server.port}\r\n" +
                                "X-Request-Id: $requestId\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: 100\r\n" +
                                "Connection: close\r\n\r\n" +
                                """{"agentIds"""
                            socket.getOutputStream().write(partial.toByteArray(Charsets.UTF_8))
                            socket.getOutputStream().flush()
                            server.recorder.awaitStage(requestId, BusinessStage.Auth)
                            // Half-close client output while keeping input open to catch any erroneous 200/500.
                            socket.shutdownOutput()
                            readAllAvailable(socket)
                        }
                    }
                    server.recorder.awaitStage(requestId, BusinessStage.End)
                    assertEquals(0, response.size, "Half-closed truncated body must not receive HTTP 200 or 500")
                    assertEquals(0, server.handlerCalls.get())
                    assertSingleRequestReadDisconnect(requestId, server.recorder, logs, "h1", "ClosedByteChannelException")
                }
            }
        }
    }

    test("real HTTP/2 stream resets during body and bodyless readBody isolate sibling and subsequent streams") {
        coroutineScope {
            withCapturedLogs { logs ->
                withTestBusinessServer(this) { server ->
                    withContext(Dispatchers.IO) { ReadDisconnectH2cTestClient(server.port) }.use { h2 ->
                        withContext(Dispatchers.IO) { h2.handshake() }
                        h2.startReader(this)

                        val resetBodyId = UUID.randomUUID().toString()
                        val siblingId = UUID.randomUUID().toString()
                        val resetBodylessId = UUID.randomUUID().toString()
                        val followupId = UUID.randomUUID().toString()

                        // Stream 1: body route (G121) sending incomplete body without END_STREAM.
                        withContext(Dispatchers.IO) {
                            h2.sendHeaders(
                                streamId = 1,
                                method = "POST",
                                path = "/api/session-catalog/tabs",
                                headers = listOf(
                                    "x-request-id" to resetBodyId,
                                    "content-type" to "application/json; charset=utf-8",
                                    "content-length" to "100",
                                ),
                                endStream = false,
                            )
                            h2.sendData(streamId = 1, data = """{"agentIds""".encodeToByteArray(), endStream = false)
                        }

                        // Stream 3: concurrent healthy sibling stream on the same HTTP/2 connection.
                        withContext(Dispatchers.IO) {
                            h2.sendHeaders(
                                streamId = 3,
                                method = "GET",
                                path = "/api/access/device-tokens",
                                headers = listOf(
                                    "x-request-id" to siblingId,
                                    TestHandlerModeHeader.lowercase() to "hold-sibling",
                                ),
                                endStream = true,
                            )
                        }

                        server.recorder.awaitStage(resetBodyId, BusinessStage.Auth)
                        withTimeout(5.seconds) { server.siblingEntered.await() }

                        // Reset Stream 1 while Stream 3 is actively in flight on the same connection.
                        withContext(Dispatchers.IO) { h2.sendRstStream(streamId = 1) }
                        server.recorder.awaitStage(resetBodyId, BusinessStage.End)
                        assertSingleRequestReadDisconnect(resetBodyId, server.recorder, logs, "h2", "EofException")
                        assertTrue(h2.streamState(1).headerBlocks.isEmpty(), "Reset stream 1 must not receive HEADERS")

                        // Stream 3 must finish cleanly on the same HTTP/2 connection.
                        server.releaseSibling.complete(Unit)
                        withTimeout(5.seconds) { h2.streamState(3).done.await() }
                        server.recorder.awaitStage(siblingId, BusinessStage.End)
                        assertEquals(200, decodeHpackStatus(h2.streamState(3).headerBlocks.single()))
                        assertEquals("[]", h2.streamState(3).body.toByteArray().decodeToString())
                        val siblingEnd = server.recorder.eventsFor(siblingId).single { it.stage == BusinessStage.End }
                        assertEquals(BusinessOutcome.Ok, siblingEnd.outcome)
                        assertEquals(200, siblingEnd.status)
                        assertEquals("h2", siblingEnd.proto)

                        // Stream 5: bodyless route (G01) without END_STREAM, reset during 1-byte readBody probe.
                        withContext(Dispatchers.IO) {
                            h2.sendHeaders(
                                streamId = 5,
                                method = "GET",
                                path = "/api/access/device-tokens",
                                headers = listOf("x-request-id" to resetBodylessId),
                                endStream = false,
                            )
                        }
                        server.recorder.awaitStage(resetBodylessId, BusinessStage.Auth)
                        withContext(Dispatchers.IO) { h2.sendRstStream(streamId = 5) }
                        server.recorder.awaitStage(resetBodylessId, BusinessStage.End)
                        assertSingleRequestReadDisconnect(resetBodylessId, server.recorder, logs, "h2", "EofException")
                        assertTrue(h2.streamState(5).headerBlocks.isEmpty(), "Reset stream 5 must not receive HEADERS")

                        // Stream 7: subsequent healthy body request on the same HTTP/2 connection.
                        val validPayload = """{"agentIds":[]}""".encodeToByteArray()
                        withContext(Dispatchers.IO) {
                            h2.sendHeaders(
                                streamId = 7,
                                method = "POST",
                                path = "/api/session-catalog/tabs",
                                headers = listOf(
                                    "x-request-id" to followupId,
                                    "content-type" to "application/json; charset=utf-8",
                                    "content-length" to validPayload.size.toString(),
                                ),
                                endStream = false,
                            )
                            h2.sendData(streamId = 7, data = validPayload, endStream = true)
                        }
                        withTimeout(5.seconds) { h2.streamState(7).done.await() }
                        server.recorder.awaitStage(followupId, BusinessStage.End)
                        assertEquals(200, decodeHpackStatus(h2.streamState(7).headerBlocks.single()))
                        assertEquals(
                            TabsSnapshot(emptyList(), emptyList()),
                            BusinessJson.decode(TabsSnapshot.serializer(), h2.streamState(7).body.toByteArray()),
                        )
                        assertFalse(h2.goAwayReceived.get(), "HTTP/2 connection must not receive GOAWAY after stream resets")
                        assertEquals(2, server.handlerCalls.get(), "Only healthy streams 3 and 7 should invoke Handler")
                    }
                }
            }
        }
    }

    test("three failure classes and G26 independent write classification remain distinct") {
        coroutineScope {
            withCapturedLogs { logs ->
                withTestBusinessServer(this) { server ->
                    // Class 1: Request read disconnect on G26 (never admits or enters Handler).
                    val readDisconnectId = UUID.randomUUID().toString()
                    val g26Body = """{"message":"boom"}"""
                    withContext(Dispatchers.IO) {
                        sendRawHttp1(
                            server.port,
                            "POST /api/frontend-errors HTTP/1.1\r\n" +
                                "Host: 127.0.0.1:${server.port}\r\n" +
                                "X-Request-Id: $readDisconnectId\r\n" +
                                "$BusinessCommandNonceHeader: nonce-$readDisconnectId\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${g26Body.length}\r\n" +
                                "$TestReadFaultHeader: midbody:closed-byte-channel\r\n" +
                                "Connection: close\r\n\r\n" +
                                g26Body,
                        )
                    }
                    server.recorder.awaitStage(readDisconnectId, BusinessStage.End)
                    assertSingleRequestReadDisconnect(readDisconnectId, server.recorder, logs, "h1", "ClosedByteChannelException")
                    assertEquals(0, server.admissionCalls.get())
                    assertEquals(0, server.handlerCalls.get())

                    // Class 2: Business success (G26 204) + response write disconnect.
                    val g26WriteDisconnectId = UUID.randomUUID().toString()
                    withContext(Dispatchers.IO) {
                        sendRawHttp1(
                            server.port,
                            "POST /api/frontend-errors HTTP/1.1\r\n" +
                                "Host: 127.0.0.1:${server.port}\r\n" +
                                "X-Request-Id: $g26WriteDisconnectId\r\n" +
                                "$BusinessCommandNonceHeader: nonce-$g26WriteDisconnectId\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${g26Body.length}\r\n" +
                                "$TestWriteFaultHeader: closed-byte-channel\r\n" +
                                "Connection: close\r\n\r\n" +
                                g26Body,
                        )
                    }
                    server.recorder.awaitStage(g26WriteDisconnectId, BusinessStage.End)
                    val g26WriteEvents = server.recorder.eventsFor(g26WriteDisconnectId)
                    assertTrue(g26WriteEvents.none { it.stage == BusinessStage.RequestRead })
                    assertEquals(BusinessOutcome.Ok, g26WriteEvents.single { it.stage == BusinessStage.Handler }.outcome)
                    val writeEvent = g26WriteEvents.single { it.stage == BusinessStage.ResponseWrite }
                    assertEquals(BusinessOutcome.Cancelled, writeEvent.outcome)
                    assertNull(writeEvent.readFailure)
                    assertNotNull(writeEvent.writeFailure)
                    val writeEnd = g26WriteEvents.single { it.stage == BusinessStage.End }
                    assertEquals(BusinessOutcome.Ok, writeEnd.outcome)
                    assertEquals(204, writeEnd.status)
                    assertNull(writeEnd.code)
                    assertNotNull(writeEnd.writeFailure)
                    assertTrue(logs.forRequest(g26WriteDisconnectId).none { it.level == Level.ERROR })

                    // Class 3a: Domain business failure (400 INVALID_REQUEST) + response write disconnect.
                    val badRequestWriteId = UUID.randomUUID().toString()
                    val tabsBody = """{"agentIds":[]}"""
                    withContext(Dispatchers.IO) {
                        sendRawHttp1(
                            server.port,
                            "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                "Host: 127.0.0.1:${server.port}\r\n" +
                                "X-Request-Id: $badRequestWriteId\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${tabsBody.length}\r\n" +
                                "$TestHandlerModeHeader: bad-request\r\n" +
                                "$TestWriteFaultHeader: channel-write\r\n" +
                                "Connection: close\r\n\r\n" +
                                tabsBody,
                        )
                    }
                    server.recorder.awaitStage(badRequestWriteId, BusinessStage.End)
                    assertEquals(true, server.peerClosedObserved[badRequestWriteId])
                    val badReqEvents = server.recorder.eventsFor(badRequestWriteId)
                    assertTrue(badReqEvents.none { it.stage == BusinessStage.RequestRead })
                    assertEquals(BusinessErrorCode.INVALID_REQUEST, badReqEvents.single { it.stage == BusinessStage.Handler }.code)
                    assertEquals(BusinessOutcome.Cancelled, badReqEvents.single { it.stage == BusinessStage.ResponseWrite }.outcome)
                    val badReqEnd = badReqEvents.single { it.stage == BusinessStage.End }
                    assertEquals(BusinessOutcome.Error, badReqEnd.outcome)
                    assertEquals(400, badReqEnd.status)
                    assertEquals(BusinessErrorCode.INVALID_REQUEST, badReqEnd.code)
                    assertNotNull(badReqEnd.writeFailure)

                    // Class 3b: Real internal failure (500 INTERNAL) + response write disconnect retains 500 + ERROR.
                    val internalWriteId = UUID.randomUUID().toString()
                    withContext(Dispatchers.IO) {
                        sendRawHttp1(
                            server.port,
                            "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                "Host: 127.0.0.1:${server.port}\r\n" +
                                "X-Request-Id: $internalWriteId\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${tabsBody.length}\r\n" +
                                "$TestHandlerModeHeader: internal\r\n" +
                                "$TestWriteFaultHeader: closed-byte-channel\r\n" +
                                "Connection: close\r\n\r\n" +
                                tabsBody,
                        )
                    }
                    server.recorder.awaitStage(internalWriteId, BusinessStage.End)
                    val internalEvents = server.recorder.eventsFor(internalWriteId)
                    assertTrue(internalEvents.none { it.stage == BusinessStage.RequestRead })
                    assertEquals(BusinessOutcome.Cancelled, internalEvents.single { it.stage == BusinessStage.ResponseWrite }.outcome)
                    val internalEnd = internalEvents.single { it.stage == BusinessStage.End }
                    assertEquals(BusinessOutcome.Error, internalEnd.outcome)
                    assertEquals(500, internalEnd.status)
                    assertEquals(BusinessErrorCode.INTERNAL, internalEnd.code)
                    assertNotNull(internalEnd.writeFailure)
                    assertTrue(logs.forRequest(internalWriteId).any { it.level == Level.ERROR })
                }
            }
        }
    }

    test("normal EOF, 400, 415, 413, shutdown 503 not_applied, and genuine 500 remain intact") {
        coroutineScope {
            withCapturedLogs { logs ->
                withTestBusinessServer(this) { server ->
                    // Normal EOF on bodyless route (G01).
                    val normalGetId = UUID.randomUUID().toString()
                    val normalGet = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "GET /api/access/device-tokens HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $normalGetId\r\n" +
                                    "Connection: close\r\n\r\n",
                            )
                        },
                    )
                    server.recorder.awaitStage(normalGetId, BusinessStage.End)
                    assertEquals(200, normalGet.status)
                    assertEquals("[]", normalGet.body)
                    assertTrue(server.recorder.eventsFor(normalGetId).none { it.stage == BusinessStage.RequestRead })

                    // Normal G26 204 No Content.
                    val normalG26Id = UUID.randomUUID().toString()
                    val normalG26Body = """{"message":"normal report"}"""
                    val normalG26 = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "POST /api/frontend-errors HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $normalG26Id\r\n" +
                                    "$BusinessCommandNonceHeader: nonce-$normalG26Id\r\n" +
                                    "Content-Type: application/json; charset=utf-8\r\n" +
                                    "Content-Length: ${normalG26Body.length}\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    normalG26Body,
                            )
                        },
                    )
                    server.recorder.awaitStage(normalG26Id, BusinessStage.End)
                    assertEquals(204, normalG26.status)
                    assertEquals("", normalG26.body)
                    assertTrue(server.recorder.eventsFor(normalG26Id).none { it.stage == BusinessStage.RequestRead })

                    // 400: invalid negative Content-Length.
                    val badLenId = UUID.randomUUID().toString()
                    val badLen = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $badLenId\r\n" +
                                    "Content-Type: application/json; charset=utf-8\r\n" +
                                    "Content-Length: -1\r\n" +
                                    "Connection: close\r\n\r\n",
                            )
                        },
                    )
                    assertEquals(400, badLen.status)

                    // 400: bodyless route with Content-Length > 0.
                    val bodylessLenId = UUID.randomUUID().toString()
                    val bodylessLen = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "GET /api/access/device-tokens HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $bodylessLenId\r\n" +
                                    "Content-Length: 4\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    "body",
                            )
                        },
                    )
                    server.recorder.awaitStage(bodylessLenId, BusinessStage.End)
                    assertEquals(400, bodylessLen.status)
                    assertEquals(
                        BusinessErrorCode.INVALID_REQUEST,
                        BusinessJson.decode(BusinessError.serializer(), bodylessLen.body.encodeToByteArray()).code,
                    )
                    assertTrue(server.recorder.eventsFor(bodylessLenId).none { it.stage == BusinessStage.RequestRead })

                    // 400: bodyless route with chunked non-empty body caught by 1-byte probe.
                    val bodylessChunkId = UUID.randomUUID().toString()
                    val bodylessChunk = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "GET /api/access/device-tokens HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $bodylessChunkId\r\n" +
                                    "Transfer-Encoding: chunked\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    "1\r\nx\r\n0\r\n\r\n",
                            )
                        },
                    )
                    server.recorder.awaitStage(bodylessChunkId, BusinessStage.End)
                    assertEquals(400, bodylessChunk.status)
                    assertEquals(
                        BusinessErrorCode.INVALID_REQUEST,
                        BusinessJson.decode(BusinessError.serializer(), bodylessChunk.body.encodeToByteArray()).code,
                    )
                    assertTrue(server.recorder.eventsFor(bodylessChunkId).none { it.stage == BusinessStage.RequestRead })

                    // 400: malformed JSON after clean normal EOF.
                    val badJsonId = UUID.randomUUID().toString()
                    val badJsonPayload = """{"agentIds":"""
                    val badJson = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $badJsonId\r\n" +
                                    "Content-Type: application/json; charset=utf-8\r\n" +
                                    "Content-Length: ${badJsonPayload.length}\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    badJsonPayload,
                            )
                        },
                    )
                    server.recorder.awaitStage(badJsonId, BusinessStage.End)
                    assertEquals(400, badJson.status)
                    assertEquals(
                        BusinessErrorCode.INVALID_REQUEST,
                        BusinessJson.decode(BusinessError.serializer(), badJson.body.encodeToByteArray()).code,
                    )
                    assertTrue(server.recorder.eventsFor(badJsonId).none { it.stage == BusinessStage.RequestRead })

                    // 415: unsupported Content-Encoding and unsupported Content-Type.
                    val badEncodingId = UUID.randomUUID().toString()
                    val badEncoding = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $badEncodingId\r\n" +
                                    "Content-Encoding: gzip\r\n" +
                                    "Content-Type: application/json; charset=utf-8\r\n" +
                                    "Content-Length: 2\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    "{}",
                            )
                        },
                    )
                    server.recorder.awaitStage(badEncodingId, BusinessStage.End)
                    assertEquals(415, badEncoding.status)
                    assertEquals(
                        BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE,
                        BusinessJson.decode(BusinessError.serializer(), badEncoding.body.encodeToByteArray()).code,
                    )

                    val badTypeId = UUID.randomUUID().toString()
                    val badType = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $badTypeId\r\n" +
                                    "Content-Type: text/plain\r\n" +
                                    "Content-Length: 2\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    "{}",
                            )
                        },
                    )
                    server.recorder.awaitStage(badTypeId, BusinessStage.End)
                    assertEquals(415, badType.status)
                    assertEquals(
                        BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE,
                        BusinessJson.decode(BusinessError.serializer(), badType.body.encodeToByteArray()).code,
                    )

                    // 413: declared Content-Length over budget and chunked stream over budget.
                    val tooLargeHeaderId = UUID.randomUUID().toString()
                    val limitBytes = GlobalBusinessRoutes.readTabs.requestBytes
                    val tooLargeHeader = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $tooLargeHeaderId\r\n" +
                                    "Content-Type: application/json; charset=utf-8\r\n" +
                                    "Content-Length: ${limitBytes + 1}\r\n" +
                                    "Connection: close\r\n\r\n",
                            )
                        },
                    )
                    server.recorder.awaitStage(tooLargeHeaderId, BusinessStage.End)
                    assertEquals(413, tooLargeHeader.status)
                    assertEquals(
                        BusinessErrorCode.REQUEST_TOO_LARGE,
                        BusinessJson.decode(BusinessError.serializer(), tooLargeHeader.body.encodeToByteArray()).code,
                    )

                    val tooLargeChunkId = UUID.randomUUID().toString()
                    val oversizeChunk = "a".repeat(limitBytes + 1)
                    val tooLargeChunk = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $tooLargeChunkId\r\n" +
                                    "Content-Type: application/json; charset=utf-8\r\n" +
                                    "Transfer-Encoding: chunked\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    "${(limitBytes + 1).toString(16)}\r\n$oversizeChunk\r\n0\r\n\r\n",
                            )
                        },
                    )
                    server.recorder.awaitStage(tooLargeChunkId, BusinessStage.End)
                    assertEquals(413, tooLargeChunk.status)
                    assertEquals(
                        BusinessErrorCode.REQUEST_TOO_LARGE,
                        BusinessJson.decode(BusinessError.serializer(), tooLargeChunk.body.encodeToByteArray()).code,
                    )

                    // 503 UNAVAILABLE / not_applied during shutdown admission on G26.
                    val stoppingId = UUID.randomUUID().toString()
                    val g26Payload = """{"message":"during shutdown"}"""
                    val stopping = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "POST /api/frontend-errors HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $stoppingId\r\n" +
                                    "$BusinessCommandNonceHeader: nonce-$stoppingId\r\n" +
                                    "Content-Type: application/json; charset=utf-8\r\n" +
                                    "Content-Length: ${g26Payload.length}\r\n" +
                                    "$TestHandlerModeHeader: stopping\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    g26Payload,
                            )
                        },
                    )
                    server.recorder.awaitStage(stoppingId, BusinessStage.End)
                    assertEquals(503, stopping.status)
                    val stoppingError = BusinessJson.decode(BusinessError.serializer(), stopping.body.encodeToByteArray())
                    assertEquals(BusinessErrorCode.UNAVAILABLE, stoppingError.code)
                    assertEquals(BusinessEffect.NotApplied, stoppingError.effect)
                    val stoppingEnd = server.recorder.eventsFor(stoppingId).single { it.stage == BusinessStage.End }
                    assertEquals(BusinessEffect.NotApplied, stoppingEnd.effect)
                    assertTrue(logs.forRequest(stoppingId).none { it.level == Level.ERROR })

                    // Genuine 500 INTERNAL + ERROR log when Handler throws EOFException from an application source.
                    val appEofId = UUID.randomUUID().toString()
                    val tabsBody = """{"agentIds":[]}"""
                    val appEof = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                server.port,
                                "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $appEofId\r\n" +
                                    "Content-Type: application/json; charset=utf-8\r\n" +
                                    "Content-Length: ${tabsBody.length}\r\n" +
                                    "$TestHandlerModeHeader: app-eof\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    tabsBody,
                            )
                        },
                    )
                    server.recorder.awaitStage(appEofId, BusinessStage.End)
                    assertEquals(500, appEof.status)
                    assertEquals(
                        BusinessErrorCode.INTERNAL,
                        BusinessJson.decode(BusinessError.serializer(), appEof.body.encodeToByteArray()).code,
                    )
                    assertTrue(server.recorder.eventsFor(appEofId).none { it.stage == BusinessStage.RequestRead })
                    assertTrue(logs.forRequest(appEofId).any { it.level == Level.ERROR })
                }
            }
        }
    }

    test("readBody preserves CancellationException propagation and withTimeoutOrNull 504 DEADLINE_EXCEEDED") {
        coroutineScope {
            withCapturedLogs { logs ->
                withTestBusinessServer(this) { server ->
                    // 1. Direct CancellationException inside readBody propagates without RequestRead classification.
                    val cancelledId = UUID.randomUUID().toString()
                    val body = """{"agentIds":[]}"""
                    withContext(Dispatchers.IO) {
                        sendRawHttp1(
                            server.port,
                            "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                "Host: 127.0.0.1:${server.port}\r\n" +
                                "X-Request-Id: $cancelledId\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${body.length}\r\n" +
                                "$TestReadFaultHeader: midbody:cancel\r\n" +
                                "Connection: close\r\n\r\n" +
                                body,
                        )
                    }
                    server.recorder.awaitStage(cancelledId, BusinessStage.End)
                    val cancelledEvents = server.recorder.eventsFor(cancelledId)
                    assertTrue(cancelledEvents.none { it.stage == BusinessStage.RequestRead })
                    val cancelledEnd = cancelledEvents.single { it.stage == BusinessStage.End }
                    assertEquals(BusinessOutcome.Cancelled, cancelledEnd.outcome)
                    assertNull(cancelledEnd.code)
                    assertTrue(logs.forRequest(cancelledId).none { it.level == Level.ERROR })

                    // 2. Stalled open request body hits serveUnary withTimeoutOrNull(spec.wait) -> 504 DEADLINE_EXCEEDED.
                    val timeoutId = UUID.randomUUID().toString()
                    val timeoutReply = parseHttp1Response(
                        withContext(Dispatchers.IO) {
                            sendRawHttp1(
                                port = server.port,
                                rawRequest = "POST /api/session-catalog/tabs HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${server.port}\r\n" +
                                    "X-Request-Id: $timeoutId\r\n" +
                                    "Content-Type: application/json; charset=utf-8\r\n" +
                                    "Content-Length: 100\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    """{"agentIds""",
                                soTimeoutMs = 25_000,
                            )
                        },
                    )
                    server.recorder.awaitStage(timeoutId, BusinessStage.End, timeout = 25.seconds)
                    assertEquals(504, timeoutReply.status)
                    val timeoutError = BusinessJson.decode(BusinessError.serializer(), timeoutReply.body.encodeToByteArray())
                    assertEquals(BusinessErrorCode.DEADLINE_EXCEEDED, timeoutError.code)
                    val timeoutEvents = server.recorder.eventsFor(timeoutId)
                    assertTrue(timeoutEvents.none { it.stage == BusinessStage.RequestRead })
                    val timeoutEnd = timeoutEvents.single { it.stage == BusinessStage.End }
                    assertEquals(BusinessOutcome.Timeout, timeoutEnd.outcome)
                    assertEquals(504, timeoutEnd.status)
                    assertEquals(BusinessErrorCode.DEADLINE_EXCEEDED, timeoutEnd.code)
                    assertEquals(0, server.handlerCalls.get())
                    assertTrue(logs.forRequest(timeoutId).none { it.level == Level.ERROR })
                }
            }
        }
    }

    test("BusinessObservation records RequestRead/Cancelled at most once and isolates readFailure from writeFailure") {
        val requestId = UUID.randomUUID().toString()
        val observed = mutableListOf<BusinessObservationEvent>()
        withCapturedLogs { logs ->
            val observation = BusinessObservation(GlobalBusinessRoutes.readTabs, requestId) { event ->
                observed.add(event)
                logBusinessObservation(event)
            }
            observation.beginUnary("h2")
            observation.recordReadInterruption(ClosedByteChannelException(EofException("first reset")))
            observation.recordReadInterruption(EOFException("second reset"))
            observation.finish(BusinessOutcome.Cancelled, status = null)
            observation.finish(BusinessOutcome.Error, status = 500, code = BusinessErrorCode.INTERNAL)

            assertEquals(listOf(BusinessStage.RequestRead, BusinessStage.End), observed.map { it.stage })
            val readEvent = observed[0]
            assertEquals(BusinessOutcome.Cancelled, readEvent.outcome)
            assertNull(readEvent.status)
            assertNull(readEvent.code)
            assertNull(readEvent.writeFailure)
            assertTrue(assertNotNull(readEvent.readFailure).contains("first reset"))

            val endEvent = observed[1]
            assertEquals(BusinessOutcome.Cancelled, endEvent.outcome)
            assertNull(endEvent.status)
            assertNull(endEvent.code)
            assertNull(endEvent.readFailure)
            assertNull(endEvent.writeFailure)
            assertEquals("h2", endEvent.proto)

            val reqLogs = logs.forRequest(requestId)
            val readLog = reqLogs.single { it.formattedMessage.contains("stage=RequestRead ") }
            assertEquals(Level.INFO, readLog.level)
            assertTrue(readLog.formattedMessage.contains("readFailure=ClosedByteChannelException"))
            assertFalse(readLog.formattedMessage.contains("writeFailure="))

            val endLog = reqLogs.single { it.formattedMessage.contains("stage=End ") }
            assertEquals(Level.DEBUG, endLog.level)
            assertTrue(endLog.formattedMessage.contains("writeFailure=none"))
            assertTrue(reqLogs.none { it.level == Level.ERROR || it.level == Level.WARN })
        }
    }
}
