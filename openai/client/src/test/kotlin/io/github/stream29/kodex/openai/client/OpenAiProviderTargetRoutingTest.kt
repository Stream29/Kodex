package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeRequest
import io.github.stream29.kodex.openai.ImageEditRequest
import io.github.stream29.kodex.openai.ImageGenerationRequest
import io.github.stream29.kodex.openai.ImageUrl
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchRequest
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private data class ObservedTargetHttpRequest(
    val serverName: String,
    val method: String,
    val path: String,
    val authorization: String?,
    val chatGptAccountId: String?,
    val clientVersionQuery: String?,
)

private val noRetryConfig = OpenAiClientRetryConfig(
    maxRetries = 0,
    baseDelayMillis = 1,
    maxDelayMillis = 1,
    randomizationMillis = 0,
)

val openAiProviderTargetRoutingTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("decodeModelCatalogSuccessBody supports Codex models and OpenAI list data while rejecting invalid payloads") {
        val openAiList = """
            {
              "object": "list",
              "data": [
                {"id": "gpt-6.2-sol", "object": "model", "owned_by": "openai"},
                {"id": "gpt-6.2-sol", "object": "model"},
                {"id": "   ", "object": "model"},
                {"id": 123},
                {"object": "model"},
                "not-an-object",
                {"id": "custom/relay-model", "object": "model"}
              ]
            }
        """.trimIndent()
        val parsed = assertIs<OpenAiModelCatalogFetchResult.Success>(decodeModelCatalogSuccessBody(openAiList))
        assertEquals(
            listOf(
                ModelInfo(slug = OpenAiModelId("gpt-6.2-sol"), displayName = "gpt-6.2-sol"),
                ModelInfo(slug = OpenAiModelId("custom/relay-model"), displayName = "custom/relay-model"),
            ),
            parsed.response.models,
        )

        val emptyOpenAiList = assertIs<OpenAiModelCatalogFetchResult.Success>(
            decodeModelCatalogSuccessBody("""{"object":"list","data":[]}"""),
        )
        assertTrue(emptyOpenAiList.response.models.isEmpty())

        for (bad in listOf(
            "",
            "{}",
            """{"data":null}""",
            """{"data":"not-an-array"}""",
            """{"models":null}""",
            """{"models":"not-an-array"}""",
            "[]",
            "<html>error</html>",
        )) {
            assertEquals(OpenAiModelCatalogFetchResult.DecodeFailure, decodeModelCatalogSuccessBody(bad), "Body: $bad")
        }
    }

    test("per-request ProviderTarget dynamically routes URLs and omits ChatGPT-Account-Id and client_version for API-key relays") {
        val requests = MutableStateFlow<List<ObservedTargetHttpRequest>>(emptyList())

        fun record(serverName: String, method: String, call: io.ktor.server.application.ApplicationCall) {
            requests.update {
                it + ObservedTargetHttpRequest(
                    serverName = serverName,
                    method = method,
                    path = call.request.path(),
                    authorization = call.request.headers[HttpHeaders.Authorization],
                    chatGptAccountId = call.request.headers["ChatGPT-Account-Id"],
                    clientVersionQuery = call.request.queryParameters["client_version"],
                )
            }
        }

        val defaultServer = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                get("/models") {
                    record("default", "GET", call)
                    call.respondText(
                        """{"models":[{"slug":"default-model","display_name":"Default Model"}]}""",
                        ContentType.Application.Json,
                    )
                }
            }
        }

        val relayServer = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                get("/v1/models") {
                    record("relay", "GET", call)
                    call.respondText(
                        """{"object":"list","data":[{"id":"relay-gpt-6.2-sol"},{"id":"relay-custom"}]}""",
                        ContentType.Application.Json,
                    )
                }
                post("/v1/responses") {
                    call.receiveText()
                    record("relay", "POST", call)
                    val beta = call.request.headers["x-codex-beta-features"]
                    val reply = buildString {
                        if (beta != null) {
                            append("event: response.output_item.done\ndata: ")
                            append(
                                OpenAiJsonCodec.encodeToString(
                                    ResponsesStreamEvent.serializer(),
                                    ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Compaction(encryptedContent = "enc-relay")),
                                ),
                            )
                            append("\n\n")
                        }
                        append("event: response.completed\ndata: ")
                        append(
                            OpenAiJsonCodec.encodeToString(
                                ResponsesStreamEvent.serializer(),
                                ResponsesStreamEvent.Completed(Response(id = "resp-relay")),
                            ),
                        )
                        append("\n\n")
                    }
                    call.respondText(reply, ContentType.Text.EventStream)
                }
                post("/v1/images/generations") {
                    call.receiveText()
                    record("relay", "POST", call)
                    call.respondText("""{"created":1,"data":[{"b64_json":"Z2Vu"}]}""", ContentType.Application.Json)
                }
                post("/v1/images/edits") {
                    call.receiveText()
                    record("relay", "POST", call)
                    call.respondText("""{"created":1,"data":[{"b64_json":"ZWRpdA=="}]}""", ContentType.Application.Json)
                }
                post("/v1/alpha/search") {
                    call.receiveText()
                    record("relay", "POST", call)
                    call.respondText("""{"output":"ok"}""", ContentType.Application.Json)
                }
                get("/account-api/wham/usage") {
                    record("relay-account", "GET", call)
                    call.respondText("""{}""", ContentType.Application.Json)
                }
                get("/account-api/wham/rate-limit-reset-credits") {
                    record("relay-account", "GET", call)
                    call.respondText("""{"credits":[],"available_count":0}""", ContentType.Application.Json)
                }
                post("/account-api/wham/rate-limit-reset-credits/consume") {
                    call.receiveText()
                    record("relay-account", "POST", call)
                    call.respondText("""{"code":"reset"}""", ContentType.Application.Json)
                }
                get("/account-api/wham/profiles/me") {
                    record("relay-account", "GET", call)
                    call.respondText("""{}""", ContentType.Application.Json)
                }
            }
        }

        try {
            defaultServer.startSuspend()
            relayServer.startSuspend()
            val defaultPort = defaultServer.engine.resolvedConnectors().single().port
            val relayPort = relayServer.engine.resolvedConnectors().single().port

            // Even with an Unavailable default authStore, explicit ProviderTarget succeeds!
            val unavailableAuthStore = object : OpenAiAuthStore {
                override val state = MutableStateFlow<OpenAiAuthState>(OpenAiAuthState.Unavailable.NotSelected)
            }

            val relayApiKeyTarget = ProviderTarget(
                baseUrl = "http://127.0.0.1:$relayPort/v1/",
                bearerToken = "sk-relay-secret",
                chatGptAccountId = null,
            )
            val oauthAccountTarget = ProviderTarget(
                baseUrl = "http://127.0.0.1:$relayPort/v1",
                bearerToken = "oauth-jwt-1",
                chatGptAccountId = "acct-oauth-99",
                accountBaseUrl = "http://127.0.0.1:$relayPort/account-api",
            )

            OpenAiClient(
                authStore = unavailableAuthStore,
                config = OpenAiClientConfig(
                    baseUrl = "http://127.0.0.1:$defaultPort",
                    accountBaseUrl = "http://127.0.0.1:$defaultPort",
                    retry = noRetryConfig,
                ),
            ).use { client ->
                // 1. Default target without auth fails cleanly as AuthUnavailable
                assertEquals(OpenAiModelCatalogFetchResult.AuthUnavailable, client.fetchModelCatalog())

                // 2. API-key relay fetchModelCatalog & listModels: routes to relay, omits ChatGPT-Account-Id & client_version
                val fetched = assertIs<OpenAiModelCatalogFetchResult.Success>(
                    client.fetchModelCatalog(target = relayApiKeyTarget),
                )
                assertEquals(
                    listOf(OpenAiModelId("relay-gpt-6.2-sol"), OpenAiModelId("relay-custom")),
                    fetched.response.models.map { it.slug },
                )
                val catalogReq = requests.value.last()
                assertEquals("relay", catalogReq.serverName)
                assertEquals("/v1/models", catalogReq.path)
                assertEquals("Bearer sk-relay-secret", catalogReq.authorization)
                assertNull(catalogReq.chatGptAccountId)
                assertNull(catalogReq.clientVersionQuery)

                val listed = assertIs<OpenAiResult.Success<*>>(client.listModels(target = relayApiKeyTarget))
                assertEquals(2, (listed.value as io.github.stream29.kodex.openai.ModelsResponse).models.size)
                assertNull(requests.value.last().chatGptAccountId)
                assertNull(requests.value.last().clientVersionQuery)

                // 3. API-key relay Responses + remote compaction + images: routes to relay, no ChatGPT-Account-Id
                val streamEvents = client.createResponse(
                    model = OpenAiModelId("relay-gpt-6.2-sol"),
                    input = emptyList(),
                    target = relayApiKeyTarget,
                ).toList()
                assertIs<ResponsesStreamEvent.Completed>(streamEvents.single())
                val respReq = requests.value.last()
                assertEquals("relay", respReq.serverName)
                assertEquals("/v1/responses", respReq.path)
                assertEquals("Bearer sk-relay-secret", respReq.authorization)
                assertNull(respReq.chatGptAccountId)

                val compacted = client.createRemoteCompactionV2Response(
                    ResponsesApiRequest(model = OpenAiModelId("relay-gpt-6.2-sol"), input = emptyList()),
                    target = relayApiKeyTarget,
                )
                assertEquals("enc-relay", compacted.compactionOutput.encryptedContent)
                assertNull(requests.value.last().chatGptAccountId)

                assertIs<OpenAiResult.Success<*>>(
                    client.generateImage(
                        ImageGenerationRequest("draw", OpenAiModelId("gpt-image-1")),
                        target = relayApiKeyTarget,
                    ),
                )
                assertEquals("/v1/images/generations", requests.value.last().path)
                assertNull(requests.value.last().chatGptAccountId)

                assertIs<OpenAiResult.Success<*>>(
                    client.editImage(
                        ImageEditRequest(
                            images = listOf(ImageUrl("data:image/png;base64,Z2Vu")),
                            prompt = "edit",
                            model = OpenAiModelId("gpt-image-1"),
                        ),
                        target = relayApiKeyTarget,
                    ),
                )
                assertEquals("/v1/images/edits", requests.value.last().path)
                assertNull(requests.value.last().chatGptAccountId)

                // 4. OAuth ProviderTarget attaches ChatGPT-Account-Id, client_version on /models, and routes wham/* via accountBaseUrl
                assertIs<OpenAiModelCatalogFetchResult.Success>(client.fetchModelCatalog(target = oauthAccountTarget))
                val oauthModelsReq = requests.value.last()
                assertEquals("Bearer oauth-jwt-1", oauthModelsReq.authorization)
                assertEquals("acct-oauth-99", oauthModelsReq.chatGptAccountId)
                assertEquals(KodexCompatibleApiClientVersion, oauthModelsReq.clientVersionQuery)

                assertIs<OpenAiResult.Success<*>>(
                    client.search(
                        SearchRequest(id = "search-1", model = OpenAiModelId("gpt-6.2-sol")),
                        target = oauthAccountTarget,
                    ),
                )
                assertEquals("/v1/alpha/search", requests.value.last().path)
                assertEquals("acct-oauth-99", requests.value.last().chatGptAccountId)

                assertIs<OpenAiResult.Success<*>>(client.getCodexAccountUsage(target = oauthAccountTarget))
                assertEquals("/account-api/wham/usage", requests.value.last().path)
                assertEquals("acct-oauth-99", requests.value.last().chatGptAccountId)

                assertIs<OpenAiResult.Success<*>>(client.listCodexRateLimitResetCredits(target = oauthAccountTarget))
                assertEquals("/account-api/wham/rate-limit-reset-credits", requests.value.last().path)

                assertIs<OpenAiResult.Success<*>>(client.getCodexTokenUsageProfile(target = oauthAccountTarget))
                assertEquals("/account-api/wham/profiles/me", requests.value.last().path)

                val matchingAccount = OpenAiSubscriptionAuthState(
                    accessToken = "oauth-jwt-1",
                    accountId = "acct-oauth-99",
                )
                assertIs<OpenAiResult.Success<*>>(
                    client.consumeCodexRateLimitResetCredit(
                        request = CodexRateLimitResetConsumeRequest(redeemRequestId = "req-1"),
                        expectedAccount = matchingAccount,
                        target = oauthAccountTarget,
                    ),
                )
                assertEquals("/account-api/wham/rate-limit-reset-credits/consume", requests.value.last().path)

                // Mismatched expectedAccount rejected before request
                assertFailsWith<IllegalStateException> {
                    client.consumeCodexRateLimitResetCredit(
                        request = CodexRateLimitResetConsumeRequest(redeemRequestId = "req-2"),
                        expectedAccount = OpenAiSubscriptionAuthState(accessToken = "other-token", accountId = "acct-other"),
                        target = oauthAccountTarget,
                    )
                }

                // 5. Fallback to default server when target == null and default authStore is authenticated
                unavailableAuthStore.state.value = OpenAiAuthState.Authenticated(
                    OpenAiSubscriptionAuthState(accessToken = "default-tok", accountId = "default-acct"),
                )
                val defaultFetched = assertIs<OpenAiModelCatalogFetchResult.Success>(client.fetchModelCatalog())
                assertEquals(listOf(OpenAiModelId("default-model")), defaultFetched.response.models.map { it.slug })
                val defaultReq = requests.value.last()
                assertEquals("default", defaultReq.serverName)
                assertEquals("Bearer default-tok", defaultReq.authorization)
                assertEquals("default-acct", defaultReq.chatGptAccountId)
                assertEquals(KodexCompatibleApiClientVersion, defaultReq.clientVersionQuery)
            }
        } finally {
            withContext(NonCancellable) {
                defaultServer.stopSuspend()
                relayServer.stopSuspend()
            }
        }
    }
}
