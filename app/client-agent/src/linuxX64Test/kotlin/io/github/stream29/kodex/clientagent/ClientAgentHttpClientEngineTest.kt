package io.github.stream29.kodex.clientagent

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.plugins.websocket.WebSocketCapability
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val clientAgentHttpClientEngineTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("linuxX64ClientAgentHttpClientUsesKodexCurlWithWebSocketSupport") {
        val client = createClientAgentHttpClient(maxFrameBytes = 1024L * 1024L, tlsCaCertPath = null)
        try {
            assertEquals("KodexCurlClientEngine", client.engine::class.simpleName)
            assertTrue(WebSocketCapability in client.engine.supportedCapabilities)
        } finally {
            client.close()
        }
    }
}
