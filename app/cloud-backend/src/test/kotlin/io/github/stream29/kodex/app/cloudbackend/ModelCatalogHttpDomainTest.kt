@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.models
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiClientConfig
import io.github.stream29.kodex.openai.client.OpenAiClientRetryConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedMultiProviderModelCatalogManager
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

val modelCatalogHttpDomainTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("G94/G95/G96 enforce auth, validate POST body, never trigger fetch on GET/SSE, publish to existing SSE, and enforce cooldown") {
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
            val baseUrl = "http://127.0.0.1:$upstreamPort"
            val providerId = "provider-e2e"
            val summary = ProviderSummary(
                id = providerId,
                label = "E2E OAuth",
                protocol = ProviderProtocol.ChatGptOAuth,
                capabilities = setOf(ProviderCapability.Llm),
                compactionStrategy = ProviderCompactionStrategy.RemoteV2,
                accountId = "acct-1",
                updatedAt = Clock.System.now(),
            )
            val authStore = object : OpenAiAuthStore {
                override val state = MutableStateFlow<OpenAiAuthState>(OpenAiAuthState.Unavailable.CredentialsNotFound)
            }
            val openAiClient = OpenAiClient(
                authStore = authStore,
                config = OpenAiClientConfig(
                    baseUrl = baseUrl,
                    retry = OpenAiClientRetryConfig(maxRetries = 0, baseDelayMillis = 1, maxDelayMillis = 1, randomizationMillis = 0),
                ),
            )
            val nonces = ConcurrentHashMap.newKeySet<String>()
            coroutineScope {
                val manager = ownedMultiProviderModelCatalogManager(openAiClient)
                manager.upsertProvider(
                    ProviderCatalogConfig(
                        providerId = providerId,
                        target = ProviderTarget(baseUrl = baseUrl, bearerToken = "tok-e2e", chatGptAccountId = "acct-1"),
                    ),
                )
                fun currentEntries(): List<ProviderCatalogEntry> =
                    manager.snapshots.value[providerId]?.let { snap ->
                        listOf(ProviderCatalogEntry(provider = summary, baseModels = snap.models, catalogStatus = snap.status))
                    }.orEmpty()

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
                            access = { error("Catalog routes do not use access operations") },
                            observe = {},
                        ) {
                            unary(G.getProviderCatalogs) { _, _ -> currentEntries() }
                            stream(G.getProviderCatalogsFlow) { _, _ ->
                                manager.snapshots.map { snapshots ->
                                    snapshots[providerId]?.let { snap ->
                                        listOf(ProviderCatalogEntry(provider = summary, baseModels = snap.models, catalogStatus = snap.status))
                                    }.orEmpty()
                                }
                            }
                            unary(G.refreshProviderModelCatalog) { _, body ->
                                if (body.providerId.isBlank()) throw BusinessRejected(BusinessErrorCode.INVALID_REQUEST)
                                manager.refresh(body.providerId) ?: throw BusinessRejected(BusinessErrorCode.CREDENTIAL_NOT_FOUND)
                            }
                        }
                    }
                }.start(wait = false)

                try {
                    val backendBaseUrl = "http://127.0.0.1:${backendServer.engine.resolvedConnectors().single().port}"
                    // Wait for initial failed startup attempt (503 HTML)
                    withTimeout(10.seconds) {
                        manager.snapshots.first { it[providerId]?.status?.let { s -> s.lastAttempt != null && !s.refreshing } == true }
                    }
                    assertEquals(1, upstreamHits.get())

                    createPlatformHttpClient().use { rawClient ->
                        // Auth isolation: unauthenticated -> 401, daemon EnvironmentAgent -> 403
                        assertEquals(HttpStatusCode.Unauthorized, rawClient.get("$backendBaseUrl${G.getProviderCatalogs.pathTemplate}").status)
                        assertEquals(HttpStatusCode.Unauthorized, rawClient.post("$backendBaseUrl${G.refreshProviderModelCatalog.pathTemplate}").status)
                        val deniedCatalogs = rawClient.get("$backendBaseUrl${G.getProviderCatalogs.pathTemplate}") {
                            header(HttpHeaders.Authorization, "Bearer env")
                        }
                        assertEquals(HttpStatusCode.Forbidden, deniedCatalogs.status)
                        assertContains(deniedCatalogs.bodyAsText(), BusinessErrorCode.FORBIDDEN.name)
                        val deniedRefresh = rawClient.post("$backendBaseUrl${G.refreshProviderModelCatalog.pathTemplate}") {
                            header(HttpHeaders.Authorization, "Bearer env")
                        }
                        assertEquals(HttpStatusCode.Forbidden, deniedRefresh.status)
                        assertContains(deniedRefresh.bodyAsText(), BusinessErrorCode.FORBIDDEN.name)

                        // POST /api/providers/models/refresh rejects blank providerId body
                        val badBody = rawClient.post("$backendBaseUrl${G.refreshProviderModelCatalog.pathTemplate}") {
                            header(HttpHeaders.Authorization, "Bearer operator")
                            header(BusinessCommandNonceHeader, "nonce-bad-body")
                            contentType(ContentType.Application.Json)
                            setBody("""{"providerId":" "}""")
                        }
                        assertEquals(HttpStatusCode.BadRequest, badBody.status)
                        assertContains(badBody.bodyAsText(), BusinessErrorCode.INVALID_REQUEST.name)

                        // Verify diagnostic wire response never leaks raw upstream HTML
                        val rawCatalogsText = rawClient.get("$backendBaseUrl${G.getProviderCatalogs.pathTemplate}") {
                            header(HttpHeaders.Authorization, "Bearer operator")
                        }.bodyAsText()
                        assertFalse("secret-upstream-html-body" in rawCatalogsText)
                    }

                    withBearerBusinessHttpClient(
                        backendBaseUrl, "operator", TestBusinessProtocolVersion, ::createPlatformHttpClient,
                    ) { http ->
                        val global = httpGlobalBusiness(http, httpOAuthAttemptBusiness(http))

                        // GET /api/providers/catalogs does not trigger upstream refresh
                        val initialEntry = global.getProviderCatalogs().single()
                        assertTrue(initialEntry.models.any { it.slug == OpenAiModelId("gpt-6.1-terra") })
                        assertEquals(ModelCatalogSource.BuiltIn, initialEntry.catalogStatus.source)
                        assertEquals(ModelCatalogFailureReason.HttpStatus, initialEntry.catalogStatus.lastAttempt?.failureReason)
                        assertEquals(503, initialEntry.catalogStatus.lastAttempt?.httpStatus)
                        assertEquals(1, upstreamHits.get())

                        // Subscribe to existing G95 SSE BEFORE refresh
                        val sseInitialSeen = CompletableDeferred<Unit>()
                        val sseRefreshed = CompletableDeferred<List<ProviderCatalogEntry>>()
                        val sseJob = launch {
                            global.getProviderCatalogsFlow().collect { snapshot ->
                                if (!sseInitialSeen.isCompleted) {
                                    sseInitialSeen.complete(Unit)
                                } else if (snapshot.singleOrNull()?.models?.singleOrNull()?.slug == OpenAiModelId("gpt-6.1-terra")) {
                                    sseRefreshed.complete(snapshot)
                                }
                            }
                        }
                        try {
                            withTimeout(5.seconds) { sseInitialSeen.await() }
                            assertEquals(1, upstreamHits.get())

                            // Switch to fresh account and return 200 OK remote catalog
                            manager.upsertProvider(ProviderCatalogConfig(providerId = providerId, target = null))
                            withTimeout(5.seconds) {
                                manager.snapshots.first { it[providerId]?.status?.lastAttempt == null }
                            }
                            upstreamStatus.value = HttpStatusCode.OK
                            upstreamBody.value = """{"models":[{"slug":"gpt-6.1-terra","display_name":"GPT-6.1 Terra","context_window":500000,"max_context_window":872000}]}"""
                            manager.upsertProvider(
                                ProviderCatalogConfig(
                                    providerId = providerId,
                                    target = ProviderTarget(baseUrl = baseUrl, bearerToken = "tok-e2e-2", chatGptAccountId = "acct-2"),
                                ),
                            )

                            val refreshResult = global.refreshProviderModelCatalog(providerId)
                            assertTrue(
                                refreshResult.outcome == ModelCatalogRefreshOutcome.Succeeded ||
                                    refreshResult.outcome == ModelCatalogRefreshOutcome.Cooldown,
                            )
                            val updatedEntry = global.getProviderCatalogs().single()
                            assertEquals(ModelCatalogSource.Remote, updatedEntry.catalogStatus.source)
                            assertEquals(listOf(OpenAiModelId("gpt-6.1-terra")), updatedEntry.models.map { it.slug })
                            val pushed = withTimeout(5.seconds) { sseRefreshed.await() }
                            assertEquals(listOf(OpenAiModelId("gpt-6.1-terra")), pushed.single().models.map { it.slug })

                            // Immediate repeat POST hits 10s cooldown without hitting upstream again
                            val hitsAfterSuccess = upstreamHits.get()
                            val cooled = global.refreshProviderModelCatalog(providerId)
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
                    manager.close()
                    openAiClient.close()
                }
            }
        } finally {
            upstreamServer.stop(gracePeriodMillis = 100, timeoutMillis = 500)
        }
    }
}
