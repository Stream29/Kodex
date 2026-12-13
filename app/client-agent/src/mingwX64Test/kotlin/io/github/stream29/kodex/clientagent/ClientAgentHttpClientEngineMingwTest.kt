package io.github.stream29.kodex.clientagent

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.plugins.websocket.WebSocketCapability
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val clientAgentHttpClientEngineMingwTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("mingwX64ClientAgentHttpClientUsesWinHttpWithWebSocketSupport") {
        val client = createClientAgentHttpClient()
        try {
            assertEquals("WinHttpClientEngine", client.engine::class.simpleName)
            assertTrue(WebSocketCapability in client.engine.supportedCapabilities)
        } finally {
            client.close()
        }
    }

    test("mingwX64WinHttpSupportsBinaryWebSocketAndGzipOctetStreamTerminalReports") {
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
