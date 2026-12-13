package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBinaryFrameDecodeResult
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.decodeAcpBinaryFrame
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.compressBlock
import io.github.stream29.kodex.utils.zlib.decompressBlock
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal suspend fun verifyClientAgentEngineBinaryWsAndTerminalReport(client: HttpClient) {
    // 1. Bidirectional Frame.Binary (Identity + RFC 1950 Zlib) interleaved with control Frame.Text.
    val echoServer = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        install(WebSockets) {
            maxFrameSize = 4L * 1024L * 1024L
        }
        routing {
            webSocket("/acp-bin-echo") {
                for (frame in incoming) {
                    when (frame) {
                        is Frame.Binary -> send(Frame.Binary(fin = true, data = frame.data.copyOf()))
                        is Frame.Text -> send(Frame.Text(frame.readText()))
                        else -> Unit
                    }
                }
            }
        }
    }.start(wait = false)

    try {
        val port = echoServer.engine.resolvedConnectors().first().port
        val gen = ConnectionGeneration(4L)
        val rawSmall = ("""{"jsonrpc":"2.0","id":1}""" + "\n").encodeToByteArray()
        val rawLarge = ("""{"jsonrpc":"2.0","id":2,"payload":"${"native-engine-".repeat(120)}"}""" + "\n").encodeToByteArray()
        val zlibLarge = compressBlock(rawLarge, ZlibFormat.Zlib)
        val smallWire = encodeAcpBinaryFrame(gen, "engine-b1", AcpBinaryEncoding.Identity, rawSmall)
        val largeWire = encodeAcpBinaryFrame(gen, "engine-b1", AcpBinaryEncoding.Zlib, zlibLarge)

        client.webSocket("ws://127.0.0.1:$port/acp-bin-echo") {
            send(Frame.Binary(fin = true, data = smallWire))
            val echoedSmall = assertIs<Frame.Binary>(incoming.receive())
            val decodedSmall = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(echoedSmall.data))
            assertEquals(AcpBinaryEncoding.Identity, decodedSmall.frame.encoding)
            assertContentEquals(rawSmall, decodedSmall.frame.payload)

            send(Frame.Binary(fin = true, data = largeWire))
            val echoedLarge = assertIs<Frame.Binary>(incoming.receive())
            val decodedLarge = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(echoedLarge.data))
            assertEquals(AcpBinaryEncoding.Zlib, decodedLarge.frame.encoding)
            assertContentEquals(rawLarge, decompressBlock(decodedLarge.frame.payload, ZlibFormat.Zlib, AcpStreamMaxChunkBytes))

            send(Frame.Text("heartbeat-ok"))
            val textAck = assertIs<Frame.Text>(incoming.receive())
            assertEquals("heartbeat-ok", textAck.readText())
        }
    } finally {
        echoServer.stop(100, 1000)
    }

    // 2. Real HTTP POST /agent/v1/terminals/{ref}/report (0 B heartbeat, <512 B raw, >=512 B gzip, 0 B exit).
    MockBackendWsServer().use { backend ->
        val baseUrl = backend.start()
        val transport = HttpTerminalReportTransport(
            httpClient = client,
            httpBaseUrl = baseUrl,
            token = "engine-test-token",
        )
        val ref = EnvironmentTerminalRef.random()

        assertEquals(
            TerminalReportOutcome.Accepted(0uL, 60L),
            transport.report(ref, TerminalReportPacket(0uL, ByteArray(0), null)),
        )
        val smallOut = "small-line\n".encodeToByteArray()
        assertEquals(
            TerminalReportOutcome.Accepted(smallOut.size.toULong(), 60L),
            transport.report(ref, TerminalReportPacket(0uL, smallOut, null)),
        )
        val largeOut = "native-engine-terminal-output\n".repeat(60).encodeToByteArray()
        val expectedAfterLarge = (smallOut.size + largeOut.size).toULong()
        assertEquals(
            TerminalReportOutcome.Accepted(expectedAfterLarge, 60L),
            transport.report(ref, TerminalReportPacket(smallOut.size.toULong(), largeOut, null)),
        )
        assertEquals(
            TerminalReportOutcome.Accepted(expectedAfterLarge, 60L),
            transport.report(ref, TerminalReportPacket(expectedAfterLarge, ByteArray(0), 0)),
        )

        val captured = backend.terminalReports(ref)
        assertEquals(4, captured.size)
        assertEquals(0, captured[0].wireBytesSize)
        assertNull(captured[0].contentEncoding)
        assertNull(captured[1].contentEncoding)
        assertContentEquals(smallOut, captured[1].rawBytes)
        assertEquals("gzip", captured[2].contentEncoding)
        assertTrue(captured[2].wireBytesSize < largeOut.size)
        assertContentEquals(largeOut, captured[2].rawBytes)
        assertEquals(0, captured[3].wireBytesSize)
        assertNull(captured[3].contentEncoding)
        assertEquals(0, captured[3].exitCode)

        val exit = backend.awaitTerminalExit(ref)
        assertEquals(0, exit.exitCode)
        assertEquals(smallOut.decodeToString() + largeOut.decodeToString(), exit.output)
    }
}
