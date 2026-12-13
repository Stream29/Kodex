package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.env.protocol.HttpUpgradeRejection
import io.github.stream29.kodex.env.protocol.classifyHttpUpgradeFailure
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.call
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post as postRoute
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private fun parseJsonObject(text: String): JsonObject =
    Json.parseToJsonElement(text) as JsonObject

private fun extractSessionCookie(setCookieHeader: String?): String {
    assertNotNull(setCookieHeader, "Expected Set-Cookie header")
    assertTrue("HttpOnly" in setCookieHeader, "Cookie must be HttpOnly")
    assertTrue("SameSite=Strict" in setCookieHeader, "Cookie must be SameSite=Strict")
    return setCookieHeader.substringBefore(';')
}

val desktopBusinessRelayBoundaryTest by testSuite {
    test("existing business routes, bounded bodies, strict headers and upstream redirect refusal") {
        withContext(Dispatchers.Default) {
            val redirect = MutableStateFlow(false)
            val overBudget = MutableStateFlow(false)
            val attempts = MutableStateFlow(0)
            val reads = MutableStateFlow(0)
            val redirectDestinations = MutableStateFlow(0)
            val token = newDesktopSecret()
            val nonce = "1700000000000.81ffeeb4-bbd5-44c5-a962-98d2f425f765"
            val requestId = "390e5b44-414a-4f33-b53a-5f1b712153a1"
            val upstream = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
                routing {
                    get("/vendor/api/v1/auth/session") {
                        call.respondText("""{"authenticated":true,"business_protocol":"$TestBusinessProtocolVersion"}""",
                            ContentType.Application.Json)
                    }
                    get("/vendor/api/agents/{agentId}/state") {
                        reads.value++
                        val headers = call.request.headers
                        check(headers[HttpHeaders.Authorization] == "Bearer $token")
                        check(headers[HttpHeaders.Cookie] == null && headers[HttpHeaders.Origin] == null)
                        check(headers["X-Forwarded-Host"] == null && headers["X-Unapproved"] == null)
                        check(headers[BusinessCommandNonceHeader] == nonce)
                        check(headers[HttpHeaders.Accept] == "application/json")
                        check(call.request.local.version == "HTTP/1.1")
                        if (redirect.value) {
                            call.response.header(HttpHeaders.Location, "/outside")
                            call.respondText(token, status = HttpStatusCode.Found)
                        } else {
                            call.response.header(HttpHeaders.XRequestId, requestId)
                            call.response.header(HttpHeaders.SetCookie, "do_not_copy=$token")
                            call.response.header(HttpHeaders.Authorization, "Bearer $token")
                            call.response.header(BusinessCommandNonceHeader, nonce)
                            call.response.header("X-Unapproved", token)
                            call.respondText(if (overBudget.value)
                                "\"${"x".repeat(DesktopBusinessMaxBodyBytes)}\"" else "\"ok\"",
                                ContentType.Application.Json)
                        }
                    }
                    postRoute("/vendor/api/agents/{agentId}/messages") {
                        attempts.value++
                        check(call.request.headers.getAll(BusinessCommandNonceHeader) == listOf(nonce))
                        check(call.request.headers.getAll(HttpHeaders.XRequestId) == listOf(requestId))
                        check(call.receiveText().length > 16 * 1024)
                        call.response.header(HttpHeaders.XRequestId, requestId)
                        call.respondText("""{"code":"COMMAND_ATTEMPT_UNCONFIRMED","requestId":"$requestId","effect":"unknown"}""",
                            ContentType.Application.Json, HttpStatusCode.Conflict)
                    }
                    get("/outside") {
                        redirectDestinations.value++
                        call.respondText("Should not be contacted")
                    }
                }
            }
            upstream.startSuspend()
            try {
                val port = upstream.engine.resolvedConnectors().single().port
                val http = HttpClient(ClientCIO) { followRedirects = false }
                try {
                    withCloudDesktopFrontendHost(
                        TestBusinessProtocolVersion,
                        "http://127.0.0.1:$port/vendor", token, "test", ::newDesktopSecret,
                    ) { launch ->
                        val origin = launch.substringBefore("/launch")
                        val cookie = extractSessionCookie(http.get(launch).headers[HttpHeaders.SetCookie])
                        assertEquals(HttpStatusCode.Forbidden, http.get(launch).status)
                        val state = "$origin/api/agents/37/state"
                        val command = "$origin/api/agents/37/messages"
                        fun io.ktor.client.request.HttpRequestBuilder.browser(originOverride: String = origin) {
                            header(HttpHeaders.Cookie, cookie)
                            header(HttpHeaders.Origin, originOverride)
                            header(HttpHeaders.Accept, "application/json")
                        }
                        assertEquals(HttpStatusCode.Unauthorized, http.get(state) { header(HttpHeaders.Origin, origin) }.status)
                        assertEquals(HttpStatusCode.Forbidden, http.get(state) { browser("https://else.invalid") }.status)
                        assertEquals(HttpStatusCode.Forbidden, http.get(state) {
                            browser(); header(HttpHeaders.Host, "else.invalid")
                        }.status)
                        for (route in listOf("/api/agents/37/state/", "/api/agents/37/../state",
                            "/api/agents/37/%2Fstate", "/api/v1/unknown", "/__fixture/status")) {
                            assertTrue(http.get(origin + route) { browser() }.status.value in 400..499)
                        }
                        assertTrue(http.post(state) { browser() }.status.value in 400..499)
                        assertEquals(0, reads.value)
                        val read = http.get(state) {
                            browser()
                            header(HttpHeaders.Authorization, "Bearer browser-header-not-used")
                            header("X-Forwarded-Host", "else.invalid")
                            header("X-Unapproved", "never-forward")
                            header(BusinessCommandNonceHeader, nonce)
                        }
                        assertEquals(HttpStatusCode.OK, read.status)
                        assertEquals("\"ok\"", read.bodyAsText())
                        assertEquals(requestId, read.headers[HttpHeaders.XRequestId])
                        assertEquals("no-store", read.headers[HttpHeaders.CacheControl])
                        for (name in listOf(HttpHeaders.SetCookie, HttpHeaders.Authorization, BusinessCommandNonceHeader, "X-Unapproved")) {
                            assertNull(read.headers[name])
                        }
                        assertEquals(HttpStatusCode.Forbidden, http.post(command) { browser() }.status)
                        assertEquals(HttpStatusCode.BadRequest, http.post(command) {
                            browser()
                            header("X-Kodex-Protocol", TestBusinessProtocolVersion)
                            header(BusinessCommandNonceHeader, nonce)
                            header(BusinessCommandNonceHeader, nonce)
                        }.status)
                        assertEquals(0, attempts.value)
                        val conflict = http.post(command) {
                            browser()
                            header("X-Kodex-Protocol", TestBusinessProtocolVersion)
                            header(BusinessCommandNonceHeader, nonce)
                            header(HttpHeaders.XRequestId, requestId)
                            contentType(ContentType.Application.Json)
                            setBody("""{"content":[{"type":"input_text","text":"${"a".repeat(20 * 1024)}"}]}""")
                        }
                        assertEquals(HttpStatusCode.Conflict, conflict.status)
                        assertEquals(requestId, conflict.headers[HttpHeaders.XRequestId])
                        assertTrue("\"unknown\"" in conflict.bodyAsText())
                        assertEquals(1, attempts.value)
                        assertEquals(HttpStatusCode.PayloadTooLarge, http.post("$origin/api/directories/validate") {
                            browser()
                            header("X-Kodex-Protocol", TestBusinessProtocolVersion)
                            contentType(ContentType.Application.Json)
                            setBody("x".repeat(DesktopBusinessMaxBodyBytes + 1))
                        }.status)
                        overBudget.value = true
                        assertEquals(HttpStatusCode.BadGateway, http.get(state) {
                            browser(); header(BusinessCommandNonceHeader, nonce)
                        }.status, "response budget")
                        redirect.value = true
                        val refused = http.get(state) { browser(); header(BusinessCommandNonceHeader, nonce) }
                        assertEquals(HttpStatusCode.BadGateway, refused.status)
                        assertNull(refused.headers[HttpHeaders.Location])
                        assertFalse(refused.bodyAsText().contains(token))
                        assertEquals(0, redirectDestinations.value)
                    }
                } finally {
                    http.close()
                }
            } finally {
                withContext(NonCancellable) { upstream.stopSuspend() }
            }
        }
    }
    test("raw target validation is independent of business parameters and rejects ambiguous paths and malformed queries") {
        val path = "/api/agents/37/outputs/9007199254740997/parts/AAAAAAAAAAAAAAAAAAAAAA"
        assertTrue(isDesktopBusinessTarget("$path?offset=8&filter=a%20b&filter=c&empty="))
        for (suffix in listOf("?", "?offset", "?=8", "?offset=8&", "?offset=%G0", "?offset=%C0%AF", "?offset=8#foo")) {
            assertFalse(isDesktopBusinessTarget(path + suffix), suffix)
        }
        for (target in listOf("/api", "/api/v1", "/api/v1/unknown", "/api/%761/auth/session",
            "/api/../future", "/api/%2e/future", "/api/future%2Fprobe", "/api/future%5cprobe",
            "/api//future", "/api/future/", "/api/future\\probe", "/api/future\u0000probe",
            "/api/future%00probe", "https://foreign.invalid/api/future")) {
            assertFalse(isDesktopBusinessTarget(target), target)
        }
    }
}

private data class UpstreamBehavior(
    val sessionStatus: MutableStateFlow<HttpStatusCode> = MutableStateFlow(HttpStatusCode.OK),
    val sessionBody: MutableStateFlow<String?> = MutableStateFlow(null),
    val sessionProtocol: MutableStateFlow<String> = MutableStateFlow(TestBusinessProtocolVersion),
    val sessionAuthenticated: MutableStateFlow<Boolean> = MutableStateFlow(true),
    val lastSessionAuthHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val lastSessionCookieHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val lastSessionOriginHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val lastBusinessAuthHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val lastBusinessCookieHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val lastBusinessOriginHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val staticRequests: MutableStateFlow<Int> = MutableStateFlow(0),
)

private val workspaceRequests = mapOf(
    "/api/workspace/entries/list" to """{"environmentId":"device-a","directory":"/repo"}""",
    "/api/workspace/files/read" to """{"environmentId":"device-a","path":"index.html","workingDirectory":"/repo"}""",
    "/api/workspace/files/open-local" to """{"environmentId":"device-a","path":"/repo/index.html"}""",
)

private suspend fun <R> withFakeUpstreamCloudBackend(
    behavior: UpstreamBehavior = UpstreamBehavior(),
    basePath: String = "",
    block: suspend (baseUrl: String) -> R,
): R {
    val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
        routing {
            get("$basePath/index.html") {
                behavior.staticRequests.value++
                check(call.request.headers[HttpHeaders.Authorization] == null)
                call.respondText("<!doctype html><title>Kodex Desktop</title>", ContentType.Text.Html)
            }
            get("$basePath/api/v1/auth/session") {
                behavior.lastSessionAuthHeader.value = call.request.headers[HttpHeaders.Authorization]
                behavior.lastSessionCookieHeader.value = call.request.headers[HttpHeaders.Cookie]
                behavior.lastSessionOriginHeader.value = call.request.headers[HttpHeaders.Origin]
                call.response.header(HttpHeaders.SetCookie, "upstream_leak=should_not_reflect; HttpOnly")
                val status = behavior.sessionStatus.value
                behavior.sessionBody.value?.let {
                    call.response.header(HttpHeaders.XRequestId, "session-probe-fixture")
                    call.respondText(it, ContentType.Application.Json, status)
                    return@get
                }
                if (status != HttpStatusCode.OK) {
                    call.respondText(
                        buildJsonObject { put("error", "Upstream status ${status.value}") }.toString(),
                        ContentType.Application.Json,
                        status,
                    )
                    return@get
                }
                call.respondText(
                    buildJsonObject {
                        put("authenticated", behavior.sessionAuthenticated.value)
                        put("business_protocol", behavior.sessionProtocol.value)
                        put("backend_instance_id", "backend-inst-real-42")
                        put("backend_url", "https://ignore-upstream-value.example.com")
                    }.toString(),
                    ContentType.Application.Json,
                    HttpStatusCode.OK,
                )
            }
            get("$basePath/api/settings/backend") {
                behavior.lastBusinessAuthHeader.value = call.request.headers[HttpHeaders.Authorization]
                behavior.lastBusinessCookieHeader.value = call.request.headers[HttpHeaders.Cookie]
                behavior.lastBusinessOriginHeader.value = call.request.headers[HttpHeaders.Origin]
                call.respondText("""{"model":"gpt-5"}""", ContentType.Application.Json)
            }
            for ((path, expectedBody) in workspaceRequests) {
                postRoute("$basePath$path") {
                    check(call.request.headers[HttpHeaders.Authorization] == "Bearer host-bearer-secret-token")
                    check(call.request.headers[HttpHeaders.Cookie] == null)
                    check(call.request.headers["X-Kodex-Protocol"] == TestBusinessProtocolVersion)
                    if (path.endsWith("/open-local")) {
                        check(call.request.headers[BusinessCommandNonceHeader] == "1700000000000.81ffeeb4-bbd5-44c5-a962-98d2f425f765")
                    }
                    check(call.receiveText() == expectedBody)
                    call.respondText("""{"relayed":true}""", ContentType.Application.Json)
                }
            }
            get("$basePath/api/settings/backend/changes") {
                behavior.lastBusinessAuthHeader.value = call.request.headers[HttpHeaders.Authorization]
                behavior.lastBusinessCookieHeader.value = call.request.headers[HttpHeaders.Cookie]
                behavior.lastBusinessOriginHeader.value = call.request.headers[HttpHeaders.Origin]
                call.respondText(
                    "event: snapshot\ndata: {\"model\":\"gpt-5\"}\n\n",
                    ContentType.Text.EventStream,
                )
            }
        }
    }
    server.startSuspend()
    val port = server.engine.resolvedConnectors().single().port
    return try {
        block("http://127.0.0.1:$port$basePath")
    } finally {
        withContext(NonCancellable) { server.stopSuspend() }
    }
}

val cloudDesktopFrontendHostTest by testSuite {
    test("loopback security, session proxy, retired /rpc/v1 426, and HTTP/SSE business relay") {
        withContext(Dispatchers.Default) {
        val behavior = UpstreamBehavior()
        withFakeUpstreamCloudBackend(behavior, basePath = "/kodex") { upstreamUrl ->
            var secretCount = 0
            withCloudDesktopFrontendHost(
                protocolVersion = TestBusinessProtocolVersion,
                backendUrl = upstreamUrl,
                token = "host-bearer-secret-token",
                backendLabel = "cloud.example.com",
                newSecret = {
                    secretCount++
                    if (secretCount == 1) "a".repeat(64) else "b".repeat(64)
                },
            ) { launchUrl ->
                assertTrue("/launch?ticket=" in launchUrl, "The browser and system engine must retain /launch.")
                val origin = launchUrl.substringBefore("/launch")
                val port = origin.substringAfterLast(':').toInt()
                val http = HttpClient(ClientCIO) {
                    followRedirects = false
                    install(ClientWebSockets)
                }
                try {
                    // Unauthenticated session probe fails with 401 and hostManagedAuth=true.
                    val unauth = http.get("$origin/api/v1/auth/session")
                    assertEquals(HttpStatusCode.Unauthorized, unauth.status)
                    assertEquals(true, parseJsonObject(unauth.bodyAsText())["hostManagedAuth"]?.jsonPrimitive?.booleanOrNull)

                    // Single-use /launch?ticket=... sets HttpOnly; SameSite=Strict cookie and redirects to /.
                    val launch = http.get(launchUrl)
                    assertEquals(HttpStatusCode.Found, launch.status)
                    assertEquals("/", launch.headers[HttpHeaders.Location])
                    val cookie = extractSessionCookie(launch.headers[HttpHeaders.SetCookie])
                    val reuse = http.get(launchUrl)
                    assertEquals(HttpStatusCode.Forbidden, reuse.status)

                    // Login/logout disabled with 403 + hostManagedAuth=true.
                    val login = http.post("$origin/api/v1/auth/login") { header(HttpHeaders.Cookie, cookie) }
                    assertEquals(HttpStatusCode.Forbidden, login.status)
                    assertEquals(true, parseJsonObject(login.bodyAsText())["hostManagedAuth"]?.jsonPrimitive?.booleanOrNull)
                    val logout = http.post("$origin/api/v1/auth/logout") { header(HttpHeaders.Cookie, cookie) }
                    assertEquals(HttpStatusCode.Forbidden, logout.status)

                    // Authenticated /api/v1/auth/session proxies upstream, merges hostManagedAuth=true,
                    // preserves backend identity, supplies the actual public backend base, and does not forward credentials.
                    val session = http.get("$origin/api/v1/auth/session") {
                        header(HttpHeaders.Cookie, cookie)
                        header(HttpHeaders.Origin, origin)
                    }
                    assertEquals(HttpStatusCode.OK, session.status)
                    assertNull(session.headers[HttpHeaders.SetCookie], "Must not reflect upstream Set-Cookie")
                    val sessionBody = session.bodyAsText()
                    val sessionJson = parseJsonObject(sessionBody)
                    assertFalse(sessionBody.contains("host-bearer-secret-token"))
                    assertFalse(sessionBody.contains(cookie.substringAfter('=')))
                    assertEquals(true, sessionJson["authenticated"]?.jsonPrimitive?.booleanOrNull)
                    assertEquals(TestBusinessProtocolVersion, sessionJson["business_protocol"]?.jsonPrimitive?.contentOrNull)
                    assertNull(sessionJson["working_directory"])
                    assertEquals(upstreamUrl, sessionJson["backend_url"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("backend-inst-real-42", sessionJson["backend_instance_id"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("cloud.example.com", sessionJson["token_label"]?.jsonPrimitive?.contentOrNull)
                    assertEquals(true, sessionJson["hostManagedAuth"]?.jsonPrimitive?.booleanOrNull)
                    assertEquals("Bearer host-bearer-secret-token", behavior.lastSessionAuthHeader.value)
                    assertNull(behavior.lastSessionCookieHeader.value)
                    assertNull(behavior.lastSessionOriginHeader.value)

                    // Retired /rpc/v1 responds with 426 Upgrade Required on GET and WebSocket upgrade attempts.
                    for (url in listOf("$origin/rpc/v1", "$origin/rpc/v1?protocol=$TestBusinessProtocolVersion")) {
                        val retiredGet = http.get(url) {
                            header(HttpHeaders.Cookie, cookie)
                            header(HttpHeaders.Origin, origin)
                        }
                        assertEquals(HttpStatusCode.UpgradeRequired, retiredGet.status)
                        assertEquals("no-store", retiredGet.headers[HttpHeaders.CacheControl])
                        val retiredJson = parseJsonObject(retiredGet.bodyAsText())
                        assertEquals(true, retiredJson["hostManagedAuth"]?.jsonPrimitive?.booleanOrNull)
                        val retiredError = retiredJson["error"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        assertTrue("retired" in retiredError && TestBusinessProtocolVersion in retiredError)
                    }
                    assertEquals(HttpStatusCode.UpgradeRequired, http.get("$origin/rpc/v1").status)
                    val wsUpgradeFailure = assertFailsWith<Throwable> {
                        http.webSocketSession("ws://127.0.0.1:$port/rpc/v1?protocol=$TestBusinessProtocolVersion") {
                            header(HttpHeaders.Cookie, cookie)
                            header(HttpHeaders.Origin, origin)
                        }
                    }
                    assertEquals(
                        HttpUpgradeRejection.UpgradeRequired,
                        classifyHttpUpgradeFailure(wsUpgradeFailure) {
                            (it as? ResponseException)?.response?.status?.value
                        },
                        "Unexpected WS failure: ${wsUpgradeFailure::class.simpleName}: ${wsUpgradeFailure.message}",
                    )

                    assertEquals(HttpStatusCode.Forbidden, http.get("$origin/").status)
                    // Upstream asset serving + path traversal rejection.
                    val index = http.get("$origin/") { header(HttpHeaders.Cookie, cookie) }
                    assertEquals(HttpStatusCode.OK, index.status)
                    assertTrue("Kodex Desktop" in index.bodyAsText())
                    val policy = assertNotNull(index.headers["Content-Security-Policy"]).split(';').map(String::trim)
                    assertTrue("frame-src 'self' data: blob:" in policy)
                    assertTrue("frame-ancestors 'none'" in policy)
                    assertTrue("object-src 'none'" in policy)
                    assertTrue("form-action 'none'" in policy)
                    assertEquals(HttpStatusCode.NotFound, http.get("$origin/../secret.txt").status)

                    // HTTP and SSE business relay via installDesktopBusinessRoutes.
                    val settings = http.get("$origin/api/settings/backend") {
                        header(HttpHeaders.Cookie, cookie)
                        header(HttpHeaders.Origin, origin)
                        header(HttpHeaders.Accept, "application/json")
                    }
                    assertEquals(HttpStatusCode.OK, settings.status)
                    assertEquals("""{"model":"gpt-5"}""", settings.bodyAsText())
                    assertEquals("Bearer host-bearer-secret-token", behavior.lastBusinessAuthHeader.value)
                    assertNull(behavior.lastBusinessCookieHeader.value)
                    assertNull(behavior.lastBusinessOriginHeader.value)

                    val settingsSse = http.get("$origin/api/settings/backend/changes") {
                        header(HttpHeaders.Cookie, cookie)
                        header(HttpHeaders.Origin, origin)
                        header(HttpHeaders.Accept, "text/event-stream")
                    }
                    assertEquals(HttpStatusCode.OK, settingsSse.status)
                    assertEquals(ContentType.Text.EventStream, settingsSse.contentType()?.withoutParameters())
                    val sseBody = settingsSse.bodyAsText()
                    assertTrue("event: snapshot" in sseBody)
                    assertTrue(""""model":"gpt-5"""" in sseBody)

                    for ((path, payload) in workspaceRequests) {
                        val relayed = http.post(origin + path) {
                            header(HttpHeaders.Cookie, cookie)
                            header(HttpHeaders.Origin, origin)
                            header("X-Kodex-Protocol", TestBusinessProtocolVersion)
                            if (path.endsWith("/open-local")) {
                                header(BusinessCommandNonceHeader, "1700000000000.81ffeeb4-bbd5-44c5-a962-98d2f425f765")
                            }
                            contentType(ContentType.Application.Json)
                            setBody(payload)
                        }
                        assertEquals(HttpStatusCode.OK, relayed.status, path)
                        assertEquals("""{"relayed":true}""", relayed.bodyAsText(), path)
                    }

                    // Upstream transient 503 maps to 503 with hostManagedAuth=true.
                    behavior.sessionStatus.value = HttpStatusCode.ServiceUnavailable
                    val transientReply = http.get("$origin/api/v1/auth/session") {
                        header(HttpHeaders.Cookie, cookie)
                    }
                    assertEquals(HttpStatusCode.ServiceUnavailable, transientReply.status)
                    assertEquals(true, parseJsonObject(transientReply.bodyAsText())["hostManagedAuth"]?.jsonPrimitive?.booleanOrNull)
                    behavior.sessionStatus.value = HttpStatusCode.OK

                    // Upstream terminal 403 maps to 403 with hostManagedAuth=true.
                    behavior.sessionStatus.value = HttpStatusCode.Forbidden
                    behavior.sessionBody.value = """
                        {"error":"Bearer host-bearer-secret-token cannot use frontend role",
                         "detail":{"cause":"role denied by policy","token":"other-fixture-secret"},
                         "cookie":"private-upstream-cookie","requestId":"body-fixture-request"}
                    """.trimIndent()
                    val forbiddenReply = http.get("$origin/api/v1/auth/session") {
                        header(HttpHeaders.Cookie, cookie)
                    }
                    assertEquals(HttpStatusCode.Forbidden, forbiddenReply.status)
                    val forbiddenBody = forbiddenReply.bodyAsText()
                    assertEquals(true, parseJsonObject(forbiddenBody)["hostManagedAuth"]?.jsonPrimitive?.booleanOrNull)
                    assertEquals("session-probe-fixture", forbiddenReply.headers[HttpHeaders.XRequestId])
                    for (detail in listOf("HTTP 403", "cannot use frontend role", "role denied by policy", "body-fixture-request")) {
                        assertTrue(detail in forbiddenBody)
                    }
                    for (secret in listOf("host-bearer-secret-token", "other-fixture-secret", "private-upstream-cookie")) {
                        assertFalse(secret in forbiddenBody)
                    }
                    behavior.sessionStatus.value = HttpStatusCode.OK
                    behavior.sessionBody.value = """{"password":"unclosed-fixture-password"""
                    val malformed = http.get("$origin/api/v1/auth/session") { header(HttpHeaders.Cookie, cookie) }
                    assertEquals(HttpStatusCode.BadGateway, malformed.status)
                    val diagnostic = malformed.bodyAsText()
                    assertTrue("HTTP 200" in diagnostic && "JsonDecodingException" in diagnostic)
                    assertFalse("unclosed-fixture-password" in diagnostic)
                    behavior.sessionBody.value = null
                } finally {
                    http.close()
                }
            }
        }
        }
    }

    if (chromeAppSupported) test("Chrome's configured launch alias shares the original relay ticket exchange") {
        withContext(Dispatchers.Default) {
            withFakeUpstreamCloudBackend { backendUrl ->
                withCloudDesktopFrontendHost(
                    protocolVersion = TestBusinessProtocolVersion,
                    backendUrl = backendUrl,
                    token = TokenFixture,
                    backendLabel = "Fixture",
                    newSecret = sequentialConnectSecrets(),
                ) { launchUrl ->
                    val origin = launchUrl.substringBefore(DesktopRelayLaunchRoute)
                    val chromeUrl = "$origin/kodex-launch?${launchUrl.substringAfter('?')}"
                    HttpClient(ClientCIO) { followRedirects = false }.use { http ->
                        assertEquals(HttpStatusCode.Forbidden, http.get("$origin/kodex-launch").status)
                        assertEquals(HttpStatusCode.Forbidden, http.get(chromeUrl) {
                            header(HttpHeaders.Origin, "https://elsewhere.example")
                        }.status)
                        val launch = http.get(chromeUrl)
                        assertEquals(HttpStatusCode.Found, launch.status)
                        assertEquals("/", launch.headers[HttpHeaders.Location])
                        assertEquals("no-referrer", launch.headers["Referrer-Policy"])
                        val setCookie = launch.headers[HttpHeaders.SetCookie]
                        val cookie = extractSessionCookie(setCookie)
                        assertTrue("Path=/" in setCookie.orEmpty())
                        assertEquals(HttpStatusCode.Forbidden, http.get(chromeUrl).status)
                        assertEquals(HttpStatusCode.Forbidden, http.get(launchUrl).status)
                        val home = http.get("$origin/") { header(HttpHeaders.Cookie, cookie) }
                        assertEquals(HttpStatusCode.OK, home.status)
                        assertTrue("Kodex Desktop" in home.bodyAsText())
                        val session = http.get("$origin/api/v1/auth/session") {
                            header(HttpHeaders.Cookie, cookie)
                        }
                        assertEquals(HttpStatusCode.OK, session.status)
                    }
                }
            }
        }
    }

    test("startup preflight rejects unauthenticated and wrong protocol before launching") {
        withContext(Dispatchers.Default) {
        val behavior = UpstreamBehavior(
            sessionProtocol = MutableStateFlow("0.14.0"),
        )
        withFakeUpstreamCloudBackend(behavior) { upstreamUrl ->
            var launched = false
            var seq = 0
            fun nextSecret(): String {
                seq++
                return seq.toString(16).padStart(64, '0')
            }
            val incompatible = assertFailsWith<IllegalStateException> {
                withCloudDesktopFrontendHost(
                    protocolVersion = TestBusinessProtocolVersion,
                    backendUrl = upstreamUrl,
                    token = "host-token",
                    backendLabel = "cloud.example.com",
                    newSecret = ::nextSecret,
                ) {
                    launched = true
                }
            }
            assertFalse(incompatible is DesktopFrontendAuthenticationRequiredException)
            assertFalse(launched)

            behavior.sessionProtocol.value = TestBusinessProtocolVersion
            behavior.sessionAuthenticated.value = false
            assertFailsWith<DesktopFrontendAuthenticationRequiredException> {
                withCloudDesktopFrontendHost(
                    protocolVersion = TestBusinessProtocolVersion,
                    backendUrl = upstreamUrl,
                    token = "host-token",
                    backendLabel = "cloud.example.com",
                    newSecret = ::nextSecret,
                ) {
                    launched = true
                }
            }
            assertFalse(launched)

            behavior.sessionAuthenticated.value = true
            behavior.sessionStatus.value = HttpStatusCode.Unauthorized
            val rejected = assertFailsWith<DesktopFrontendAuthenticationRequiredException> {
                withCloudDesktopFrontendHost(
                    protocolVersion = TestBusinessProtocolVersion,
                    backendUrl = upstreamUrl,
                    token = "host-token",
                    backendLabel = "cloud.example.com",
                    newSecret = ::nextSecret,
                ) {
                    launched = true
                }
            }
            assertTrue("HTTP 401" in rejected.message.orEmpty() && "Upstream status 401" in rejected.message.orEmpty())
            assertFalse(launched)
        }
        }
    }
}

private const val PasswordFixture = "fake password&<secret>"
private const val TokenFixture = "fake-native-bearer"
private const val PublicCodeFixture = "2345-6789"
private const val PollCodeFixture = "private-device-poll-value"

private class ConnectBrowser(private val launchUrl: String, val http: HttpClient, chrome: Boolean = false) {
    val origin = launchUrl.substringBefore(DesktopConnectLaunchRoute)
    private val initialUrl = if (chrome) "$origin/kodex-launch?${launchUrl.substringAfter('?')}" else launchUrl
    private lateinit var sessionCookie: String
    private lateinit var csrf: String

    suspend fun launch() {
        assertTrue("/_kodex/connect/launch?ticket=" in launchUrl, "The original Connect & Sign In URL must not change.")
        assertEquals(HttpStatusCode.Forbidden, http.get("$origin$DesktopConnectPath").status)
        assertEquals(HttpStatusCode.Forbidden, http.get(initialUrl) {
            header(HttpHeaders.Host, "localhost:${origin.substringAfterLast(':')}")
        }.status)
        assertEquals(HttpStatusCode.Forbidden, http.get(initialUrl) {
            header(HttpHeaders.Origin, "https://elsewhere.example")
        }.status)
        assertEquals(HttpStatusCode.Forbidden, http.get(initialUrl) {
            header(HttpHeaders.Origin, "$origin, $origin")
        }.status)
        assertEquals(HttpStatusCode.Forbidden, http.get(initialUrl) {
            header("Sec-Fetch-Site", "same-site")
        }.status)

        val sent = http.get(initialUrl)
        assertEquals(HttpStatusCode.Found, sent.status)
        assertEquals(DesktopConnectPath, sent.headers[HttpHeaders.Location])
        sessionCookie = extractSessionCookie(sent.headers[HttpHeaders.SetCookie])
        assertTrue("Path=$DesktopConnectPath" in sent.headers[HttpHeaders.SetCookie].orEmpty())
        assertEquals(HttpStatusCode.Forbidden, http.get(initialUrl).status)
        if (initialUrl != launchUrl) assertEquals(HttpStatusCode.Forbidden, http.get(launchUrl).status)

        val page = http.get("$origin$DesktopConnectPath") { header(HttpHeaders.Cookie, sessionCookie) }
        assertEquals(HttpStatusCode.OK, page.status)
        assertEquals("no-store", page.headers[HttpHeaders.CacheControl])
        assertEquals("no-referrer", page.headers["Referrer-Policy"])
        assertTrue("frame-ancestors 'none'" in page.headers["Content-Security-Policy"].orEmpty())
        assertTrue("form-action 'none'" in page.headers["Content-Security-Policy"].orEmpty())
        val html = page.bodyAsText()
        csrf = assertNotNull(Regex("""name="kodex-connect-csrf" content="([0-9a-f]{64})"""").find(html)).groupValues[1]
        assertTrue("Connect &amp; Sign In" in html)
        assertTrue("type=\"password\"" in html)
        assertFalse(sessionCookie.substringAfter('=') in html)
        val script = http.get("$origin$DesktopConnectPath/script.js") { header(HttpHeaders.Cookie, sessionCookie) }
        assertEquals(HttpStatusCode.OK, script.status)
        assertTrue("location.replace" in script.bodyAsText())
    }

    suspend fun post(
        path: String,
        body: String? = null,
        requestOrigin: String? = origin,
        withCookie: Boolean = true,
        csrfToken: String? = csrf,
        host: String? = null,
    ): HttpResponse = http.post("$origin$DesktopConnectPath/$path") {
        requestOrigin?.let { header(HttpHeaders.Origin, it) }
        host?.let { header(HttpHeaders.Host, it) }
        if (withCookie) header(HttpHeaders.Cookie, sessionCookie)
        csrfToken?.let { header("X-Kodex-Connect-CSRF", it) }
        contentType(ContentType.Application.Json)
        if (body != null) setBody(body)
    }

    suspend fun awaitStatus(phase: String): JsonObject = withTimeout(5.seconds) {
        var status = status()
        while (status["phase"]?.jsonPrimitive?.contentOrNull != phase) {
            delay(20)
            status = status()
        }
        status
    }

    suspend fun status(): JsonObject {
        val response = post("status")
        assertEquals(HttpStatusCode.OK, response.status)
        val raw = response.bodyAsText()
        assertFalse(PasswordFixture in raw || TokenFixture in raw || PollCodeFixture in raw)
        return parseJsonObject(raw)
    }

    suspend fun cancel(attemptId: String): HttpResponse = post(
        "cancel",
        buildJsonObject { put("attemptId", attemptId) }.toString(),
    )

    suspend fun followHandoff(path: String): HttpResponse {
        assertTrue(path.startsWith("$DesktopConnectRelayPath?ticket="))
        assertEquals(HttpStatusCode.Forbidden, http.get("$origin$path").status)
        if (initialUrl != launchUrl) {
            assertEquals(HttpStatusCode.Forbidden, http.get("$origin/kodex-launch?${path.substringAfter('?')}") {
                header(HttpHeaders.Cookie, sessionCookie)
            }.status)
        }
        return http.get("$origin$path") {
            header(HttpHeaders.Cookie, sessionCookie)
            header("Sec-Fetch-Site", "same-origin")
        }
    }
}

private fun connectInput(url: String, method: String): String = buildJsonObject {
    put("backendUrl", url)
    put("method", method)
    if (method == "password") {
        put("username", "operator")
        put("password", PasswordFixture)
    }
}.toString()

private fun sequentialConnectSecrets(): () -> String {
    var sequence = 0
    return { (++sequence).toString(16).padStart(64, '0') }
}

val cloudDesktopConnectHostTest by testSuite {
    test("password requires exact local authority, preflights before saving, then hands off on the same origin") {
        withContext(Dispatchers.Default) {
            val upstream = UpstreamBehavior(sessionProtocol = MutableStateFlow("incompatible"))
            withFakeUpstreamCloudBackend(upstream, "/kodex") { backendUrl ->
                val passwordCalls = MutableStateFlow(0)
                val saving = CompletableDeferred<Unit>()
                val finishSave = CompletableDeferred<Unit>()
                withCloudDesktopConnectHost(
                    protocolVersion = TestBusinessProtocolVersion,
                    defaultBackendUrl = null,
                    login = DesktopConnectLogin(
                        withPassword = { url, user, password ->
                            assertEquals(backendUrl, url)
                            assertEquals("operator", user)
                            assertEquals(PasswordFixture, password)
                            passwordCalls.value++
                            TokenFixture
                        },
                        requestApproval = { error("Unexpected browser approval") },
                        save = { url, token ->
                            assertEquals(backendUrl, url)
                            assertEquals(TokenFixture, token)
                            assertEquals("Bearer $TokenFixture", upstream.lastSessionAuthHeader.value)
                            assertNull(upstream.lastSessionOriginHeader.value)
                            assertNull(upstream.lastSessionCookieHeader.value)
                            saving.complete(Unit)
                            finishSave.await()
                        },
                    ),
                    newSecret = sequentialConnectSecrets(),
                ) { launchUrl ->
                    HttpClient(ClientCIO) { followRedirects = false }.use { http ->
                        val browser = ConnectBrowser(launchUrl, http, chrome = chromeAppSupported)
                        browser.launch()
                        assertEquals(HttpStatusCode.Forbidden, http.get(browser.origin).status)
                        assertEquals(0, upstream.staticRequests.value)
                        assertEquals(HttpStatusCode.Unauthorized, http.get("${browser.origin}/api/v1/auth/session").status)
                        val input = connectInput(backendUrl, "password")
                        assertEquals(HttpStatusCode.Forbidden, browser.post("start", input, requestOrigin = null).status)
                        assertEquals(HttpStatusCode.Forbidden, browser.post("start", input, requestOrigin = "null").status)
                        assertEquals(HttpStatusCode.Forbidden, browser.post("start", input, requestOrigin = "${browser.origin}/").status)
                        assertEquals(HttpStatusCode.Forbidden, browser.post("start", input, requestOrigin = "http://127.0.0.1:1").status)
                        assertEquals(HttpStatusCode.Forbidden, browser.post("start", input, host = "127.0.0.1:1").status)
                        assertEquals(HttpStatusCode.Forbidden, browser.post("start", input, withCookie = false).status)
                        assertEquals(HttpStatusCode.Forbidden, browser.post("start", input, csrfToken = "invalid").status)
                        assertEquals(HttpStatusCode.Forbidden, browser.post("status", requestOrigin = "https://cross.example").status)
                        assertEquals(HttpStatusCode.BadRequest, browser.post("start", connectInput("http://unsafe.example", "password")).status)
                        assertEquals(0, passwordCalls.value)

                        val attempt = browser.post("start", input)
                        assertEquals(HttpStatusCode.Accepted, attempt.status)
                        assertFalse(PasswordFixture in attempt.bodyAsText())
                        val diagnostic = browser.awaitStatus("failed")["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        assertTrue("incompatible" in diagnostic && "HTTP 200" in diagnostic)
                        assertFalse(TokenFixture in diagnostic || PasswordFixture in diagnostic)
                        assertFalse(saving.isCompleted, "Do not save credentials after a protocol rejection.")
                        upstream.sessionProtocol.value = TestBusinessProtocolVersion

                        assertEquals(HttpStatusCode.Accepted, browser.post("start", input).status)
                        withTimeout(5.seconds) { saving.await() }
                        assertEquals(setOf("phase", "attemptId"), browser.awaitStatus("working").keys)
                        val conflict = browser.post("start", input)
                        assertEquals(HttpStatusCode.Conflict, conflict.status)
                        assertTrue("Sign-in is already in progress." in conflict.bodyAsText())
                        assertEquals(HttpStatusCode.Forbidden, http.get(browser.origin).status)
                        finishSave.complete(Unit)
                        val ready = browser.awaitStatus("ready")
                        assertEquals(setOf("phase", "launchPath"), ready.keys)
                        val handoff = assertNotNull(ready["launchPath"]?.jsonPrimitive?.contentOrNull)
                        val relay = browser.followHandoff(handoff)
                        assertEquals(HttpStatusCode.Found, relay.status)
                        assertEquals("/", relay.headers[HttpHeaders.Location])
                        val cookies = relay.headers.getAll(HttpHeaders.SetCookie).orEmpty()
                        assertTrue(cookies.any { "Max-Age=0" in it && "Path=$DesktopConnectPath" in it })
                        val relayCookie = extractSessionCookie(cookies.single { it.startsWith("$DesktopSessionCookieName=") })
                        assertEquals(HttpStatusCode.Forbidden, browser.post("status").status)
                        assertEquals(HttpStatusCode.Forbidden, http.get(browser.origin + handoff).status)
                        assertTrue("Kodex Desktop" in http.get(browser.origin) {
                            header(HttpHeaders.Cookie, relayCookie)
                        }.bodyAsText())
                        assertEquals(1, upstream.staticRequests.value)

                        val session = http.get("${browser.origin}/api/v1/auth/session") { header(HttpHeaders.Cookie, relayCookie) }
                        assertEquals(HttpStatusCode.OK, session.status)
                        val raw = session.bodyAsText()
                        assertFalse(TokenFixture in raw || PasswordFixture in raw)
                        assertEquals(true, parseJsonObject(raw)["hostManagedAuth"]?.jsonPrimitive?.booleanOrNull)
                        assertEquals(2, passwordCalls.value)
                    }
                }
            }
        }
    }

    test("sign-in exposes rejection and nested causes without echoing the password or malformed input") {
        withContext(Dispatchers.Default) {
            val backendUrl = "https://fixture.example"
            withCloudDesktopConnectHost(
                protocolVersion = TestBusinessProtocolVersion,
                defaultBackendUrl = backendUrl,
                login = DesktopConnectLogin(
                    withPassword = { _, _, password ->
                        throw IllegalStateException(
                            "Login HTTP 429 requestId: fixture-request",
                            IllegalArgumentException("Password $password was rejected by the login rate limiter"),
                        )
                    },
                    requestApproval = { error("Unexpected approval") },
                    save = { _, _ -> error("Unexpected save") },
                ),
                newSecret = sequentialConnectSecrets(),
            ) { launchUrl ->
                HttpClient(ClientCIO) { followRedirects = false }.use { http ->
                    val browser = ConnectBrowser(launchUrl, http)
                    browser.launch()
                    val malformed = browser.post("start", """{"password":"unclosed-fixture-password""")
                    assertEquals(HttpStatusCode.BadRequest, malformed.status)
                    val parseDiagnostic = malformed.bodyAsText()
                    assertTrue("JsonDecodingException" in parseDiagnostic)
                    assertFalse("unclosed-fixture-password" in parseDiagnostic)
                    assertEquals(HttpStatusCode.Accepted, browser.post("start", connectInput(backendUrl, "password")).status)
                    val message = browser.awaitStatus("failed")["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    assertTrue("HTTP 429" in message && "fixture-request" in message)
                    assertTrue("IllegalArgumentException" in message && "login rate limiter" in message)
                    assertFalse(PasswordFixture in message)
                }
            }
        }
    }

    test("approval refuses unexpected destinations and does not serialize the native polling capability") {
        withContext(Dispatchers.Default) {
            val validAttempt = MutableStateFlow(false)
            val opened = CompletableDeferred<String>()
            val polling = CompletableDeferred<Unit>()
            val closedPolling = CompletableDeferred<Unit>()
            val backendUrl = "https://kodex.example.com/kodex"
            val approvalUrl = "$backendUrl/auth/device?user_code=$PublicCodeFixture"
            withCloudDesktopConnectHost(
                protocolVersion = TestBusinessProtocolVersion,
                defaultBackendUrl = backendUrl,
                login = DesktopConnectLogin(
                    withPassword = { _, _, _ -> error("Unexpected password login") },
                    requestApproval = { url ->
                        assertEquals(backendUrl, url)
                        if (!validAttempt.value) {
                            DesktopBrowserApproval(PublicCodeFixture, "https://elsewhere.example/$PollCodeFixture") {
                                error("An invalid approval URL should never be polled.")
                            }
                        } else {
                            DesktopBrowserApproval(PublicCodeFixture, approvalUrl) {
                                polling.complete(Unit)
                                try {
                                    CompletableDeferred<String>().await()
                                } finally {
                                    closedPolling.complete(Unit)
                                }
                            }
                        }
                    },
                    save = { _, _ -> error("Do not save a pending approval.") },
                    openApprovalBrowser = { opened.complete(it) },
                ),
                newSecret = sequentialConnectSecrets(),
            ) { launchUrl ->
                HttpClient(ClientCIO) { followRedirects = false }.use { http ->
                    val browser = ConnectBrowser(launchUrl, http)
                    browser.launch()
                    val input = connectInput(backendUrl, "approval")
                    assertEquals(HttpStatusCode.Accepted, browser.post("start", input).status)
                    val rejected = browser.awaitStatus("failed")
                    assertFalse("elsewhere.example" in rejected.toString())
                    assertFalse(opened.isCompleted)
                    validAttempt.value = true
                    assertEquals(HttpStatusCode.Accepted, browser.post("start", input).status)
                    val approval = browser.awaitStatus("approval")
                    assertEquals(setOf("phase", "attemptId", "userCode", "verificationUri", "cancellable"), approval.keys)
                    assertEquals(true, approval["cancellable"]?.jsonPrimitive?.booleanOrNull)
                    assertFalse(PollCodeFixture in approval.toString())
                    assertEquals(PublicCodeFixture, approval["userCode"]?.jsonPrimitive?.contentOrNull)
                    assertEquals(approvalUrl, approval["verificationUri"]?.jsonPrimitive?.contentOrNull)
                    assertEquals(approvalUrl, withTimeout(5.seconds) { opened.await() })
                    withTimeout(5.seconds) { polling.await() }
                }
            }
            assertTrue(closedPolling.isCompleted, "Close the native polling operation with its window/host.")
        }
    }

    test("browser approval completes after native polling even when the external browser cannot open") {
        withContext(Dispatchers.Default) {
            val upstream = UpstreamBehavior()
            withFakeUpstreamCloudBackend(upstream) { backendUrl ->
                val approved = CompletableDeferred<String>()
                val polled = CompletableDeferred<String>()
                val saved = CompletableDeferred<Unit>()
                withCloudDesktopConnectHost(
                    protocolVersion = TestBusinessProtocolVersion,
                    defaultBackendUrl = backendUrl,
                    login = DesktopConnectLogin(
                        withPassword = { _, _, _ -> error("Unexpected password login") },
                        requestApproval = { url ->
                            assertEquals(backendUrl, url)
                            DesktopBrowserApproval(PublicCodeFixture, "$url/auth/device?user_code=$PublicCodeFixture") {
                                polled.complete(PollCodeFixture)
                                approved.await()
                            }
                        },
                        save = { url, token ->
                            assertEquals(backendUrl, url)
                            assertEquals(TokenFixture, token)
                            assertEquals("Bearer $TokenFixture", upstream.lastSessionAuthHeader.value)
                            saved.complete(Unit)
                        },
                        openApprovalBrowser = { error("System launcher unavailable.") },
                    ),
                    newSecret = sequentialConnectSecrets(),
                ) { launchUrl ->
                    HttpClient(ClientCIO) { followRedirects = false }.use { http ->
                        val browser = ConnectBrowser(launchUrl, http)
                        browser.launch()
                        assertEquals(HttpStatusCode.Accepted, browser.post("start", connectInput(backendUrl, "approval")).status)
                        assertEquals(PollCodeFixture, withTimeout(5.seconds) { polled.await() })
                        val approval = browser.awaitStatus("approval")
                        assertEquals(PublicCodeFixture, approval["userCode"]?.jsonPrimitive?.contentOrNull)
                        assertTrue("System launcher unavailable." in approval["message"]?.jsonPrimitive?.contentOrNull.orEmpty())
                        assertFalse(saved.isCompleted)
                        approved.complete(TokenFixture)
                        val handoff = assertNotNull(browser.awaitStatus("ready")["launchPath"]?.jsonPrimitive?.contentOrNull)
                        assertTrue(saved.isCompleted)
                        assertEquals(HttpStatusCode.Found, browser.followHandoff(handoff).status)
                    }
                }
            }
        }
    }

    test("canceling an in-progress sign-in stops it and allows a fresh attempt") {
        withContext(Dispatchers.Default) {
            val firstStarted = CompletableDeferred<Unit>()
            val firstCancelled = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val secondCancelled = CompletableDeferred<Unit>()
            val attempts = MutableStateFlow(0)
            withCloudDesktopConnectHost(
                protocolVersion = TestBusinessProtocolVersion,
                defaultBackendUrl = "https://kodex.example.com",
                login = DesktopConnectLogin(
                    withPassword = { _, _, _ ->
                        val attempt = attempts.value + 1
                        attempts.value = attempt
                        if (attempt == 1) firstStarted.complete(Unit) else secondStarted.complete(Unit)
                        try {
                            CompletableDeferred<String>().await()
                        } finally {
                            if (attempt == 1) firstCancelled.complete(Unit) else secondCancelled.complete(Unit)
                        }
                    },
                    requestApproval = { error("Unexpected approval") },
                    save = { _, _ -> error("A canceled login must not save credentials") },
                ),
                newSecret = sequentialConnectSecrets(),
            ) { launchUrl ->
                HttpClient(ClientCIO) { followRedirects = false }.use { http ->
                    val browser = ConnectBrowser(launchUrl, http)
                    browser.launch()
                    val input = connectInput("https://kodex.example.com", "password")
                    assertEquals(HttpStatusCode.Accepted, browser.post("start", input).status)
                    withTimeout(5.seconds) { firstStarted.await() }
                    val pending = browser.status()
                    assertEquals("working", pending["phase"]?.jsonPrimitive?.contentOrNull)
                    assertEquals(true, pending["cancellable"]?.jsonPrimitive?.booleanOrNull)
                    val firstAttemptId = assertNotNull(pending["attemptId"]?.jsonPrimitive?.contentOrNull)
                    assertEquals(HttpStatusCode.Accepted, browser.cancel(firstAttemptId).status)
                    assertEquals("cancelled", browser.awaitStatus("cancelled")["phase"]?.jsonPrimitive?.contentOrNull)
                    withTimeout(5.seconds) { firstCancelled.await() }

                    assertEquals(HttpStatusCode.Accepted, browser.post("start", input).status)
                    withTimeout(5.seconds) { secondStarted.await() }
                    val secondAttemptId = assertNotNull(browser.awaitStatus("working")["attemptId"]?.jsonPrimitive?.contentOrNull)
                    assertEquals(HttpStatusCode.Accepted, browser.cancel(secondAttemptId).status)
                    browser.awaitStatus("cancelled")
                    withTimeout(5.seconds) { secondCancelled.await() }
                    assertEquals(2, attempts.value)
                }
            }
        }
    }
}
