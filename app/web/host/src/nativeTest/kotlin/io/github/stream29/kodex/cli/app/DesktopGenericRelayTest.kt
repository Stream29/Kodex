package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessMaxUrlBytes
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.rpc.contract.http.BusinessRoutes
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.install
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.request.receiveText
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post as postRoute
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal suspend fun <T> withDesktopTestBackend(
    routes: Route.() -> Unit,
    recordRequest: ((String) -> Unit)? = null,
    block: suspend (String) -> T,
): T {
    val upstream = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
        if (recordRequest != null) {
            intercept(ApplicationCallPipeline.Plugins) { recordRequest(context.request.uri) }
        }
        routing {
            get("/api/v1/auth/session") {
                check(call.request.headers[HttpHeaders.Authorization] == "Bearer fixture-token")
                call.respondText(
                    """{"authenticated":true,"business_protocol":"$TestBusinessProtocolVersion"}""", ContentType.Application.Json,
                )
            }
            routes()
        }
    }
    upstream.startSuspend()
    return try {
        block("http://127.0.0.1:${upstream.engine.resolvedConnectors().single().port}")
    } finally {
        withContext(NonCancellable) { upstream.stopSuspend() }
    }
}

internal suspend fun launchDesktopTestSession(browser: HttpClient, launch: String): String {
    val response = browser.get(launch)
    assertEquals(HttpStatusCode.Found, response.status)
    return assertNotNull(response.headers[HttpHeaders.SetCookie]).substringBefore(';')
}

private const val FuturePath = "/api/future-probe"
private const val FutureEvent = "event: future\ndata: {\"ready\":true}\n\n"
private const val RelayRequestId = "12345678-1234-4321-8123-123456789abc"

val desktopGenericRelayTest by testSuite {
    test("same-origin browser can relay 0.15 controls but never forwards CLI paths") {
        withContext(Dispatchers.Default) {
            val upstreamRequests = MutableStateFlow<List<String>>(emptyList())
            val controlPath = "/api/agents/37/turn/resume"
            val controlBody = """{"commandId":"resume-37","targetEpoch":null}"""
            val receipt = """{"commandId":"resume-37"}"""
            withDesktopTestBackend(
                routes = {
                    postRoute(controlPath) {
                        check(call.request.headers[HttpHeaders.Authorization] == "Bearer fixture-token")
                        check(call.request.headers[BusinessProtocolHeader] == TestBusinessProtocolVersion)
                        check(call.receiveText() == controlBody)
                        call.respondText(receipt, ContentType.Application.Json, HttpStatusCode.Accepted)
                    }
                },
                recordRequest = { uri -> upstreamRequests.update { it + uri } },
            ) { backend ->
                HttpClient(ClientCIO) { followRedirects = false }.use { browser ->
                    withCloudDesktopFrontendHost(TestBusinessProtocolVersion, backend, "fixture-token", "fixture", ::newDesktopSecret) { launch ->
                        val origin = launch.substringBefore(DesktopRelayLaunchRoute)
                        val cookie = launchDesktopTestSession(browser, launch)
                        fun HttpRequestBuilder.admit() {
                            header(HttpHeaders.Cookie, cookie)
                            header(HttpHeaders.Origin, origin)
                        }
                        fun HttpRequestBuilder.control(protocol: String) {
                            header(BusinessProtocolHeader, protocol)
                            contentType(ContentType.Application.Json)
                            setBody(controlBody)
                        }
                        val beforeControl = upstreamRequests.value
                        assertTrue("/api/v1/auth/session" in beforeControl)
                        val accepted = browser.post(origin + controlPath) { admit(); control(TestBusinessProtocolVersion) }
                        assertEquals(HttpStatusCode.Accepted, accepted.status)
                        assertEquals(ContentType.Application.Json, accepted.contentType()?.withoutParameters())
                        assertEquals(receipt, accepted.bodyAsText())
                        val afterControl = beforeControl + controlPath
                        assertEquals(afterControl, upstreamRequests.value)

                        val obsolete = browser.post(origin + controlPath) { admit(); control("0.14.0") }
                        assertEquals(HttpStatusCode.Forbidden, obsolete.status)
                        assertEquals(afterControl, upstreamRequests.value, "0.14.0 POST reached upstream")

                        val cliTargets = listOf(
                            "/api/cli", "/api/cli/download", "/api/CLI", "/api/ClI/download", "/API/cli/download",
                            "/api/%63li", "/api/c%6Ci/download", "/api/cli%2fdownload", "/%61pi/cli",
                            "/cli", "/cli/download", "/CLI", "/%63li/download",
                        )
                        for (target in cliTargets) {
                            for (verb in listOf(HttpMethod.Get, HttpMethod.Post)) {
                                val response = browser.request(origin + target) {
                                    method = verb
                                    admit()
                                    if (verb == HttpMethod.Post) control(TestBusinessProtocolVersion)
                                }
                                assertTrue(
                                    response.status == HttpStatusCode.Forbidden || response.status == HttpStatusCode.NotFound,
                                    "$verb $target returned ${response.status}",
                                )
                                assertEquals(afterControl, upstreamRequests.value, "$verb $target reached upstream")
                            }
                        }
                    }
                }
            }
        }
    }

    test("unregistered JSON and SSE paths and existing bodyless commands pass through one relay") {
        withContext(Dispatchers.Default) {
            assertFalse(BusinessRoutes.all.any { it.pathTemplate == FuturePath })
            val visits = MutableStateFlow(0)
            val reservedVisits = MutableStateFlow(0)
            val nonces = MutableStateFlow<List<String?>>(emptyList())
            val subscriptionFrames = listOf(
                "event: snapshot\ndata: {\"revision\":1}\n\n",
                "event: snapshot\ndata: {\"revision\":2}\n\n",
            )
            withDesktopTestBackend({
                route(FuturePath) {
                    get {
                        visits.value++
                        check(call.request.headers[HttpHeaders.Authorization] == "Bearer fixture-token")
                        check(call.request.headers[HttpHeaders.AcceptEncoding] == "identity")
                        check(call.request.headers[HttpHeaders.Origin] == null)
                        check(call.request.headers[HttpHeaders.Cookie] == null)
                        check(call.request.headers[HttpHeaders.XRequestId] == null)
                        nonces.value += call.request.headers[BusinessCommandNonceHeader]
                        when (call.request.queryParameters["mode"]) {
                            "sse" -> call.respondText(FutureEvent, ContentType.Text.EventStream)
                            "encoding" -> {
                                call.response.header(HttpHeaders.ContentEncoding, "gzip")
                                call.respondBytes(GzipScript, ContentType.Application.Json)
                            }
                            "error" -> call.respondText("""{"error":"retry later"}""", ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
                            "unknown" -> call.respondText("plain response")
                            else -> {
                                check(call.request.queryParameters.getAll("filter") == listOf("a b", "c"))
                                call.response.header(HttpHeaders.XRequestId, "not-a-uuid")
                                call.respondText("""{"future":true}""", ContentType.Application.Json)
                            }
                        }
                    }
                    postRoute {
                        visits.value++
                        check(call.request.headers[BusinessProtocolHeader] == TestBusinessProtocolVersion)
                        check(call.receiveText() == """{"future":true}""")
                        if (call.request.headers[HttpHeaders.Accept] == "text/event-stream") {
                            call.respondText(FutureEvent, ContentType.Text.EventStream)
                        } else {
                            call.respondText("""{"forwarded":true}""", ContentType.Application.Json)
                        }
                    }
                }
                postRoute("/api/sessions/{rootAgentId}/archive") {
                    check(call.request.headers[HttpHeaders.ContentType] == null)
                    check(call.receiveText().isEmpty())
                    call.respond(HttpStatusCode.NoContent)
                }
                postRoute("/api/subscriptions/streams") {
                    check(call.receiveText() == """{"subscriptions":[]}""")
                    call.respondBytesWriter(ContentType.Text.EventStream) {
                        for (frame in subscriptionFrames) {
                            writeStringUtf8(frame)
                            flush()
                        }
                    }
                }
                route("/api/v1/{reserved...}") {
                    handle { reservedVisits.value++; call.respond(HttpStatusCode.InternalServerError) }
                }
            }) { backend ->
                HttpClient(ClientCIO) { followRedirects = false }.use { browser ->
                    withCloudDesktopFrontendHost(TestBusinessProtocolVersion, backend, "fixture-token", "fixture", ::newDesktopSecret) { launch ->
                        val origin = launch.substringBefore(DesktopRelayLaunchRoute)
                        val cookie = launchDesktopTestSession(browser, launch)
                        val future = origin + FuturePath
                        fun HttpRequestBuilder.admit() {
                            header(HttpHeaders.Cookie, cookie)
                            header(HttpHeaders.Origin, origin)
                        }
                        fun HttpRequestBuilder.json(body: String = """{"future":true}""") {
                            admit()
                            header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                        suspend fun assertLocal(status: HttpStatusCode, response: HttpResponse) {
                            assertEquals(status, response.status)
                            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
                        }
                        assertLocal(HttpStatusCode.Forbidden, browser.get(future) { header(HttpHeaders.Cookie, cookie) })
                        assertLocal(HttpStatusCode.Forbidden, browser.get(future) { admit(); header("Sec-Fetch-Site", "cross-site") })
                        assertLocal(HttpStatusCode.MethodNotAllowed, browser.request(future) { method = HttpMethod.Put; admit() })
                        for (path in listOf("/api", "/api/v1", "/api/v1/unknown", "/api/v1/auth/passkey")) {
                            assertLocal(HttpStatusCode.NotFound, browser.get(origin + path) { admit() })
                            assertLocal(HttpStatusCode.NotFound, browser.post(origin + path) { json() })
                        }
                        assertLocal(HttpStatusCode.NotFound, browser.post("$origin/api/v1/auth/session") { json() })
                        for (path in listOf("/api/v1/auth/login", "/api/v1/auth/logout")) {
                            assertLocal(HttpStatusCode.Forbidden, browser.post(origin + path) { json() })
                        }
                        assertEquals(0, reservedVisits.value)
                        val invalidTargets = listOf("/api/future%2fprobe", "/api/%2Ef/future-probe",
                            "/api/future%5Cprobe", "/api//future-probe", "/api/future-probe/", "$FuturePath?bad",
                            "$FuturePath?x=%00")
                        for (target in invalidTargets) {
                            val rejection = browser.get(origin + target) { admit() }
                            assertTrue(rejection.status.value in 400..499, "$target: ${rejection.status}")
                        }
                        val oversized = browser.get("$future?x=${"a".repeat(BusinessMaxUrlBytes)}") { admit() }
                        // CIO can reject a request line over its parser limit before routing.
                        assertTrue(oversized.status in listOf(HttpStatusCode.PayloadTooLarge, HttpStatusCode.BadRequest))
                        val getWithBody = browser.get(future) { admit(); setBody("unexpected") }
                        assertLocal(HttpStatusCode.BadRequest, getWithBody)
                        assertTrue("cannot carry a request body" in getWithBody.bodyAsText())
                        assertLocal(HttpStatusCode.UnsupportedMediaType, browser.post(future) {
                            json(); header(HttpHeaders.ContentEncoding, "gzip")
                        })
                        assertLocal(HttpStatusCode.UnsupportedMediaType, browser.post(future) {
                            admit(); header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                            contentType(ContentType.Text.Plain); setBody("unexpected")
                        })
                        assertLocal(HttpStatusCode.Forbidden, browser.post(future) {
                            admit(); header(BusinessProtocolHeader, "different")
                        })
                        assertLocal(HttpStatusCode.Forbidden, browser.post(future) {
                            json(); header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                        })
                        for (nonce in listOf("", "one,two")) {
                            assertLocal(HttpStatusCode.BadRequest, browser.get(future) {
                                admit(); header(BusinessCommandNonceHeader, nonce)
                            })
                        }
                        assertLocal(HttpStatusCode.BadRequest, browser.get(future) {
                            admit(); header(BusinessCommandNonceHeader, "one"); header(BusinessCommandNonceHeader, "two")
                        })
                        assertEquals(0, visits.value)

                        val read = browser.get("$future?filter=a%20b&filter=c") {
                            admit()
                            header(BusinessCommandNonceHeader, "future-get-once")
                            header(HttpHeaders.XRequestId, "not-a-uuid")
                        }
                        assertLocal(HttpStatusCode.OK, read)
                        assertEquals("""{"future":true}""", read.bodyAsText())
                        assertNull(read.headers[HttpHeaders.XRequestId])
                        assertEquals(listOf("future-get-once"), nonces.value)
                        val write = browser.post(future) { json() }
                        assertLocal(HttpStatusCode.OK, write)
                        assertEquals("""{"forwarded":true}""", write.bodyAsText())
                        assertLocal(HttpStatusCode.NoContent, browser.post("$origin/api/sessions/37/archive") {
                            admit()
                            header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                        })
                        val realPostSse = browser.post("$origin/api/subscriptions/streams") {
                            json("""{"subscriptions":[]}""")
                            header(HttpHeaders.Accept, "text/event-stream")
                        }
                        assertLocal(HttpStatusCode.OK, realPostSse)
                        assertEquals(ContentType.Text.EventStream, realPostSse.contentType()?.withoutParameters())
                        assertEquals(subscriptionFrames.joinToString(""), realPostSse.bodyAsText())
                        for (stream in listOf(
                            browser.get("$future?mode=sse") { admit(); header(HttpHeaders.Accept, "text/event-stream") },
                            browser.post(future) { json(); header(HttpHeaders.Accept, "text/event-stream") },
                        )) {
                            assertLocal(HttpStatusCode.OK, stream)
                            assertEquals(ContentType.Text.EventStream, stream.contentType()?.withoutParameters())
                            assertEquals(FutureEvent, stream.bodyAsText())
                        }
                        val wrongType = browser.get("$future?mode=sse") { admit() }
                        assertLocal(HttpStatusCode.BadGateway, wrongType)
                        assertTrue("text/event-stream" in wrongType.bodyAsText())
                        val wrongEncoding = browser.get("$future?mode=encoding") { admit() }
                        assertLocal(HttpStatusCode.BadGateway, wrongEncoding)
                        assertTrue("Content-Encoding" in wrongEncoding.bodyAsText())
                        assertLocal(HttpStatusCode.BadGateway, browser.get("$future?mode=unknown") { admit() })
                        val error = browser.get("$future?mode=error") { admit() }
                        assertLocal(HttpStatusCode.ServiceUnavailable, error)
                        assertEquals("""{"error":"retry later"}""", error.bodyAsText())
                    }
                }
            }
        }
    }

    test("relay preserves bounded error details and never appends an event to a partial SSE frame") {
        withContext(Dispatchers.Default) {
            val partial = "event: snapshot\ndata: {"
            withDesktopTestBackend({
                get(FuturePath) {
                    call.response.header(HttpHeaders.XRequestId, RelayRequestId)
                    when (call.request.queryParameters["mode"]) {
                        "partial" -> call.respondText(partial, ContentType.Text.EventStream)
                        "large" -> call.respondText("x".repeat(16 * 1024 + 1), ContentType.Application.Json,
                            HttpStatusCode.ServiceUnavailable)
                        "invalid" -> call.respondText("""{"password":"private-malformed-password""", ContentType.Application.Json,
                            HttpStatusCode.ServiceUnavailable)
                        else -> {
                            call.response.header(HttpHeaders.SetCookie, "session=private-upstream-cookie")
                            call.respondText(
                                """{"details":{"message":"Bearer fixture-token denied by policy","api_key":"private-api-key"},"requestId":"$RelayRequestId"}""",
                                ContentType.Application.Json, HttpStatusCode.Forbidden,
                            )
                        }
                    }
                }
            }) { backend ->
                HttpClient(ClientCIO) { followRedirects = false }.use { browser ->
                    withCloudDesktopFrontendHost(TestBusinessProtocolVersion, backend, "fixture-token", "fixture", ::newDesktopSecret) { launch ->
                        val origin = launch.substringBefore(DesktopRelayLaunchRoute)
                        val cookie = launchDesktopTestSession(browser, launch)
                        suspend fun get(mode: String, sse: Boolean = false) = browser.get("$origin$FuturePath?mode=$mode") {
                            header(HttpHeaders.Cookie, cookie)
                            header(HttpHeaders.Origin, origin)
                            if (sse) header(HttpHeaders.Accept, "text/event-stream")
                        }
                        val forbidden = get("forbidden")
                        assertEquals(HttpStatusCode.Forbidden, forbidden.status)
                        assertEquals(RelayRequestId, forbidden.headers[HttpHeaders.XRequestId])
                        assertNull(forbidden.headers[HttpHeaders.SetCookie])
                        val diagnostic = forbidden.bodyAsText()
                        assertTrue("denied by policy" in diagnostic && RelayRequestId in diagnostic)
                        assertFalse("fixture-token" in diagnostic || "private-api-key" in diagnostic)
                        val invalid = get("invalid")
                        assertEquals(HttpStatusCode.ServiceUnavailable, invalid.status)
                        val invalidDiagnostic = invalid.bodyAsText()
                        assertTrue("JsonDecodingException" in invalidDiagnostic && RelayRequestId in invalidDiagnostic)
                        assertFalse("private-malformed-password" in invalidDiagnostic)
                        val large = get("large")
                        assertEquals(HttpStatusCode.ServiceUnavailable, large.status)
                        assertTrue("exceeds 16384 bytes" in large.bodyAsText())
                        val interrupted = get("partial", sse = true)
                        assertEquals(HttpStatusCode.OK, interrupted.status)
                        assertEquals(partial, interrupted.bodyAsText())
                    }
                }
            }
        }
    }

    test("disconnecting the browser cancels the still-open upstream SSE call") {
        withContext(Dispatchers.Default) {
            val stopped = CompletableDeferred<Unit>()
            withDesktopTestBackend({
                route(FuturePath) {
                    install(HttpRequestLifecycle) { cancelCallOnClose = true }
                    get {
                        call.respondBytesWriter(ContentType.Text.EventStream) {
                            try {
                                writeStringUtf8(FutureEvent)
                                flush()
                                awaitCancellation()
                            } finally {
                                stopped.complete(Unit)
                            }
                        }
                    }
                }
            }) { backend ->
                HttpClient(ClientCIO) { followRedirects = false }.use { browser ->
                    withCloudDesktopFrontendHost(TestBusinessProtocolVersion, backend, "fixture-token", "fixture", ::newDesktopSecret) { launch ->
                        val origin = launch.substringBefore(DesktopRelayLaunchRoute)
                        val cookie = launchDesktopTestSession(browser, launch)
                        withTimeout(10.seconds) {
                            browser.prepareGet(origin + FuturePath) {
                                header(HttpHeaders.Origin, origin)
                                header(HttpHeaders.Cookie, cookie)
                                header(HttpHeaders.Accept, "text/event-stream")
                            }.execute { response ->
                                assertEquals(HttpStatusCode.OK, response.status)
                                val body = response.bodyAsChannel()
                                assertEquals("event: future", body.readLineStrict())
                                assertFalse(stopped.isCompleted)
                                body.cancel()
                            }
                            stopped.await()
                        }
                        assertTrue(stopped.isCompleted)
                    }
                }
            }
        }
    }
}
