package io.github.stream29.kodex.utils.ktorclientext

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.engine.okhttp.OkHttpEngine
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.sse.SSECapability
import kotlinx.coroutines.Job
import kotlin.test.assertIs
import kotlin.test.assertTrue

val platformHttpClientJvmTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("createPlatformHttpClient uses OkHttpEngine with HTTP timeout and SSE support and closes cleanly") {
        val client = createPlatformHttpClient()
        val engineJob = client.engine.coroutineContext[Job]!!
        try {
            assertIs<OkHttpEngine>(client.engine)
            assertTrue(HttpTimeoutCapability in client.engine.supportedCapabilities)
            assertTrue(SSECapability in client.engine.supportedCapabilities)
            assertTrue(engineJob.isActive)
        } finally {
            client.close()
        }
        engineJob.join()
        assertTrue(engineJob.isCompleted)
    }
}
