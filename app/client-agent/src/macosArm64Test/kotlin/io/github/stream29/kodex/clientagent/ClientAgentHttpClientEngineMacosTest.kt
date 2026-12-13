package io.github.stream29.kodex.clientagent

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.HttpUpgradeRejection
import io.github.stream29.kodex.env.protocol.classifyHttpUpgradeFailure
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.sse.SSECapability
import io.ktor.client.plugins.websocket.WebSocketCapability
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

val clientAgentHttpClientEngineMacosTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("macosArm64ClientAgentAndDefaultHttpClientsUseDarwinWithWebSocketAndTimeoutSupport") {
        val client = createClientAgentHttpClient()
        val defaultClient = HttpClient()
        try {
            assertEquals("DarwinClientEngine", client.engine::class.simpleName)
            assertTrue(WebSocketCapability in client.engine.supportedCapabilities)
            assertTrue(HttpTimeoutCapability in client.engine.supportedCapabilities)
            assertTrue(SSECapability in client.engine.supportedCapabilities)
            assertEquals("DarwinClientEngine", defaultClient.engine::class.simpleName)
        } finally {
            client.close()
            defaultClient.close()
        }
    }

    test("macosArm64DarwinWebSocketExposesHttpUpgradeRejectionStatuses") {
        runBlocking {
            val cases = listOf(
                HttpStatusCode.Unauthorized to HttpUpgradeRejection.Unauthorized,
                HttpStatusCode.Forbidden to HttpUpgradeRejection.Forbidden,
                HttpStatusCode.UpgradeRequired to HttpUpgradeRejection.UpgradeRequired,
            )
            for ((status, expected) in cases) {
                val server = MockBackendWsServer(httpUpgradeRejection = status)
                val client = createClientAgentHttpClient()
                try {
                    val baseUrl = server.start()
                    val wsUrl = baseUrl.replaceFirst("http://", "ws://") + AgentConnectWebSocketPath
                    val failure = try {
                        client.webSocketSession(wsUrl)
                        fail("Expected WebSocket upgrade to fail with HTTP ${status.value}")
                    } catch (error: Throwable) {
                        error
                    }
                    val classified = classifyHttpUpgradeFailure(failure) {
                        (it as? ResponseException)?.response?.status?.value
                    }
                    assertEquals(
                        expected,
                        classified,
                        "Expected $expected for HTTP ${status.value}, got failure=${failure::class.simpleName}: ${failure.message}",
                    )
                } finally {
                    client.close()
                    server.close()
                }
            }
        }
    }

    test("macosArm64DarwinAttemptsTlsInsteadOfThrowingUnsupportedNativeTls") {
        runBlocking {
            val plainServer = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                routing {
                    get("/probe") { call.respondText("plain-http") }
                }
            }.start(wait = false)
            val client = createClientAgentHttpClient()
            try {
                val port = plainServer.engine.resolvedConnectors().first().port
                val httpsFailure = runCatching { client.get("https://127.0.0.1:$port/probe") }.exceptionOrNull()
                    ?: fail("Expected TLS handshake failure against plain HTTP server")
                assertFalse(
                    httpsFailure.message.orEmpty().contains("TLS sessions are not supported", ignoreCase = true),
                    "Unexpected native CIO TLS error on https://: ${httpsFailure.message}",
                )

                val wssFailure = runCatching { client.webSocketSession("wss://127.0.0.1:$port/probe") }.exceptionOrNull()
                    ?: fail("Expected TLS handshake failure against plain HTTP server")
                assertFalse(
                    wssFailure.message.orEmpty().contains("TLS sessions are not supported", ignoreCase = true),
                    "Unexpected native CIO TLS error on wss://: ${wssFailure.message}",
                )
            } finally {
                client.close()
                plainServer.stop(100, 1000)
            }
        }
    }

    test("macosArm64DarwinSupportsBinaryWebSocketAndGzipOctetStreamTerminalReports") {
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
