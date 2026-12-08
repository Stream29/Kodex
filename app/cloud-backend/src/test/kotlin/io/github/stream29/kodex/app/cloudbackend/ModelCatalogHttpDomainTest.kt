package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiClientConfig
import io.github.stream29.kodex.openai.client.OpenAiClientRetryConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val modelCatalogHttpDomainTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("G17/G18/G80/G81 enforce auth, reject POST body, never trigger fetch on GET/SSE, publish to existing SSE, and enforce cooldown") {
        val upstreamHits = AtomicInteger(0)
        val upstreamStatus = MutableStateFlow(HttpStatusCode.ServiceUnavailable)
        val upstreamBody = MutableStateFlow("<html><body>secret-upstream-html-body</body></html>")
        val upstreamServer = embeddedServer(Jetty, host = "127.0.0.1", port = 0) {
            routing {
                get("/models") {
                    upstreamHits.incrementAndGet()
                    call.respondText(upstreamBody.value, ContentType.Text.Html, upstreamStatus.value)
                }
            }
        }.start(wait = false)

        try {
            val upstreamPort = upstreamServer.engine.resolvedConnectors().single().port
            val authStore = object : OpenAiAuthStore {
                override val state = MutableStateFlow<OpenAiAuthState>(
                    OpenAiAuthState.Authenticated(OpenAiSubscriptionAuthState("tok-e2e", accountId = "acct-1")),
                )
            }
            val openAiClient = OpenAiClient(
                authStore = authStore,
                config = OpenAiClientConfig(
                    baseUrl = "http://127.0.0.1:$upstreamPort",
                    retry = OpenAiClientRetryConfig(maxRetries = 0, baseDelayMillis = 1, maxDelayMillis = 1, randomizationMillis = 0),
                ),
            )
            val nonces = ConcurrentHashMap.newKeySet<String>()
            coroutineScope {
                val catalog = ownedOpenAiModelCatalog(openAiClient, authStore)
                val subscriptions = CloudBusinessSubscriptions(this, CloudBackendServerConfig())
                val backendServer = embeddedServer(Jetty, host = "127.0.0.1", port = 0) {
                    routing {
                        installCloudBusinessRoutes(
                            authentication = { call ->
                                when (call.request.headers[HttpHeaders.Authorization]) {
                                    "Bearer operator" -> CloudBusinessIdentity(
                                        BusinessCaller.OperatorBearer,
                                        BusinessCredential(BusinessCredentialKey.Device("op-1"), "op-1", null) { true },
                                    )
                                    "Bearer env" -> CloudBusinessIdentity(BusinessCaller.EnvironmentAgent)
                                    else -> CloudBusinessIdentity(BusinessCaller.Unauthenticated)
                                }
                            },
                            subscriptions = subscriptions,
                            commandAdmission = { header -> check(nonces.add(checkNotNull(header?.singleOrNull()))) },
                            legacy = { _, _ -> error("Direct catalog routes do not use legacy services") },
                            observe = {},
                        ) {
                            unary(G.getModels) { _, _ -> catalog.models.value }
                            stream(G.getModelsFlow) { _, _ -> catalog.models }
                            unary(G.getModelCatalogStatus) { _, _ -> catalog.status.value }
                            unary(G.refreshModelCatalog) { _, _ -> catalog.refresh() }
                        }
                    }
                }.start(wait = false)

                try {
                    val backendBaseUrl = "http://127.0.0.1:${backendServer.engine.resolvedConnectors().single().port}"
                    // Wait for initial failed startup attempt (503 HTML)
                    withTimeout(10.seconds) {
                        catalog.status.first { it.lastAttempt != null && !it.refreshing }
                    }
                    assertEquals(1, upstreamHits.get())

                    createPlatformHttpClient().use { rawClient ->
                        // Auth isolation: unauthenticated -> 401, daemon EnvironmentAgent -> 403
                        assertEquals(HttpStatusCode.Unauthorized, rawClient.get("$backendBaseUrl${G.getModelCatalogStatus.pathTemplate}").status)
                        assertEquals(HttpStatusCode.Unauthorized, rawClient.post("$backendBaseUrl${G.refreshModelCatalog.pathTemplate}").status)
                        val deniedStatus = rawClient.get("$backendBaseUrl${G.getModelCatalogStatus.pathTemplate}") {
                            header(HttpHeaders.Authorization, "Bearer env")
                        }
                        assertEquals(HttpStatusCode.Forbidden, deniedStatus.status)
                        assertContains(deniedStatus.bodyAsText(), BusinessErrorCode.FORBIDDEN.name)
                        val deniedRefresh = rawClient.post("$backendBaseUrl${G.refreshModelCatalog.pathTemplate}") {
                            header(HttpHeaders.Authorization, "Bearer env")
                        }
                        assertEquals(HttpStatusCode.Forbidden, deniedRefresh.status)
                        assertContains(deniedRefresh.bodyAsText(), BusinessErrorCode.FORBIDDEN.name)

                        // POST /api/models/refresh rejects non-empty body
                        val badBody = rawClient.post("$backendBaseUrl${G.refreshModelCatalog.pathTemplate}") {
                            header(HttpHeaders.Authorization, "Bearer operator")
                            header(BusinessCommandNonceHeader, "nonce-bad-body")
                            contentType(ContentType.Application.Json)
                            setBody("""{"account":"other"}""")
                        }
                        assertEquals(HttpStatusCode.BadRequest, badBody.status)
                        assertContains(badBody.bodyAsText(), BusinessErrorCode.INVALID_REQUEST.name)

                        // Verify diagnostic wire response never leaks raw upstream HTML
                        val rawStatusText = rawClient.get("$backendBaseUrl${G.getModelCatalogStatus.pathTemplate}") {
                            header(HttpHeaders.Authorization, "Bearer operator")
                        }.bodyAsText()
                        assertFalse("secret-upstream-html-body" in rawStatusText)
                    }

                    withBearerBusinessHttpClient(backendBaseUrl, "operator", { configure -> createPlatformHttpClient(configure) }) { http ->
                        val global = httpGlobalBusiness(http, httpOAuthAttemptBusiness(http))

                        // GET /api/models and GET /api/models/status do not trigger upstream refresh
                        val initialModels = global.getModels()
                        assertTrue(initialModels.any { it.slug == OpenAiModelId("gpt-6.1-terra") })
                        val initialStatus = global.getModelCatalogStatus()
                        assertEquals(ModelCatalogSource.BuiltIn, initialStatus.source)
                        assertEquals(ModelCatalogFailureReason.HttpStatus, initialStatus.lastAttempt?.failureReason)
                        assertEquals(503, initialStatus.lastAttempt?.httpStatus)
                        assertEquals(1, upstreamHits.get())

                        // Subscribe to existing G18 SSE BEFORE refresh
                        val sseInitialSeen = CompletableDeferred<Unit>()
                        val sseRefreshed = CompletableDeferred<List<ModelInfo>>()
                        val sseJob = launch {
                            global.getModelsFlow().collect { snapshot ->
                                if (!sseInitialSeen.isCompleted) {
                                    sseInitialSeen.complete(Unit)
                                } else if (snapshot.singleOrNull()?.slug == OpenAiModelId("gpt-6.1-terra")) {
                                    sseRefreshed.complete(snapshot)
                                }
                            }
                        }
                        try {
                            withTimeout(5.seconds) { sseInitialSeen.await() }
                            assertEquals(1, upstreamHits.get())

                            // Switch to fresh account and return 200 OK remote catalog
                            authStore.state.value = OpenAiAuthState.Unavailable.CredentialsNotFound
                            withTimeout(5.seconds) { catalog.status.first { it.lastAttempt == null } }
                            upstreamStatus.value = HttpStatusCode.OK
                            upstreamBody.value = """{"models":[{"slug":"gpt-6.1-terra","display_name":"GPT-6.1 Terra","context_window":500000,"max_context_window":872000}]}"""
                            authStore.state.value = OpenAiAuthState.Authenticated(
                                OpenAiSubscriptionAuthState("tok-e2e-2", accountId = "acct-2"),
                            )

                            val refreshResult = global.refreshModelCatalog()
                            assertTrue(
                                refreshResult.outcome == ModelCatalogRefreshOutcome.Succeeded ||
                                    refreshResult.outcome == ModelCatalogRefreshOutcome.Cooldown,
                            )
                            assertEquals(ModelCatalogSource.Remote, global.getModelCatalogStatus().source)
                            assertEquals(listOf(OpenAiModelId("gpt-6.1-terra")), global.getModels().map { it.slug })
                            val pushed = withTimeout(5.seconds) { sseRefreshed.await() }
                            assertEquals(listOf(OpenAiModelId("gpt-6.1-terra")), pushed.map { it.slug })

                            // Immediate repeat POST hits 10s cooldown without hitting upstream again
                            val hitsAfterSuccess = upstreamHits.get()
                            val cooled = global.refreshModelCatalog()
                            assertEquals(ModelCatalogRefreshOutcome.Cooldown, cooled.outcome)
                            assertNotNull(cooled.retryAfterAt)
                            assertEquals(hitsAfterSuccess, upstreamHits.get())
                        } finally {
                            sseJob.cancelAndJoin()
                        }
                    }
                } finally {
                    backendServer.stop(gracePeriodMillis = 100, timeoutMillis = 500)
                    subscriptions.stop()
                    catalog.close()
                    openAiClient.close()
                }
            }
        } finally {
            upstreamServer.stop(gracePeriodMillis = 100, timeoutMillis = 500)
        }
    }
}
