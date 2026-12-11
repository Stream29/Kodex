package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.sse.SSECapability
import io.ktor.client.plugins.websocket.WebSocketCapability
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val cloudRpcHttpClientEngineMacosTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("macosArm64PlatformAndDefaultHttpClientsUseDarwinWithSseAndTimeoutSupport") {
        val platformClient = createPlatformHttpClient()
        val defaultClient = HttpClient()
        try {
            assertEquals("DarwinClientEngine", platformClient.engine::class.simpleName)
            assertTrue(HttpTimeoutCapability in platformClient.engine.supportedCapabilities)
            assertTrue(SSECapability in platformClient.engine.supportedCapabilities)
            assertTrue(WebSocketCapability in platformClient.engine.supportedCapabilities)
            assertEquals("DarwinClientEngine", defaultClient.engine::class.simpleName)
        } finally {
            platformClient.close()
            defaultClient.close()
        }
    }
}
