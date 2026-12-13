package io.github.stream29.kodex.clientagent

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.plugins.websocket.WebSocketCapability
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val clientAgentHttpClientEngineTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("linuxX64ClientAgentHttpClientUsesKodexCurlWithWebSocketSupport") {
        val client = createClientAgentHttpClient()
        try {
            assertEquals("KodexCurlClientEngine", client.engine::class.simpleName)
            assertTrue(WebSocketCapability in client.engine.supportedCapabilities)
        } finally {
            client.close()
        }
    }

    test("linuxX64KodexCurlWebSocketSendsLargeFramesWithoutTruncationOrProtocolViolation") {
        runBlocking {
            val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                install(WebSockets) {
                    maxFrameSize = 4L * 1024L * 1024L
                }
                routing {
                    webSocket("/echo") {
                        for (frame in incoming) {
                            if (frame is Frame.Text) {
                                send(Frame.Text(frame.readText()))
                            }
                        }
                    }
                }
            }.start(wait = false)
            val client = createClientAgentHttpClient()
            try {
                val port = server.engine.resolvedConnectors().first().port
                val payload = "A".repeat(256 * 1024) + "-END"
                client.webSocket("ws://127.0.0.1:$port/echo") {
                    send(Frame.Text(payload))
                    val echoed = (incoming.receive() as Frame.Text).readText()
                    assertEquals(payload.length, echoed.length)
                    assertEquals(payload, echoed)
                    send(Frame.Text("heartbeat-after-large-frame"))
                    val ack = (incoming.receive() as Frame.Text).readText()
                    assertEquals("heartbeat-after-large-frame", ack)
                }
            } finally {
                client.close()
                server.stop(100, 1000)
            }
        }
    }

    test("linuxX64KodexCurlSupportsBinaryWebSocketAndGzipOctetStreamTerminalReports") {
        runBlocking {
            val client = createClientAgentHttpClient()
            try {
                verifyClientAgentEngineBinaryWsAndTerminalReport(client)
            } finally {
                client.close()
            }
        }
    }
}
