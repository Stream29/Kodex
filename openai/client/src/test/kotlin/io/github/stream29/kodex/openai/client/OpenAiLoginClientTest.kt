package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiResult
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import kotlin.test.assertEquals

val openAiLoginClientTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("authorization URL uses the Codex PKCE protocol fields") {
        val client = OpenAiLoginClient(
            MockEngine { error("Authorization URL does not make a request.") },
        )
        try {
            val url = Url(
                client.authorizationUrl(
                    OpenAiLoginAuthorization(
                        redirectUri = "http://127.0.0.1:1455/auth/callback",
                        codeChallenge = "challenge",
                        state = "state",
                    ),
                ),
            )

            assertEquals("code", url.parameters["response_type"])
            assertEquals("app_EMoamEEZ73f0CkXaXp7hrann", url.parameters["client_id"])
            assertEquals("http://127.0.0.1:1455/auth/callback", url.parameters["redirect_uri"])
            assertEquals("openid profile email offline_access api.connectors.read api.connectors.invoke", url.parameters["scope"])
            assertEquals("challenge", url.parameters["code_challenge"])
            assertEquals("S256", url.parameters["code_challenge_method"])
            assertEquals("true", url.parameters["id_token_add_organizations"])
            assertEquals("true", url.parameters["codex_cli_simplified_flow"])
            assertEquals("state", url.parameters["state"])
            assertEquals("codex_cli_rs", url.parameters["originator"])
            assertEquals(null, url.parameters["allowed_workspace_id"])
        } finally {
            client.close()
        }
    }

    test("authorization-code exchange posts a form-encoded PKCE request") {
        val client = OpenAiLoginClient(
            MockEngine { request ->
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("https://auth.openai.com/oauth/token", request.url.toString())
                assertEquals(
                    ContentType.Application.FormUrlEncoded,
                    requireNotNull(request.body.contentType).withoutParameters(),
                )
                val form = parseQueryString(
                    (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString(),
                )
                assertEquals("authorization_code", form["grant_type"])
                assertEquals("authorization-code", form["code"])
                assertEquals("http://127.0.0.1:1455/auth/callback", form["redirect_uri"])
                assertEquals("app_EMoamEEZ73f0CkXaXp7hrann", form["client_id"])
                assertEquals("verifier", form["code_verifier"])
                respond(
                    content = """{"id_token":"id","access_token":"access","refresh_token":"refresh"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        )
        try {
            val tokens = when (
                val result = client.exchangeAuthorizationCode(
                    OpenAiAuthorizationCodeExchange(
                        authorizationCode = "authorization-code",
                        redirectUri = "http://127.0.0.1:1455/auth/callback",
                        codeVerifier = "verifier",
                    ),
                )
            ) {
                is OpenAiResult.Success -> result.value
                is OpenAiResult.Failure -> error(result.error.message)
            }

            assertEquals("id", tokens.idToken)
            assertEquals("access", tokens.accessToken)
            assertEquals("refresh", tokens.refreshToken)
        } finally {
            client.close()
        }
    }

    test("refresh posts the Codex-compatible JSON payload") {
        val client = OpenAiLoginClient(
            MockEngine { request ->
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("https://auth.openai.com/oauth/token", request.url.toString())
                assertEquals(ContentType.Application.Json, request.body.contentType)
                assertEquals(
                    """{"client_id":"app_EMoamEEZ73f0CkXaXp7hrann","grant_type":"refresh_token","refresh_token":"old-refresh"}""",
                    (request.body as TextContent).text,
                )
                respond(
                    content = """{"access_token":"new-access","refresh_token":"new-refresh"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        )
        try {
            val response = when (val result = client.refreshSubscriptionTokens("old-refresh")) {
                is OpenAiResult.Success -> result.value
                is OpenAiResult.Failure -> error(result.error.message)
            }

            assertEquals(null, response.idToken)
            assertEquals("new-access", response.accessToken)
            assertEquals("new-refresh", response.refreshToken)
        } finally {
            client.close()
        }
    }

    test("token endpoint failures are returned as a login result") {
        val client = OpenAiLoginClient(
            MockEngine {
                respond(
                    content = "temporarily unavailable",
                    status = HttpStatusCode.BadGateway,
                )
            },
        )
        try {
            val result = client.refreshSubscriptionTokens("old-refresh")

            assertEquals(
                OpenAiResult.Failure(
                    io.github.stream29.kodex.openai.OpenAiLoginError(
                        statusCode = HttpStatusCode.BadGateway.value,
                        message = "OpenAI login request failed with HTTP 502 (Bad Gateway).",
                    ),
                ),
                result,
            )
        } finally {
            client.close()
        }
    }

    test("requestDeviceCode posts client_id, decodes string or integer interval, and builds verification URL") {
        var calls = 0
        val client = OpenAiLoginClient(
            MockEngine { request ->
                calls++
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("https://auth.openai.com/api/accounts/deviceauth/usercode", request.url.toString())
                assertEquals(ContentType.Application.Json, request.body.contentType)
                assertEquals(
                    """{"client_id":"app_EMoamEEZ73f0CkXaXp7hrann"}""",
                    (request.body as TextContent).text,
                )
                val body = if (calls == 1) {
                    """{"device_auth_id":"dev-1","user_code":"ABCD-1234","interval":"7"}"""
                } else {
                    """{"device_auth_id":"dev-2","usercode":"EFGH-5678","interval":0}"""
                }
                respond(
                    content = body,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        )
        try {
            val first = (client.requestDeviceCode() as OpenAiResult.Success).value
            assertEquals("dev-1", first.deviceAuthId)
            assertEquals("ABCD-1234", first.userCode)
            assertEquals("https://auth.openai.com/codex/device", first.verificationUrl)
            assertEquals("https://auth.openai.com/deviceauth/callback", first.callbackRedirectUri)
            assertEquals(7L, first.intervalSeconds)

            val second = (client.requestDeviceCode() as OpenAiResult.Success).value
            assertEquals("dev-2", second.deviceAuthId)
            assertEquals("EFGH-5678", second.userCode)
            assertEquals(5L, second.intervalSeconds)
        } finally {
            client.close()
        }
    }

    test("pollDeviceCodeAuthorization maps 403/404 to Pending, 200 to Authorized, and 5xx to Failure") {
        val statuses = ArrayDeque(listOf(HttpStatusCode.NotFound, HttpStatusCode.Forbidden, HttpStatusCode.OK, HttpStatusCode.BadGateway))
        val client = OpenAiLoginClient(
            MockEngine { request ->
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("https://auth.openai.com/api/accounts/deviceauth/token", request.url.toString())
                assertEquals(
                    """{"device_auth_id":"dev-1","user_code":"ABCD-1234"}""",
                    (request.body as TextContent).text,
                )
                when (val next = statuses.removeFirst()) {
                    HttpStatusCode.OK -> respond(
                        content = """{"authorization_code":"auth-code","code_challenge":"chal","code_verifier":"verif"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                    else -> respond(content = "status ${next.value}", status = next)
                }
            },
        )
        try {
            val challenge = io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge(
                deviceAuthId = "dev-1",
                userCode = "ABCD-1234",
                verificationUrl = "https://auth.openai.com/codex/device",
                callbackRedirectUri = "https://auth.openai.com/deviceauth/callback",
                intervalSeconds = 5L,
            )
            assertEquals(OpenAiResult.Success(OpenAiDeviceCodePoll.Pending), client.pollDeviceCodeAuthorization(challenge))
            assertEquals(OpenAiResult.Success(OpenAiDeviceCodePoll.Pending), client.pollDeviceCodeAuthorization(challenge))
            val authorized = (client.pollDeviceCodeAuthorization(challenge) as OpenAiResult.Success).value
            val code = (authorized as OpenAiDeviceCodePoll.Authorized).authorization
            assertEquals("auth-code", code.authorizationCode)
            assertEquals("chal", code.codeChallenge)
            assertEquals("verif", code.codeVerifier)
            val failure = client.pollDeviceCodeAuthorization(challenge) as OpenAiResult.Failure
            assertEquals(502, failure.error.statusCode)
        } finally {
            client.close()
        }
    }
}
