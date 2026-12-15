package io.github.stream29.kodex.mcp.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.streamablehttp.McpStreamableHttpClient
import io.github.stream29.kodex.mcp.pkceS256CodeChallenge
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val mcpOAuthIoTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    test("OAuth discovery keeps transport and advertised metadata errors without leaking request credentials") {
        val configuration = McpServerConfiguration.StreamableHttp(
            url = "https://mcp.example.test/mcp",
            headers = mapOf("X-Auth" to McpSecret("fixture-discovery-secret")),
            oauth = McpOAuthConfiguration.Uninitialized(McpOAuthClient()),
        )
        val brokenTransport = HttpClient(MockEngine {
            throw IllegalStateException("DNS lookup failed for mcp.example.test: fixture-discovery-secret")
        })
        try {
            val failure = assertFailsWith<IllegalStateException> {
                DefaultMcpOAuthClient(brokenTransport).prepare(configuration)
            }
            val detail = checkNotNull(failure.message)
            assertContains(detail, "authorization challenge")
            assertContains(detail, "DNS lookup failed")
            assertFalse("fixture-discovery-secret" in detail)
        } finally {
            brokenTransport.close()
        }
        val malformedMetadata = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/mcp" -> respond(
                    "",
                    HttpStatusCode.Unauthorized,
                    io.ktor.http.headersOf(
                        HttpHeaders.WWWAuthenticate,
                        """Bearer resource_metadata="https://mcp.example.test/metadata"""",
                    ),
                )
                else -> respond("""{"client_secret":"unexpected-metadata-secret","resource":""")
            }
        })
        try {
            val failure = assertFailsWith<IllegalStateException> {
                DefaultMcpOAuthClient(malformedMetadata).prepare(configuration)
            }
            val detail = checkNotNull(failure.message)
            assertContains(detail, "protected-resource discovery")
            assertContains(detail, "/metadata")
            assertContains(detail, "HTTP 200")
            assertContains(detail, "malformed JSON")
            assertFalse("unexpected-metadata-secret" in detail)
        } finally {
            malformedMetadata.close()
        }
    }

    test("OAuth refresh preserves status and OAuth error fields while withholding credentials") {
        val configuration = McpOAuthConfiguration.Initialized(
            client = McpOAuthClient(clientId = "fixture", clientSecret = McpSecret("fixture-client-secret")),
            resolvedAuthorizationEndpoint = "https://mcp.example.test/authorize",
            resolvedTokenEndpoint = "https://mcp.example.test/token",
            accessToken = McpSecret("fixture-access-token"),
            refreshToken = McpSecret("fixture-refresh-token"),
        )
        val rejected = HttpClient(MockEngine {
            respond(
                """{"error":"invalid_grant","error_description":"Session revoked: fixture-refresh-token, unexpected-value",
                      "access_token":"unexpected-value","client_secret":"other-field-secret"}""",
                HttpStatusCode.BadRequest,
            )
        })
        try {
            val failure = assertFailsWith<IllegalStateException> {
                DefaultMcpOAuthClient(rejected).refresh(configuration)
            }
            val detail = checkNotNull(failure.message)
            assertContains(detail, "HTTP 400")
            assertContains(detail, "error=invalid_grant")
            assertContains(detail, "Session revoked")
            assertFalse(listOf("fixture-refresh-token", "unexpected-value", "other-field-secret").any { it in detail })
        } finally {
            rejected.close()
        }
        val malformed = HttpClient(MockEngine {
            respond("""{"access_token":"opaque-success-credential","token_type":""")
        })
        try {
            val failure = assertFailsWith<IllegalStateException> {
                DefaultMcpOAuthClient(malformed).refresh(configuration)
            }
            val detail = checkNotNull(failure.message)
            assertContains(detail, "HTTP 200")
            assertContains(detail, "malformed JSON")
            assertFalse("opaque-success-credential" in detail)
        } finally {
            malformed.close()
        }
    }

    test("real loopback OAuth login prepares PKCE exchanges code and refreshes tokens") {
        val fixture = McpOAuthFixture().start()
        val scope = CoroutineScope(currentCoroutineContext())
        val oauthClient = scope.DefaultMcpOAuthClient()
        val browser = scope.McpStreamableHttpClient().config { followRedirects = false }
        val redirectUri = "http://127.0.0.1:8765/callback"
        val configuration = McpServerConfiguration.StreamableHttp(
            url = "${fixture.origin}/mcp",
            oauth = McpOAuthConfiguration.Uninitialized(
                client = McpOAuthClient(
                    clientId = ClientId,
                    clientSecret = McpSecret(ClientSecret),
                    redirectUri = redirectUri,
                    authorizationEndpoint = "${fixture.origin}/authorize",
                    tokenEndpoint = "${fixture.origin}/token",
                ),
                resource = "${fixture.origin}/mcp",
                scopes = listOf("tools.read", "tools.call"),
            ),
        )

        try {
            val prepared = oauthClient.prepare(configuration)
            val authorizationUrl = Url(prepared.authorizationUrl)
            assertEquals(redirectUri, authorizationUrl.parameters["redirect_uri"])
            assertEquals(prepared.state, authorizationUrl.parameters["state"])
            val codeChallenge = assertNotNull(authorizationUrl.parameters["code_challenge"])

            val browserResponse = browser.get(prepared.authorizationUrl)
            assertEquals(HttpStatusCode.Found, browserResponse.status)
            val callbackUrl = Url(checkNotNull(browserResponse.headers[HttpHeaders.Location]))
            assertEquals(prepared.state, callbackUrl.parameters["state"])
            val tokens = oauthClient.exchangeAuthorizationCode(prepared.context, checkNotNull(callbackUrl.parameters["code"]))

            assertEquals(McpSecret("access-one"), tokens.accessToken)
            assertEquals(McpSecret("refresh-one"), tokens.refreshToken)
            assertEquals("${fixture.origin}/authorize", tokens.resolvedAuthorizationEndpoint)
            assertEquals("${fixture.origin}/token", tokens.resolvedTokenEndpoint)
            assertEquals(listOf("tools.read", "tools.call"), tokens.scopes)
            assertTrue(tokens.expiresAtEpochSeconds != null)

            val refreshed = oauthClient.refresh(tokens)

            assertEquals(McpSecret("access-two"), refreshed.accessToken)
            assertEquals(McpSecret("refresh-two"), refreshed.refreshToken)
            val tokenRequests = fixture.tokenRequests.value
            assertEquals(2, tokenRequests.size)
            val exchange = tokenRequests[0]
            assertEquals("authorization_code", exchange["grant_type"])
            assertEquals(AuthorizationCode, exchange["code"])
            assertEquals(ClientId, exchange["client_id"])
            assertEquals(ClientSecret, exchange["client_secret"])
            val codeVerifier = assertNotNull(exchange["code_verifier"])
            assertEquals(codeChallenge, pkceS256CodeChallenge(codeVerifier))
            assertEquals("${fixture.origin}/mcp", exchange["resource"])
            val refresh = tokenRequests[1]
            assertEquals("refresh_token", refresh["grant_type"])
            assertEquals("refresh-one", refresh["refresh_token"])
            assertEquals("${fixture.origin}/mcp", refresh["resource"])
            assertEquals("tools.read tools.call", refresh["scope"])
        } finally {
            withContext(NonCancellable) {
                browser.close()
                fixture.stop()
            }
        }
    }

    test("discovers a challenged resource and dynamically registers the OAuth client") {
        val fixture = DiscoverableMcpOAuthFixture().start()
        val scope = CoroutineScope(currentCoroutineContext())
        val oauthClient = scope.DefaultMcpOAuthClient()
        val browser = scope.McpStreamableHttpClient().config { followRedirects = false }
        val redirectUri = "http://127.0.0.1:8765/callback"
        val configuration = McpServerConfiguration.StreamableHttp(
            url = "${fixture.origin}/mcp",
            oauth = McpOAuthConfiguration.Uninitialized(
                client = McpOAuthClient(redirectUri = redirectUri),
            ),
        )

        try {
            val preparedLogin = oauthClient.prepare(configuration)
            val prepared = preparedLogin.preparedConfiguration

            assertEquals(DynamicClientId, prepared.client.clientId)
            assertEquals("${fixture.origin}/mcp", prepared.resource)
            assertEquals(listOf(DynamicScope), prepared.scopes)
            val registrations = fixture.registrationRequests.value
            assertEquals(1, registrations.size)
            val registration = registrations.single()
            assertEquals("Kodex", registration.string("client_name"))
            assertEquals(
                listOf(redirectUri),
                registration.getValue("redirect_uris").jsonArray.map { value ->
                    value.jsonPrimitive.content
                },
            )
            assertEquals("none", registration.string("token_endpoint_auth_method"))
            assertEquals(
                setOf("client_name", "redirect_uris", "token_endpoint_auth_method"),
                registration.keys,
            )

            val authorizationUrl = Url(preparedLogin.authorizationUrl)
            assertEquals(DynamicClientId, authorizationUrl.parameters["client_id"])
            assertEquals("${fixture.origin}/mcp", authorizationUrl.parameters["resource"])
            assertEquals(DynamicScope, authorizationUrl.parameters["scope"])

            val browserResponse = browser.get(preparedLogin.authorizationUrl)
            assertEquals(HttpStatusCode.Found, browserResponse.status)
            val callbackUrl = Url(checkNotNull(browserResponse.headers[HttpHeaders.Location]))
            assertEquals(preparedLogin.state, callbackUrl.parameters["state"])
            val tokens = oauthClient.exchangeAuthorizationCode(preparedLogin.context, checkNotNull(callbackUrl.parameters["code"]))

            assertEquals(DynamicClientId, tokens.client.clientId)
            assertEquals(McpSecret("dynamic-access"), tokens.accessToken)
            assertEquals("${fixture.origin}/mcp", tokens.resource)
            assertEquals(listOf(DynamicScope), tokens.scopes)
            val tokenRequest = fixture.tokenRequests.value.single()
            assertEquals(DynamicClientId, tokenRequest["client_id"])
            assertEquals("${fixture.origin}/mcp", tokenRequest["resource"])
        } finally {
            withContext(NonCancellable) {
                browser.close()
                fixture.stop()
            }
        }
    }

    test("rejects discovered authorization metadata without PKCE S256") {
        val fixture = DiscoverableMcpOAuthFixture(advertisePkce = false).start()
        val oauthClient = CoroutineScope(currentCoroutineContext()).DefaultMcpOAuthClient()
        val configuration = McpServerConfiguration.StreamableHttp(
            url = "${fixture.origin}/mcp",
            oauth = McpOAuthConfiguration.Uninitialized(
                client = McpOAuthClient(
                    redirectUri = "http://127.0.0.1:8765/callback",
                ),
            ),
        )

        try {
            val failure = assertFailsWith<IllegalArgumentException> {
                oauthClient.prepare(configuration)
            }

            assertTrue(failure.message.orEmpty().contains("PKCE S256"))
            assertTrue(fixture.registrationRequests.value.isEmpty())
        } finally {
            withContext(NonCancellable) {
                fixture.stop()
            }
        }
    }
}

private class McpOAuthFixture {
    val tokenRequests = MutableStateFlow<List<Map<String, String>>>(emptyList())
    var origin: String = ""
        private set

    private val server: EmbeddedServer<*, *> = embeddedServer(CIO, host = Host, port = 0) {
        routing {
            get("/authorize") {
                val redirectUri = checkNotNull(call.request.queryParameters["redirect_uri"])
                val state = checkNotNull(call.request.queryParameters["state"])
                check(call.request.queryParameters["client_id"] == ClientId)
                check(call.request.queryParameters["response_type"] == "code")
                check(call.request.queryParameters["code_challenge_method"] == "S256")
                check(!call.request.queryParameters["code_challenge"].isNullOrBlank())
                call.respondRedirect(
                    "$redirectUri?code=$AuthorizationCode&state=$state",
                )
            }
            post("/token") {
                val parameters = call.receiveParameters()
                val recorded = parameters.entries().associate { (name, values) ->
                    name to values.single()
                }
                tokenRequests.update { it + recorded }
                val refresh = parameters["grant_type"] == "refresh_token"
                call.respondText(
                    text = if (refresh) {
                        """
                        {
                          "access_token": "access-two",
                          "refresh_token": "refresh-two",
                          "token_type": "Bearer",
                          "expires_in": 3600
                        }
                        """.trimIndent()
                    } else {
                        """
                        {
                          "access_token": "access-one",
                          "refresh_token": "refresh-one",
                          "token_type": "Bearer",
                          "expires_in": 60
                        }
                        """.trimIndent()
                    },
                    contentType = ContentType.Application.Json,
                )
            }
        }
    }

    suspend fun start(): McpOAuthFixture {
        server.startSuspend(wait = false)
        val port = server.engine.resolvedConnectors().single().port
        origin = "http://$Host:$port"
        return this
    }

    suspend fun stop() {
        server.stopSuspend(100, 2_000)
    }
}

private class DiscoverableMcpOAuthFixture(
    private val advertisePkce: Boolean = true,
) {
    val registrationRequests = MutableStateFlow<List<JsonObject>>(emptyList())
    val tokenRequests = MutableStateFlow<List<Map<String, String>>>(emptyList())
    var origin: String = ""
        private set

    private val server: EmbeddedServer<*, *> = embeddedServer(CIO, host = Host, port = 0) {
        routing {
            post("/mcp") {
                call.response.header(
                    HttpHeaders.WWWAuthenticate,
                    """Basic realm="ignored", Bearer resource_metadata="$origin/resource-metadata", scope="$DynamicScope"""",
                )
                call.respond(HttpStatusCode.Unauthorized)
            }
            get("/resource-metadata") {
                call.respondText(
                    text = """
                        {
                          "resource": "$origin/mcp",
                          "authorization_servers": ["$origin"],
                          "scopes_supported": ["metadata:scope"]
                        }
                    """.trimIndent(),
                    contentType = ContentType.Application.Json,
                )
            }
            get("/.well-known/oauth-authorization-server") {
                call.respondText(
                    text = """
                        {
                          "issuer": "$origin",
                          "authorization_endpoint": "$origin/authorize",
                          "token_endpoint": "$origin/token",
                          "registration_endpoint": "$origin/register",
                          "token_endpoint_auth_methods_supported": ["none"]
                          ${if (advertisePkce) """, "code_challenge_methods_supported": ["S256"]""" else ""}
                        }
                    """.trimIndent(),
                    contentType = ContentType.Application.Json,
                )
            }
            post("/register") {
                val parsed = OAuthTestJson
                    .parseToJsonElement(call.receiveText())
                    .jsonObject
                registrationRequests.update { it + parsed }
                call.respondText(
                    text = """
                        {
                          "client_id": "$DynamicClientId",
                          "token_endpoint_auth_method": "none"
                        }
                    """.trimIndent(),
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.Created,
                )
            }
            get("/authorize") {
                val redirectUri = checkNotNull(call.request.queryParameters["redirect_uri"])
                val state = checkNotNull(call.request.queryParameters["state"])
                check(call.request.queryParameters["client_id"] == DynamicClientId)
                check(call.request.queryParameters["scope"] == DynamicScope)
                check(call.request.queryParameters["resource"] == "$origin/mcp")
                call.respondRedirect(
                    "$redirectUri?code=$AuthorizationCode&state=$state",
                )
            }
            post("/token") {
                val parameters = call.receiveParameters()
                val recorded = parameters.entries().associate { (name, values) ->
                    name to values.single()
                }
                tokenRequests.update { it + recorded }
                call.respondText(
                    text = """
                        {
                          "access_token": "dynamic-access",
                          "refresh_token": "dynamic-refresh",
                          "token_type": "Bearer",
                          "expires_in": 3600
                        }
                    """.trimIndent(),
                    contentType = ContentType.Application.Json,
                )
            }
        }
    }

    suspend fun start(): DiscoverableMcpOAuthFixture {
        server.startSuspend(wait = false)
        val port = server.engine.resolvedConnectors().single().port
        origin = "http://$Host:$port"
        return this
    }

    suspend fun stop() {
        server.stopSuspend(100, 2_000)
    }
}

private const val Host: String = "127.0.0.1"
private const val ClientId: String = "test-client"
private const val ClientSecret: String = "test-secret"
private const val AuthorizationCode: String = "authorization-code"
private const val DynamicClientId: String = "dynamic-client"
private const val DynamicScope: String = "device:full"

private val OAuthTestJson = Json { ignoreUnknownKeys = true }

private fun JsonObject.string(name: String): String =
    getValue(name).jsonPrimitive.content
