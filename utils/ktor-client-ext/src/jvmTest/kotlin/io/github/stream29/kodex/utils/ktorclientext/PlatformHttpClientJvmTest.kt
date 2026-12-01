package io.github.stream29.kodex.utils.ktorclientext

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.engine.java.JavaHttpEngine
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.sse.SSECapability
import io.ktor.client.plugins.websocket.WebSocketCapability
import kotlinx.coroutines.Job
import kotlin.test.assertIs
import kotlin.test.assertTrue

val platformHttpClientJvmTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("createPlatformHttpClient uses JDK 25 JavaHttpEngine and closes engine job cleanly") {
        val client = createPlatformHttpClient()
        val engineJob = client.engine.coroutineContext[Job]!!
        try {
            assertIs<JavaHttpEngine>(client.engine)
            assertTrue(HttpTimeoutCapability in client.engine.supportedCapabilities)
            assertTrue(SSECapability in client.engine.supportedCapabilities)
            assertTrue(WebSocketCapability in client.engine.supportedCapabilities)
            assertTrue(engineJob.isActive)
        } finally {
            client.close()
        }
        engineJob.join()
        assertTrue(engineJob.isCompleted)
    }
}
