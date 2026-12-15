package io.github.stream29.kodex.openai.modelcatalog

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.kodexTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private suspend fun liveCatalog(): LiveCatalogFixture {
    val target = kodexTarget()
    val client = OpenAiClient()
    val catalog = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        .ownedProviderModelCatalog(client, ProviderCatalogConfig("live", target))
    return LiveCatalogFixture(client, catalog)
}

private class LiveCatalogFixture(
    private val client: OpenAiClient,
    val catalog: OpenAiModelCatalogStore,
) : AutoCloseable {
    override fun close() {
        catalog.close()
        client.close()
    }
}

val openAiModelCatalogIntegrationTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    testFixture { liveCatalog() } closeWith { close() } asParameterForEach {
        test(
            "refreshes model metadata from the real Codex endpoint",
            testConfig = TestConfig.testScope(isEnabled = true, timeout = 120.seconds),
        ) { fixture ->
            fixture.catalog.status.first { it.lastSucceededAt != null }
            val models = fixture.catalog.models.value
            assertTrue(models.isNotEmpty())
            assertEquals(models, fixture.catalog.models.value)
        }
    }
}
