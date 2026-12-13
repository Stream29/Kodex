package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBinaryFragmentAssembler
import io.github.stream29.kodex.env.protocol.AcpBinaryFrameDecodeResult
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.MaxTerminalReportDecodedBytes
import io.github.stream29.kodex.env.protocol.TerminalReportExitCodeHeader
import io.github.stream29.kodex.env.protocol.TerminalReportOffsetHeader
import io.github.stream29.kodex.env.protocol.decodeAcpBinaryFrame
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.StdoutBuffer
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.compressBlock
import io.github.stream29.kodex.utils.zlib.decompressBlock
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.websocket.Frame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.github.stream29.kodex.utils.shellclient.ProcessSession as ShellProcessSession

private fun pseudoRandomBytes(size: Int, seed: Long = 0x4AFE_BABE_1234_5678L): ByteArray {
    var state = seed
    return ByteArray(size) {
        state = state * 6364136223846793005L + 1442695040888963407L
        ((state ushr 33) and 0xFFL).toByte()
    }
}

private class RecordingAcpEchoSession : ProcessSession {
    private val pipe = Channel<ByteArray>(Channel.UNLIMITED)
    private val exitDeferred = CompletableDeferred<Int>()
    val writtenToStdin = mutableListOf<ByteArray>()
    var closed = false

    override val stdin: CoroutineRawSink = object : CoroutineRawSink {
        override suspend fun write(source: Buffer, byteCount: Long) {
            val bytes = source.readByteArray(byteCount.toInt())
            writtenToStdin += bytes
            pipe.send(bytes)
        }

        override suspend fun flush() = Unit
        override suspend fun close() {
            pipe.close()
        }
    }

    override val stdout: CoroutineRawSource = object : CoroutineRawSource {
        override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            val chunk = pipe.receiveCatching().getOrNull() ?: return -1L
            sink.write(chunk)
            return chunk.size.toLong()
        }

        override suspend fun close() {
            pipe.close()
        }
    }

    override val stderr: CoroutineRawSource = object : CoroutineRawSource {
        override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long = -1L
        override suspend fun close() = Unit
    }

    override val exitCode: Deferred<Int> = exitDeferred

    override fun close() {
        closed = true
        pipe.close()
        exitDeferred.complete(0)
    }

    override suspend fun closeAndJoin() = close()
}

private class InMemoryStdoutBuffer(initial: ByteArray = ByteArray(0)) : StdoutBuffer {
    private val bytes = initial
    private val _total = MutableStateFlow(initial.size.toULong())
    override val totalByteCount: StateFlow<ULong> = _total

    override suspend fun read(offset: ULong, limit: UInt): StdoutSlice {
        val total = bytes.size.toULong()
        val start = offset.coerceAtMost(total).toInt()
        val maxEnd = minOf(bytes.size.toLong(), start.toLong() + limit.toLong()).toInt()
        val head = if (start < maxEnd) bytes.copyOfRange(start, maxEnd) else ByteArray(0)
        return StdoutSlice(
            offset = offset,
            head = head,
            omittedByteCount = 0uL,
            tail = ByteArray(0),
            nextOffset = maxEnd.toULong(),
            totalByteCount = total,
        )
    }
}

private class FakeShellProcessSession(
    val stdoutBuf: InMemoryStdoutBuffer = InMemoryStdoutBuffer(),
) : ShellProcessSession {
    val exitDeferred = CompletableDeferred<Int>()
    override val scope: CoroutineScope = CoroutineScope(SupervisorJob())
    override val stdout: StdoutBuffer = stdoutBuf
    override val exitCode: Deferred<Int> = exitDeferred
    override suspend fun writeStdin(text: String) = Unit
    override suspend fun closeStdin() = Unit
    override fun close() {
        exitDeferred.complete(0)
        scope.cancel()
    }
}

class ClientAgentTransportCompressionTest {
    @Test
    fun daemonBidirectionalBinaryAcpHandlesCompressionFragmentationAndFaultIsolation() = runBlocking<Unit> {
        val sessions = linkedMapOf<String, RecordingAcpEchoSession>()
        val fakeProcessClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = this@runBlocking.coroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession =
                RecordingAcpEchoSession().also { sessions[command.executable] = it }
            override fun close() = Unit
        }
        val envId = EnvironmentId("env-daemon-acp-bin")
        MockBackendWsServer(heartbeatIntervalMillis = 150L).use { server ->
            val daemon = ClientAgentDaemon(
                parentScope = this,
                config = ClientAgentConfig(
                    backendUrl = server.start(),
                    token = "daemon-acp-secret-token",
                    environmentId = envId,
                    displayName = "ACP Bin Daemon",
                    allowInsecureLoopback = true,
                ),
                suppliedExecutor = null,
                suppliedHttpClient = null,
                protocolVersion = TestDaemonProtocolVersion,
                createAcpHost = { scope -> ClientAgentAcpHost(scope, fakeProcessClient) },
            )
            daemon.start()
            try {
                val conn = server.awaitConnection(envId, ConnectionGeneration(1L))
                val gen = conn.generation

                // Open two independent bridges: "healthy" and "victim".
                server.sendFrame(envId, EnvironmentControlFrame.AcpBridgeOpen(gen, "healthy", "healthy-exe"))
                val ready1 = server.awaitAcpState(envId)
                assertEquals(EnvironmentControlFrame.AcpBridgeStatePush(gen, "healthy", AcpBridgeState.Ready), ready1)

                server.sendFrame(envId, EnvironmentControlFrame.AcpBridgeOpen(gen, "victim", "victim-exe"))
                val ready2 = server.awaitAcpState(envId)
                assertEquals(EnvironmentControlFrame.AcpBridgeStatePush(gen, "victim", AcpBridgeState.Ready), ready2)

                // 1. Small (< 512 B) raw payload -> echoed back as Identity.
                val small = """{"jsonrpc":"2.0","id":1}""" + "\n"
                server.sendRawWsFrame(
                    envId,
                    Frame.Binary(fin = true, data = encodeAcpBinaryFrame(gen, "healthy", AcpBinaryEncoding.Identity, small.encodeToByteArray())),
                )
                val echoSmallWire = server.awaitAcpBinaryFrame(envId)
                val echoSmall = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(echoSmallWire))
                assertEquals(AcpBinaryEncoding.Identity, echoSmall.frame.encoding)
                assertEquals(small, echoSmall.frame.payload.decodeToString())

                // 2. Compressible >= 512 B payload sent in fragmented binary frames (cut inside header/ID/payload + Ping) -> echoed back as Zlib.
                val compressible = ("""{"jsonrpc":"2.0","id":2,"text":"${"hello-world-".repeat(80)}"}""" + "\n").encodeToByteArray()
                val compressedIn = compressBlock(compressible, ZlibFormat.Zlib)
                val fragWire = encodeAcpBinaryFrame(gen, "healthy", AcpBinaryEncoding.Zlib, compressedIn)
                if (mockWsServerSupportsFragmentedBinary) {
                    server.sendRawWsFrame(envId, Frame.Binary(fin = false, data = fragWire.copyOfRange(0, 7)))
                    server.sendRawWsFrame(envId, Frame.Ping("hb".encodeToByteArray()))
                    server.sendRawWsFrame(envId, Frame.Binary(fin = false, data = fragWire.copyOfRange(7, 23)))
                    server.sendRawWsFrame(envId, Frame.Binary(fin = true, data = fragWire.copyOfRange(23, fragWire.size)))
                } else {
                    val assembler = AcpBinaryFragmentAssembler()
                    assertNull(assembler.accept(fragWire.copyOfRange(0, 7), fin = false))
                    assertNull(assembler.accept(fragWire.copyOfRange(7, 23), fin = false))
                    val assembled = assertIs<AcpBinaryFrameDecodeResult.Valid>(
                        assembler.accept(fragWire.copyOfRange(23, fragWire.size), fin = true),
                    )
                    assertEquals("healthy", assembled.frame.bridgeId)
                    assertEquals(AcpBinaryEncoding.Zlib, assembled.frame.encoding)
                    server.sendRawWsFrame(envId, Frame.Ping("hb".encodeToByteArray()))
                    server.sendRawWsFrame(envId, Frame.Binary(fin = true, data = fragWire))
                }

                val echoCompWire = server.awaitAcpBinaryFrame(envId)
                val echoComp = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(echoCompWire))
                assertEquals(AcpBinaryEncoding.Zlib, echoComp.frame.encoding)
                assertTrue(echoComp.frame.payload.size < compressible.size)
                assertContentEquals(
                    compressible,
                    decompressBlock(echoComp.frame.payload, ZlibFormat.Zlib, AcpStreamMaxChunkBytes),
                )

                // 3. Incompressible >= 512 B payload -> daemon falls back to Identity on outbound echo.
                val incompressible = pseudoRandomBytes(1024)
                server.sendRawWsFrame(
                    envId,
                    Frame.Binary(fin = true, data = encodeAcpBinaryFrame(gen, "healthy", AcpBinaryEncoding.Identity, incompressible)),
                )
                val echoRandWire = server.awaitAcpBinaryFrame(envId)
                val echoRand = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(echoRandWire))
                assertEquals(AcpBinaryEncoding.Identity, echoRand.frame.encoding)
                assertContentEquals(incompressible, echoRand.frame.payload)

                // 4. Fault injection: unroutable frames & wrong-generation corrupt frame are dropped without killing any bridge.
                server.sendRawWsFrame(envId, Frame.Binary(fin = true, data = "NOPE".encodeToByteArray() + ByteArray(20)))
                server.sendRawWsFrame(envId, Frame.Binary(fin = true, data = byteArrayOf(0x4B, 0x41)))
                server.sendRawWsFrame(
                    envId,
                    Frame.Binary(fin = true, data = encodeAcpBinaryFrame(gen.next(), "healthy", AcpBinaryEncoding.Zlib, byteArrayOf(1, 2, 3))),
                )

                // 5. Corrupt zlib targeting "victim" closes ONLY "victim" with Exited once and writes ZERO bytes to its stdin.
                val badZlib = compressedIn.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
                server.sendRawWsFrame(
                    envId,
                    Frame.Binary(fin = true, data = encodeAcpBinaryFrame(gen, "victim", AcpBinaryEncoding.Zlib, badZlib)),
                )
                val victimExit = server.awaitAcpState(envId)
                assertEquals("victim", victimExit.bridgeId)
                assertIs<AcpBridgeState.Exited>(victimExit.state)
                val victimSession = requireNotNull(sessions["victim-exe"])
                assertTrue(victimSession.writtenToStdin.isEmpty(), "Corrupt frame must never write partial bytes to stdin")
                assertTrue(victimSession.closed)

                // 6. Healthy sibling bridge and heartbeats remain completely alive.
                val checkLine = """{"ok":true}""" + "\n"
                server.sendRawWsFrame(
                    envId,
                    Frame.Binary(fin = true, data = encodeAcpBinaryFrame(gen, "healthy", AcpBinaryEncoding.Identity, checkLine.encodeToByteArray())),
                )
                val healthyEcho = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(server.awaitAcpBinaryFrame(envId)))
                assertEquals("healthy", healthyEcho.frame.bridgeId)
                assertEquals(checkLine, healthyEcho.frame.payload.decodeToString())
                server.awaitHeartbeat(envId)
            } finally {
                daemon.shutdown()
            }
        }
    }

    @Test
    fun httpTerminalReportTransportSendsOctetStreamGzipHeadersAndClassifies400_413_415AsRejected() = runBlocking<Unit> {
        val capturedRequests = mutableListOf<Triple<String?, String?, ByteArray>>()
        val capturedOffsets = mutableListOf<String?>()
        val capturedExits = mutableListOf<String?>()
        val nextStatuses = ArrayDeque<Pair<HttpStatusCode, String>>()

        val mockEngine = MockEngine { req ->
            capturedRequests += Triple(
                req.body.contentType?.toString(),
                req.headers[HttpHeaders.ContentEncoding],
                (req.body as OutgoingContent.ByteArrayContent).bytes(),
            )
            capturedOffsets += req.headers[TerminalReportOffsetHeader]
            capturedExits += req.headers[TerminalReportExitCodeHeader]
            val (status, json) = nextStatuses.removeFirst()
            respond(
                content = json,
                status = status,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val httpClient = HttpClient(mockEngine)
        try {
            val transport = HttpTerminalReportTransport(
                httpClient = httpClient,
                httpBaseUrl = "http://127.0.0.1:9999",
                token = "secret-term-token",
            )
            val ref = EnvironmentTerminalRef.random()

            // 1. Small (< 512 B) raw packet
            nextStatuses.addLast(HttpStatusCode.OK to """{"acceptedOffset":5,"leaseSeconds":60}""")
            val smallRes = transport.report(ref, TerminalReportPacket(0uL, "hello".encodeToByteArray(), null))
            assertEquals(TerminalReportOutcome.Accepted(5uL, 60L), smallRes)
            assertEquals("application/octet-stream", capturedRequests[0].first)
            assertNull(capturedRequests[0].second)
            assertContentEquals("hello".encodeToByteArray(), capturedRequests[0].third)
            assertEquals("0", capturedOffsets[0])
            assertNull(capturedExits[0])

            // 2. Compressible (>= 512 B) packet -> gzip with Content-Encoding: gzip and uncompressed offset
            val bigPlain = "terminal-output-line\n".repeat(100).encodeToByteArray()
            nextStatuses.addLast(HttpStatusCode.OK to """{"acceptedOffset":${5 + bigPlain.size},"leaseSeconds":60}""")
            val bigRes = transport.report(ref, TerminalReportPacket(5uL, bigPlain, null))
            assertEquals(TerminalReportOutcome.Accepted((5 + bigPlain.size).toULong(), 60L), bigRes)
            assertEquals("application/octet-stream", capturedRequests[1].first)
            assertEquals("gzip", capturedRequests[1].second)
            assertTrue(capturedRequests[1].third.size < bigPlain.size)
            assertContentEquals(bigPlain, decompressBlock(capturedRequests[1].third, ZlibFormat.Gzip, MaxTerminalReportDecodedBytes))
            assertEquals("5", capturedOffsets[1])
            assertNull(capturedExits[1])

            // 3. Incompressible (>= 512 B) packet -> falls back to raw with no Content-Encoding
            val randPlain = pseudoRandomBytes(1024)
            nextStatuses.addLast(HttpStatusCode.OK to """{"acceptedOffset":1029,"leaseSeconds":60}""")
            transport.report(ref, TerminalReportPacket(5uL, randPlain, null))
            assertEquals("application/octet-stream", capturedRequests[2].first)
            assertNull(capturedRequests[2].second)
            assertContentEquals(randPlain, capturedRequests[2].third)

            // 4. Empty heartbeat (0 B) & zero-byte exit (exitCode = -15)
            nextStatuses.addLast(HttpStatusCode.OK to """{"acceptedOffset":1029,"leaseSeconds":60}""")
            transport.report(ref, TerminalReportPacket(1029uL, ByteArray(0), null))
            assertEquals(0, capturedRequests[3].third.size)
            assertNull(capturedRequests[3].second)
            assertNull(capturedExits[3])

            nextStatuses.addLast(HttpStatusCode.OK to """{"acceptedOffset":1029,"leaseSeconds":60}""")
            transport.report(ref, TerminalReportPacket(1029uL, ByteArray(0), -15))
            assertEquals(0, capturedRequests[4].third.size)
            assertNull(capturedRequests[4].second)
            assertEquals("-15", capturedExits[4])

            // 5. Explicit Rejected(status) for 400, 413, 415; Forbidden for 401/403; Gone for 410; Conflict for 409; Transient for 503
            for (rejectedCode in listOf(HttpStatusCode.BadRequest, HttpStatusCode.PayloadTooLarge, HttpStatusCode.UnsupportedMediaType)) {
                nextStatuses.addLast(rejectedCode to """{"error":"rejected"}""")
                val out = transport.report(ref, TerminalReportPacket(0uL, ByteArray(0), null))
                val rej = assertIs<TerminalReportOutcome.Rejected>(out)
                assertEquals(rejectedCode.value, rej.status)
            }
            nextStatuses.addLast(HttpStatusCode.Conflict to """{"error":"conflict","expectedOffset":12}""")
            assertEquals(TerminalReportOutcome.Conflict(12uL), transport.report(ref, TerminalReportPacket(99uL, ByteArray(0), null)))
            nextStatuses.addLast(HttpStatusCode.Unauthorized to """{"error":"unauth"}""")
            assertIs<TerminalReportOutcome.Forbidden>(transport.report(ref, TerminalReportPacket(0uL, ByteArray(0), null)))
            nextStatuses.addLast(HttpStatusCode.Gone to """{"error":"gone"}""")
            assertEquals(TerminalReportOutcome.Gone, transport.report(ref, TerminalReportPacket(0uL, ByteArray(0), null)))
            nextStatuses.addLast(HttpStatusCode.ServiceUnavailable to """{"error":"busy"}""")
            assertIs<TerminalReportOutcome.TransientError>(transport.report(ref, TerminalReportPacket(0uL, ByteArray(0), null)))
        } finally {
            httpClient.close()
        }
    }

    @Test
    fun terminalReportLoopStopsImmediatelyWithoutKillingProcessOn400_413_415AndReconciles409AndRetries503AndPropagatesCancel() = runBlocking<Unit> {
        val ref = EnvironmentTerminalRef.random()

        // 1. 400 / 413 / 415 stop after exactly 1 call, do NOT kill process, do NOT backoff.
        for (status in listOf(400, 413, 415)) {
            val process = FakeShellProcessSession(InMemoryStdoutBuffer("abc".encodeToByteArray()))
            var calls = 0
            var killed = false
            runTerminalReportLoop(
                terminalId = ref,
                process = process,
                transport = TerminalReportTransport { _, _ ->
                    calls += 1
                    TerminalReportOutcome.Rejected(status)
                },
                startupFailureProvider = { null },
                isKilled = { false },
                onGone = { killed = true },
                initialRetryDelayMillis = 10_000L,
            )
            assertEquals(1, calls, "HTTP $status must not retry")
            assertFalse(killed, "HTTP $status must not kill process")
            assertFalse(process.exitCode.isCompleted)
        }

        // 2. 409 Conflict reconciles offset by uncompressed byte count and 503 retries reusing same packet.
        val payload = "0123456789ABCDEF".encodeToByteArray()
        val process = FakeShellProcessSession(InMemoryStdoutBuffer(payload))
        process.exitDeferred.complete(0)
        val seen = mutableListOf<TerminalReportPacket>()
        var attempt = 0
        runTerminalReportLoop(
            terminalId = ref,
            process = process,
            transport = TerminalReportTransport { _, packet ->
                seen += packet
                attempt += 1
                when (attempt) {
                    1 -> TerminalReportOutcome.TransientError("injected 503")
                    2 -> TerminalReportOutcome.Conflict(expectedOffset = 6uL)
                    else -> TerminalReportOutcome.Accepted(
                        acceptedOffset = packet.offset + packet.bytes.size.toULong(),
                        leaseSeconds = 60L,
                    )
                }
            },
            startupFailureProvider = { null },
            isKilled = { false },
            onGone = {},
            initialRetryDelayMillis = 5L,
            maxRetryDelayMillis = 10L,
        )
        assertEquals(3, seen.size)
        // Attempt 1 and 2 send the exact same packet at offset 0.
        assertEquals(seen[0], seen[1])
        // After 409(expectedOffset=6), attempt 3 sends bytes starting at offset 6 with exitCode=0.
        assertEquals(6uL, seen[2].offset)
        assertEquals("6789ABCDEF", seen[2].bytes.decodeToString())
        assertEquals(0, seen[2].exitCode)

        // 3. Cancellation propagates cleanly without being converted to TransientError.
        val cancelProcess = FakeShellProcessSession(InMemoryStdoutBuffer("hello".encodeToByteArray()))
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            runTerminalReportLoop(
                terminalId = ref,
                process = cancelProcess,
                transport = TerminalReportTransport { _, _ ->
                    entered.complete(Unit)
                    delay(60_000L)
                    TerminalReportOutcome.Accepted(5uL, 60L)
                },
                startupFailureProvider = { null },
                isKilled = { false },
                onGone = {},
            )
        }
        withTimeout(5_000L) { entered.await() }
        job.cancel()
        assertFailsWith<CancellationException> {
            val check = CompletableDeferred<Unit>()
            job.invokeOnCompletion { cause ->
                if (cause is CancellationException) check.completeExceptionally(cause) else check.complete(Unit)
            }
            check.await()
        }
    }

    @Test
    fun daemonHandshakeVersionMismatchNeverEntersBinaryDataState() = runBlocking<Unit> {
        val envId = EnvironmentId("env-version-mismatch")
        MockBackendWsServer(
            handshakeDecider = { _, _ -> HandshakeErrorCode.UNSUPPORTED_PROTOCOL },
        ).use { server ->
            val daemon = ClientAgentDaemon(
                ClientAgentConfig(
                    backendUrl = server.start(),
                    token = "ver-token",
                    environmentId = envId,
                    displayName = "Old Daemon",
                    allowInsecureLoopback = true,
                ),
                protocolVersion = "0.0.1-old",
            )
            daemon.start()
            try {
                val rejected = withTimeout(5_000L) {
                    daemon.state.first { it is ClientAgentSessionState.Rejected }
                } as ClientAgentSessionState.Rejected
                assertEquals(HandshakeErrorCode.UNSUPPORTED_PROTOCOL, rejected.code)
                assertEquals(1, server.connectionAttempts(envId))
                assertNull(withTimeoutOrNull(100L) { server.awaitAcpBinaryFrame(envId, 5_000L) })
            } finally {
                daemon.shutdown()
            }
        }
    }
}
