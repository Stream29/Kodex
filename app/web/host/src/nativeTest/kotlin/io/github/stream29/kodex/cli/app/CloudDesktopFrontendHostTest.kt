package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.Source
import kotlinx.io.writeString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private fun textSource(content: String): Source = Buffer().apply { writeString(content) }

private fun openFixtureResource(path: String): Source? = when (path) {
    "index.html" -> textSource("<!doctype html><html><body>Kodex Desktop</body></html>")
    "app.js" -> textSource("console.log('kodex');")
    else -> null
}

private fun parseJsonObject(text: String): JsonObject =
    Json.parseToJsonElement(text) as JsonObject

private fun extractSessionCookie(setCookieHeader: String?): String {
    assertNotNull(setCookieHeader, "Expected Set-Cookie header")
    assertTrue("HttpOnly" in setCookieHeader, "Cookie must be HttpOnly: $setCookieHeader")
    assertTrue("SameSite=Strict" in setCookieHeader, "Cookie must be SameSite=Strict: $setCookieHeader")
    return setCookieHeader.substringBefore(';')
}

private data class UpstreamBehavior(
    val sessionStatus: MutableStateFlow<HttpStatusCode> = MutableStateFlow(HttpStatusCode.OK),
    val sessionProtocol: MutableStateFlow<String> = MutableStateFlow(BackendBusinessProtocol),
    val sessionAuthenticated: MutableStateFlow<Boolean> = MutableStateFlow(true),
    val sessionWorkingDirectory: MutableStateFlow<String> = MutableStateFlow("/srv/kodex/workspace"),
    val wsRejectStatus: MutableStateFlow<HttpStatusCode?> = MutableStateFlow(null),
    val lastSessionAuthHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val lastSessionCookieHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val lastSessionOriginHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val lastWsAuthHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val lastWsProtocolHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val lastWsCookieHeader: MutableStateFlow<String?> = MutableStateFlow(null),
    val upstreamCloseObserved: CompletableDeferred<CloseReason?> = CompletableDeferred(),
)

private suspend fun <R> withFakeUpstreamCloudBackend(
    behavior: UpstreamBehavior = UpstreamBehavior(),
    block: suspend (baseUrl: String) -> R,
): R {
    val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
        install(ServerWebSockets) {
            maxFrameSize = 16L * 1024L * 1024L
        }
        intercept(ApplicationCallPipeline.Plugins) {
            if (call.request.path() == "/rpc/v1") {
                val reject = behavior.wsRejectStatus.value
                if (reject != null) {
                    call.respondText(
                        buildJsonObject { put("error", "WS rejected ${reject.value}") }.toString(),
                        ContentType.Application.Json,
                        reject,
                    )
                    finish()
                    return@intercept
                }
            }
        }
        routing {
            get("/api/v1/auth/session") {
                behavior.lastSessionAuthHeader.value = call.request.headers[HttpHeaders.Authorization]
                behavior.lastSessionCookieHeader.value = call.request.headers[HttpHeaders.Cookie]
                behavior.lastSessionOriginHeader.value = call.request.headers[HttpHeaders.Origin]
                call.response.header(HttpHeaders.SetCookie, "upstream_leak=should_not_reflect; HttpOnly")
                val status = behavior.sessionStatus.value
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
                        put("working_directory", behavior.sessionWorkingDirectory.value)
                        put("backend_instance_id", "backend-inst-real-42")
                    }.toString(),
                    ContentType.Application.Json,
                    HttpStatusCode.OK,
                )
            }
            webSocket("/rpc/v1") {
                behavior.lastWsAuthHeader.value = call.request.headers[HttpHeaders.Authorization]
                behavior.lastWsProtocolHeader.value = call.request.headers["X-Kodex-Protocol"]
                behavior.lastWsCookieHeader.value = call.request.headers[HttpHeaders.Cookie]
                try {
                    for (frame in incoming) {
                        when (frame) {
                            is Frame.Text -> {
                                val text = frame.readText()
                                if (text == "CLOSE_FROM_UPSTREAM") {
                                    close(CloseReason(CloseReason.Codes.NORMAL, "upstream-bye"))
                                    return@webSocket
                                }
                                send(Frame.Text("echo:$text"))
                            }
                            is Frame.Binary -> {
                                val bytes = frame.readBytes()
                                send(Frame.Binary(true, bytes.reversedArray()))
                            }
                            else -> Unit
                        }
                    }
                } finally {
                    behavior.upstreamCloseObserved.complete(closeReason.await())
                }
            }
        }
    }
    server.startSuspend()
    val port = server.engine.resolvedConnectors().single().port
    return try {
        block("http://127.0.0.1:$port")
    } finally {
        withContext(NonCancellable) { server.stopSuspend() }
    }
}

val cloudDesktopFrontendHostTest by testSuite {
    test("loopback security, session proxy, raw WS relay, concurrent probes, and close propagation") {
        withContext(Dispatchers.Default) {
        val behavior = UpstreamBehavior()
        withFakeUpstreamCloudBackend(behavior) { upstreamUrl ->
            var secretCount = 0
            withCloudDesktopFrontendHost(
                backendUrl = upstreamUrl,
                token = "host-bearer-secret-token",
                backendLabel = "cloud.example.com",
                openResource = ::openFixtureResource,
                newSecret = {
                    secretCount++
                    if (secretCount == 1) "a".repeat(64) else "b".repeat(64)
                },
            ) { launchUrl ->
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
                    // preserves real backend_instance_id & working_directory, and never forwards browser cookie/origin or reflects Set-Cookie.
                    val session = http.get("$origin/api/v1/auth/session") {
                        header(HttpHeaders.Cookie, cookie)
                        header(HttpHeaders.Origin, origin)
                    }
                    assertEquals(HttpStatusCode.OK, session.status)
                    assertNull(session.headers[HttpHeaders.SetCookie], "Must not reflect upstream Set-Cookie")
                    val sessionJson = parseJsonObject(session.bodyAsText())
                    assertEquals(true, sessionJson["authenticated"]?.jsonPrimitive?.booleanOrNull)
                    assertEquals(BackendBusinessProtocol, sessionJson["business_protocol"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("/srv/kodex/workspace", sessionJson["working_directory"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("backend-inst-real-42", sessionJson["backend_instance_id"]?.jsonPrimitive?.contentOrNull)
                    assertEquals("cloud.example.com", sessionJson["token_label"]?.jsonPrimitive?.contentOrNull)
                    assertEquals(true, sessionJson["hostManagedAuth"]?.jsonPrimitive?.booleanOrNull)
                    assertEquals("Bearer host-bearer-secret-token", behavior.lastSessionAuthHeader.value)
                    assertNull(behavior.lastSessionCookieHeader.value)
                    assertNull(behavior.lastSessionOriginHeader.value)

                    // /rpc/v1 rejects cross-origin, missing origin, missing cookie, missing/wrong/duplicate protocol.
                    assertEquals(
                        HttpStatusCode.Forbidden,
                        http.get("$origin/rpc/v1?protocol=$BackendBusinessProtocol") {
                            header(HttpHeaders.Cookie, cookie)
                            header(HttpHeaders.Origin, "https://evil.example")
                        }.status,
                    )
                    assertEquals(
                        HttpStatusCode.Forbidden,
                        http.get("$origin/rpc/v1?protocol=$BackendBusinessProtocol") {
                            header(HttpHeaders.Cookie, cookie)
                        }.status,
                    )
                    assertEquals(
                        HttpStatusCode.Unauthorized,
                        http.get("$origin/rpc/v1?protocol=$BackendBusinessProtocol") {
                            header(HttpHeaders.Origin, origin)
                        }.status,
                    )
                    assertEquals(
                        HttpStatusCode.UpgradeRequired,
                        http.get("$origin/rpc/v1") {
                            header(HttpHeaders.Cookie, cookie)
                            header(HttpHeaders.Origin, origin)
                        }.status,
                    )
                    assertEquals(
                        HttpStatusCode.UpgradeRequired,
                        http.get("$origin/rpc/v1?protocol=0.0.1") {
                            header(HttpHeaders.Cookie, cookie)
                            header(HttpHeaders.Origin, origin)
                        }.status,
                    )
                    assertEquals(
                        HttpStatusCode.UpgradeRequired,
                        http.get("$origin/rpc/v1?protocol=$BackendBusinessProtocol&protocol=$BackendBusinessProtocol") {
                            header(HttpHeaders.Cookie, cookie)
                            header(HttpHeaders.Origin, origin)
                        }.status,
                    )

                    // Embedded asset serving + path traversal rejection.
                    val index = http.get("$origin/") { header(HttpHeaders.Cookie, cookie) }
                    assertEquals(HttpStatusCode.OK, index.status)
                    assertTrue("Kodex Desktop" in index.bodyAsText())
                    assertEquals(HttpStatusCode.NotFound, http.get("$origin/../secret.txt").status)

                    // Real 1:1 raw WebSocket frame relay (Text + Binary) + concurrent HTTP session probe.
                    val ws = http.webSocketSession("ws://127.0.0.1:$port/rpc/v1?protocol=$BackendBusinessProtocol") {
                        header(HttpHeaders.Cookie, cookie)
                        header(HttpHeaders.Origin, origin)
                    }
                    ws.send(Frame.Text("hello-relay"))
                    val textReply = withTimeout(5.seconds) { ws.incoming.receive() as Frame.Text }
                    assertEquals("echo:hello-relay", textReply.readText())

                    ws.send(Frame.Binary(true, byteArrayOf(1, 2, 3, 4)))
                    val binaryReply = withTimeout(5.seconds) { ws.incoming.receive() as Frame.Binary }
                    assertContentEquals(byteArrayOf(4, 3, 2, 1), binaryReply.readBytes())

                    assertEquals("Bearer host-bearer-secret-token", behavior.lastWsAuthHeader.value)
                    assertEquals(BackendBusinessProtocol, behavior.lastWsProtocolHeader.value)
                    assertNull(behavior.lastWsCookieHeader.value)

                    // Concurrent HTTP session probe while WS is active.
                    val concurrentProbe = http.get("$origin/api/v1/auth/session") {
                        header(HttpHeaders.Cookie, cookie)
                    }
                    assertEquals(HttpStatusCode.OK, concurrentProbe.status)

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
                    val forbiddenReply = http.get("$origin/api/v1/auth/session") {
                        header(HttpHeaders.Cookie, cookie)
                    }
                    assertEquals(HttpStatusCode.Forbidden, forbiddenReply.status)
                    assertEquals(true, parseJsonObject(forbiddenReply.bodyAsText())["hostManagedAuth"]?.jsonPrimitive?.booleanOrNull)
                    behavior.sessionStatus.value = HttpStatusCode.OK

                    // Close propagation from local -> upstream.
                    ws.close(CloseReason(CloseReason.Codes.NORMAL, "local-done"))
                    val observed = withTimeout(5.seconds) { behavior.upstreamCloseObserved.await() }
                    assertNotNull(observed)

                    // Upstream WS 403 rejection closes local socket and reflects into next /api/v1/auth/session probe.
                    behavior.wsRejectStatus.value = HttpStatusCode.Forbidden
                    val rejectedWs = http.webSocketSession("ws://127.0.0.1:$port/rpc/v1?protocol=$BackendBusinessProtocol") {
                        header(HttpHeaders.Cookie, cookie)
                        header(HttpHeaders.Origin, origin)
                    }
                    val rejectedClose = withTimeout(5.seconds) { rejectedWs.closeReason.await() }
                    assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, rejectedClose?.code)
                    val reflectedSession = http.get("$origin/api/v1/auth/session") {
                        header(HttpHeaders.Cookie, cookie)
                    }
                    assertEquals(HttpStatusCode.Forbidden, reflectedSession.status)
                    assertEquals(true, parseJsonObject(reflectedSession.bodyAsText())["hostManagedAuth"]?.jsonPrimitive?.booleanOrNull)
                    behavior.wsRejectStatus.value = null
                } finally {
                    http.close()
                }
            }
        }
        }
    }

    test("startup preflight rejects unauthenticated, wrong protocol, and blank working_directory before launching") {
        withContext(Dispatchers.Default) {
        val behavior = UpstreamBehavior(
            sessionProtocol = MutableStateFlow("0.0.1"),
        )
        withFakeUpstreamCloudBackend(behavior) { upstreamUrl ->
            var launched = false
            var seq = 0
            fun nextSecret(): String {
                seq++
                return seq.toString(16).padStart(64, '0')
            }
            assertFailsWith<IllegalStateException> {
                withCloudDesktopFrontendHost(
                    backendUrl = upstreamUrl,
                    token = "host-token",
                    backendLabel = "cloud.example.com",
                    openResource = ::openFixtureResource,
                    newSecret = ::nextSecret,
                ) {
                    launched = true
                }
            }
            assertFalse(launched)

            behavior.sessionProtocol.value = BackendBusinessProtocol
            behavior.sessionWorkingDirectory.value = "   "
            assertFailsWith<IllegalStateException> {
                withCloudDesktopFrontendHost(
                    backendUrl = upstreamUrl,
                    token = "host-token",
                    backendLabel = "cloud.example.com",
                    openResource = ::openFixtureResource,
                    newSecret = ::nextSecret,
                ) {
                    launched = true
                }
            }
            assertFalse(launched)

            behavior.sessionWorkingDirectory.value = "/valid"
            behavior.sessionStatus.value = HttpStatusCode.Unauthorized
            assertFailsWith<IllegalStateException> {
                withCloudDesktopFrontendHost(
                    backendUrl = upstreamUrl,
                    token = "host-token",
                    backendLabel = "cloud.example.com",
                    openResource = ::openFixtureResource,
                    newSecret = ::nextSecret,
                ) {
                    launched = true
                }
            }
            assertFalse(launched)
        }
        }
    }
}
