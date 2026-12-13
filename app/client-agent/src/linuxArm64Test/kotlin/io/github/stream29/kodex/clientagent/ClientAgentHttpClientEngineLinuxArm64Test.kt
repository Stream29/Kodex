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

val clientAgentHttpClientEngineLinuxArm64Test by testSuite(compartment = { TestCompartment.RealTime }) {
    test("linuxArm64ClientAgentHttpClientUsesKodexCurlWithWebSocketSupport") {
        val client = createClientAgentHttpClient()
        try {
            assertEquals("KodexCurlClientEngine", client.engine::class.simpleName)
            assertTrue(WebSocketCapability in client.engine.supportedCapabilities)
        } finally {
            client.close()
        }
    }

    test("linuxArm64KodexCurlSupportsLargeTextBinaryWebSocketAndGzipOctetStreamTerminalReports") {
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
                    assertEquals(payload, echoed)
                }
                verifyClientAgentEngineBinaryWsAndTerminalReport(client)
            } finally {
                client.close()
                server.stop(100, 1000)
            }
        }
    }
}
