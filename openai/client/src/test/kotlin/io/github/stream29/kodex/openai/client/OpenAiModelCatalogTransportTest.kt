package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.availableReasoningEfforts
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.client.test.InMemoryOpenAiAuthStore
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val noRetry = OpenAiClientRetryConfig(
    maxRetries = 0,
    baseDelayMillis = 1,
    maxDelayMillis = 1,
    randomizationMillis = 0,
)

private data class FakeModelsHttpResponse(
    val status: HttpStatusCode = HttpStatusCode.OK,
    val contentType: ContentType = ContentType.Application.Json,
    val body: String = """{"models":[]}""",
    val retryAfter: String? = null,
    val delayMillis: Long = 0L,
)

val openAiModelCatalogTransportTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("real HTTP /models preserves version and auth headers and classifies success, empty, decode, HTTP, Retry-After, and timeout") {
        val nextResponse = MutableStateFlow(FakeModelsHttpResponse())
        val hitCount = MutableStateFlow(0)
        var lastClientVersion: String? = null
        var lastAuthorization: String? = null
        var lastAccountId: String? = null
        var lastOriginator: String? = null
        var lastUserAgent: String? = null

        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                get("/models") {
                    hitCount.value++
                    lastClientVersion = call.request.queryParameters["client_version"]
                    lastAuthorization = call.request.headers[HttpHeaders.Authorization]
                    lastAccountId = call.request.headers["ChatGPT-Account-Id"]
                    lastOriginator = call.request.headers["originator"]
                    lastUserAgent = call.request.headers[HttpHeaders.UserAgent]
                    val spec = nextResponse.value
                    if (spec.delayMillis > 0) delay(spec.delayMillis)
                    spec.retryAfter?.let { call.response.header(HttpHeaders.RetryAfter, it) }
                    call.respondText(spec.body, spec.contentType, spec.status)
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().single().port
            val authStore = object : OpenAiAuthStore {
                override val state = MutableStateFlow<OpenAiAuthState>(OpenAiAuthState.Unavailable.CredentialsNotFound)
            }
            val config = OpenAiClientConfig(
                baseUrl = "http://127.0.0.1:$port",
                requestTimeoutMillis = 500,
                retry = noRetry,
            )
            OpenAiClient(authStore = authStore, config = config).use { client ->
                // 1. Auth unavailable does not hit HTTP
                assertEquals(OpenAiModelCatalogFetchResult.AuthUnavailable, client.fetchModelCatalog())
                assertEquals(0, hitCount.value)

                val ds = ProviderTarget(config.baseUrl, "synthetic", protocol = OpenAiResponsesProtocol.DeepSeekResponses)
                nextResponse.value = FakeModelsHttpResponse(body = """
                    {"data":[
                        {"id":"deepseek-flash","name":"DeepSeek-V4.1-Flash","context_window":1048576,
                         "max_output_tokens":393216,"effort":{"default_level":"high",
                         "supported_levels":["low","high","low","max","ultra","none","auto"]}},
                        {"id":"deepseek-flash"},{"id":"deepseek-v4-pro"}
                    ]}
                """.trimIndent())
                val dsCatalog = assertIs<OpenAiModelCatalogFetchResult.Success>(client.fetchModelCatalog(ds)).response
                assertEquals(dsCatalog, assertIs<OpenAiResult.Success<*>>(client.listModels(ds)).value)
                assertNull(lastClientVersion)
                assertNull(lastOriginator)
                assertNull(lastAccountId)
                assertEquals("Bearer synthetic", lastAuthorization)
                val flash = dsCatalog.models.first()
                assertEquals(2, dsCatalog.models.size)
                assertEquals("DeepSeek-V4.1-Flash", flash.displayName)
                assertEquals(1_048_576L, flash.contextWindow)
                assertEquals(393_216L, flash.maxOutputTokens)
                assertEquals(ReasoningEffort.High, flash.defaultReasoningLevel)
                assertEquals(
                    listOf(ReasoningEffort.Low, ReasoningEffort.High, ReasoningEffort.Max),
                    flash.availableReasoningEfforts(ds.protocol),
                )
                assertNull(dsCatalog.models.last().defaultReasoningLevel)
                nextResponse.value = FakeModelsHttpResponse(body = """{"data":[]}""")
                assertTrue(assertIs<OpenAiModelCatalogFetchResult.Success>(client.fetchModelCatalog(ds)).response.models.isEmpty())
                nextResponse.value = FakeModelsHttpResponse(body = """{"data":[{"name":"bad"}]}""")
                assertEquals(OpenAiModelCatalogFetchResult.DecodeFailure, client.fetchModelCatalog(ds))
                hitCount.value = 0

                // Authenticate for subsequent requests
                authStore.state.value = OpenAiAuthState.Authenticated(
                    OpenAiSubscriptionAuthState(accessToken = "tok-models-1", accountId = "acct-42"),
                )

                // 2. Valid 200 catalog with models
                nextResponse.value = FakeModelsHttpResponse(
                    body = """{"models":[{"slug":"gpt-6.1-terra","display_name":"GPT-6.1 Terra","context_window":500000,"max_context_window":872000}]}""",
                )
                val ok = assertIs<OpenAiModelCatalogFetchResult.Success>(client.fetchModelCatalog())
                assertEquals(listOf(OpenAiModelId("gpt-6.1-terra")), ok.response.models.map { it.slug })
                assertEquals(KodexCompatibleApiClientVersion, lastClientVersion)
                assertEquals("Bearer tok-models-1", lastAuthorization)
                assertEquals("acct-42", lastAccountId)
                assertEquals(config.originator, lastOriginator)
                assertEquals(config.userAgent, lastUserAgent)

                // 3. Explicit empty models array is a valid remote catalog
                nextResponse.value = FakeModelsHttpResponse(body = """{"models":[]}""")
                val emptyOk = assertIs<OpenAiModelCatalogFetchResult.Success>(client.fetchModelCatalog())
                assertTrue(emptyOk.response.models.isEmpty())

                // 4. 200 missing models field / null / wrong type / HTML / blank -> DecodeFailure
                for (badBody in listOf("{}", """{"models":null}""", """{"models":"nope"}""", "[]", "<html>ok</html>", "")) {
                    nextResponse.value = FakeModelsHttpResponse(
                        status = HttpStatusCode.OK,
                        contentType = ContentType.Text.Html,
                        body = badBody,
                    )
                    assertEquals(OpenAiModelCatalogFetchResult.DecodeFailure, client.fetchModelCatalog(), "Body: $badBody")
                }

                // 5. Non-2xx with HTML or empty body preserves HTTP status, never misclassified as DecodeFailure
                nextResponse.value = FakeModelsHttpResponse(
                    status = HttpStatusCode.Forbidden,
                    contentType = ContentType.Text.Html,
                    body = "<html><body>403 Forbidden</body></html>",
                )
                val forbidden = assertIs<OpenAiModelCatalogFetchResult.HttpFailure>(client.fetchModelCatalog())
                assertEquals(403, forbidden.statusCode)
                assertNull(forbidden.retryAfter)

                nextResponse.value = FakeModelsHttpResponse(
                    status = HttpStatusCode.BadGateway,
                    contentType = ContentType.Text.Plain,
                    body = "",
                )
                val badGateway = assertIs<OpenAiModelCatalogFetchResult.HttpFailure>(client.fetchModelCatalog())
                assertEquals(502, badGateway.statusCode)
                assertNull(badGateway.retryAfter)

                // 6. 429 with numeric Retry-After, HTTP-date Retry-After, and malformed Retry-After
                nextResponse.value = FakeModelsHttpResponse(
                    status = HttpStatusCode.TooManyRequests,
                    contentType = ContentType.Text.Html,
                    body = "<html>Rate limited</html>",
                    retryAfter = "120",
                )
                val rateLimitedSec = assertIs<OpenAiModelCatalogFetchResult.HttpFailure>(client.fetchModelCatalog())
                assertEquals(429, rateLimitedSec.statusCode)
                assertEquals(OpenAiRetryAfter.Delay(120.seconds), rateLimitedSec.retryAfter)

                nextResponse.value = FakeModelsHttpResponse(
                    status = HttpStatusCode.TooManyRequests,
                    contentType = ContentType.Text.Plain,
                    body = "",
                    retryAfter = "Mon, 07 Dec 2026 06:00:00 GMT",
                )
                val rateLimitedDate = assertIs<OpenAiModelCatalogFetchResult.HttpFailure>(client.fetchModelCatalog())
                assertEquals(429, rateLimitedDate.statusCode)
                assertEquals(
                    OpenAiRetryAfter.Until(Instant.parse("2026-12-07T06:00:00Z")),
                    rateLimitedDate.retryAfter,
                )

                nextResponse.value = FakeModelsHttpResponse(
                    status = HttpStatusCode.TooManyRequests,
                    contentType = ContentType.Text.Plain,
                    body = "",
                    retryAfter = "not-a-valid-header",
                )
                val rateLimitedBadHeader = assertIs<OpenAiModelCatalogFetchResult.HttpFailure>(client.fetchModelCatalog())
                assertEquals(429, rateLimitedBadHeader.statusCode)
                assertNull(rateLimitedBadHeader.retryAfter)

                // 7. Request timeout classified as TransportFailure(timedOut = true)
                nextResponse.value = FakeModelsHttpResponse(delayMillis = 1_500)
                val timedOut = assertIs<OpenAiModelCatalogFetchResult.TransportFailure>(client.fetchModelCatalog())
                assertTrue(timedOut.timedOut)
            }

            // 8. 429 with Retry-After does not trigger immediate internal Ktor retry loops
            val hitsBeforeRetryCheck = hitCount.value
            nextResponse.value = FakeModelsHttpResponse(
                status = HttpStatusCode.TooManyRequests,
                contentType = ContentType.Text.Plain,
                body = "slow down",
                retryAfter = "90",
            )
            OpenAiClient(
                authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState("tok-retry", accountId = "acct-1")),
                config = OpenAiClientConfig(
                    baseUrl = "http://127.0.0.1:$port",
                    retry = OpenAiClientRetryConfig(maxRetries = 3, baseDelayMillis = 10, maxDelayMillis = 20, randomizationMillis = 0),
                ),
            ).use { retryingClient ->
                val result = assertIs<OpenAiModelCatalogFetchResult.HttpFailure>(retryingClient.fetchModelCatalog())
                assertEquals(429, result.statusCode)
                assertEquals(OpenAiRetryAfter.Delay(90.seconds), result.retryAfter)
                assertEquals(hitsBeforeRetryCheck + 1, hitCount.value)
            }
        } finally {
            server.stop(gracePeriodMillis = 100, timeoutMillis = 500)
        }
    }
}
