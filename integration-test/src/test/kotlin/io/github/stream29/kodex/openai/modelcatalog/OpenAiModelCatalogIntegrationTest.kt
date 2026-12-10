package io.github.stream29.kodex.openai.modelcatalog

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiClientConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.requireCodexSubscriptionAuth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private suspend fun liveCatalog(): LiveCatalogFixture {
    val credentials = requireCodexSubscriptionAuth()
    val authState = MutableStateFlow<OpenAiAuthState>(OpenAiAuthState.Unavailable.NotLoaded)
    val authStore = object : OpenAiAuthStore {
        override val state = authState
    }
    val client = OpenAiClient(
        authStore = authStore,
        config = OpenAiClientConfig(),
    )
    val catalog = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        .ownedOpenAiModelCatalog(client, authStore)
    return LiveCatalogFixture(client, catalog, authState, credentials)
}

private class LiveCatalogFixture(
    private val client: OpenAiClient,
    val catalog: OpenAiModelCatalogStore,
    val authState: MutableStateFlow<OpenAiAuthState>,
    val credentials: OpenAiSubscriptionAuthState,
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
            val bundled = fixture.catalog.models.value
            val models = withContext(Dispatchers.Default) {
                fixture.authState.value = OpenAiAuthState.Authenticated(fixture.credentials)
                fixture.catalog.models.first { it !== bundled }
            }

            assertTrue(models.isNotEmpty())
            assertEquals(models, fixture.catalog.models.value)
        }
    }
}
