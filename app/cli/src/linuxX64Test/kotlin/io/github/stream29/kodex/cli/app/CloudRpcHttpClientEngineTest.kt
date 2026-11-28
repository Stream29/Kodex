package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.plugins.websocket.WebSocketCapability
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val cloudRpcHttpClientEngineTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("linuxX64CloudRpcHttpClientUsesKodexCurlWithWebSocketSupport") {
        val client = createCloudRpcHttpClient()
        try {
            assertEquals("KodexCurlClientEngine", client.engine::class.simpleName)
            assertTrue(WebSocketCapability in client.engine.supportedCapabilities)
        } finally {
            client.close()
        }
    }
}
