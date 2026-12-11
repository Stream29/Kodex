package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.ClientLocalStoreLocation
import io.github.stream29.kodex.utils.localstorage.LocalStorageCapacityException
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import io.github.stream29.kodex.utils.localstorage.inMemoryClientLocalStore
import io.github.stream29.kodex.utils.localstorage.openClientLocalStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.call
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

val desktopLocalStateTest by testSuite {
    test("reports invalid input, capacity and store outage without echoing credentials") {
        withDesktopTestBackend({}) { endpoint ->
            inMemoryClientLocalStore().use { memory ->
                val store = object : ClientLocalStore by memory {
                    override suspend fun put(scope: LocalStorageScope, namespace: String, key: String, value: String) {
                        throw LocalStorageCapacityException()
                    }

                    override suspend fun getNamespace(scope: LocalStorageScope, namespace: String): Map<String, String> {
                        throw IllegalStateException("SQLite read unavailable", IllegalArgumentException("disk locked for fixture-token"))
                    }
                }
                HttpClient(CIO) { followRedirects = false }.use { browser ->
                    withCloudDesktopFrontendHost(endpoint, "fixture-token", "fixture", ::newDesktopSecret, store) { launch ->
                        val origin = launch.substringBefore(DesktopRelayLaunchRoute)
                        val cookie = launchDesktopTestSession(browser, launch)
                        val address = "$DesktopLocalStatePath/device/ui"
                        val invalid = browser.localState(origin, "$address/key", cookie, HttpMethod.Put,
                            """{"value":"private-invalid-value""")
                        assertEquals(HttpStatusCode.BadRequest, invalid.status)
                        val invalidBody = invalid.bodyAsText()
                        assertTrue("JsonDecodingException" in invalidBody)
                        assertFalse("private-invalid-value" in invalidBody)
                        val conflict = browser.localState(origin, "$address/key", cookie, HttpMethod.Put, """{"value":"value"}""")
                        assertEquals(HttpStatusCode.Conflict, conflict.status)
                        assertTrue("namespace capacity exceeded" in conflict.bodyAsText())
                        val unavailable = browser.localState(origin, address, cookie)
                        assertEquals(HttpStatusCode.ServiceUnavailable, unavailable.status)
                        val diagnostic = unavailable.bodyAsText()
                        assertTrue("SQLite read unavailable" in diagnostic && "disk locked" in diagnostic)
                        assertFalse("fixture-token" in diagnostic)
                    }
                }
            }
        }
    }

    test("local state persists across host ports and never reaches the upstream") {
        val upstreamHits = MutableStateFlow(0)
        val upstream = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                get("/api/v1/auth/session") {
                    call.respondText(
                        """{"authenticated":true,"business_protocol":"$BackendBusinessProtocol"}""",
                        ContentType.Application.Json,
                    )
                }
                route("/{other...}") { handle { upstreamHits.update { it + 1 }; call.respondText("unexpected") } }
            }
        }
        val fs = SystemFileSystem
        val root = Path(SystemTemporaryDirectory, "kodex-local-state-host-${Uuid.random()}")
        fs.createDirectories(root)
        val location = ClientLocalStoreLocation.File(Path(root, "client-state.db").toString())
        try {
            upstream.startSuspend()
            val endpoint = "http://127.0.0.1:${upstream.engine.resolvedConnectors().single().port}"
            HttpClient(CIO) { followRedirects = false }.use { http ->
                suspend fun openHost(action: suspend (String, String) -> Unit): String {
                    return openClientLocalStore(location).use { store ->
                        withCloudDesktopFrontendHost(endpoint, "test-token", "test", ::newDesktopSecret, store) { launch ->
                            val base = launch.substring(0, launch.indexOf('/', startIndex = "http://".length))
                            val cookie = assertNotNull(http.get(launch).headers[HttpHeaders.SetCookie]).substringBefore(';')
                            action(base, cookie)
                            base
                        }
                    }
                }
                val state = "/api/v1/local-state"
                val device = "$state/device/ui"
                val backend = "$state/backend/ui"
                suspend fun read(base: String, cookie: String, path: String) = http.localState(base, path, cookie)
                val first = openHost { base, cookie ->
                    assertEquals(HttpStatusCode.NoContent, http.localState(base, "$device/k", cookie, HttpMethod.Put, """{"value":"on-device"}""").status)
                    assertEquals(HttpStatusCode.NoContent, http.localState(base, "$backend/k", cookie, HttpMethod.Put, """{"value":"for-backend"}""").status)
                    assertEquals(HttpStatusCode.Unauthorized, http.localState(base, device, null).status)
                    assertEquals(HttpStatusCode.Forbidden, http.localState(base, device, cookie, host = "unknown.test").status)
                    assertEquals(HttpStatusCode.Forbidden, http.localState(base, device, cookie, origin = "https://unknown.test").status)
                    assertEquals(HttpStatusCode.Forbidden, http.localState(base, "$device/k", cookie, HttpMethod.Delete, origin = null).status)
                    assertEquals(HttpStatusCode.Forbidden, http.localState(base, device, cookie, fetchSite = "cross-site").status)
                    assertEquals(HttpStatusCode.Forbidden, read(base, cookie, "$state/device/desktop.window").status)
                    assertTrue(read(base, cookie, "$device/%2e%2e/k").status.value in 400..499)
                    assertTrue(read(base, cookie, "/api/v1/local%2Dstate/device/ui").status.value in 400..499)
                    assertEquals(HttpStatusCode.BadRequest, read(base, cookie, "$backend?backendKey=other").status)
                }
                val second = openHost { base, cookie ->
                    assertEquals("""{"entries":{"k":"on-device"}}""", read(base, cookie, device).bodyAsText())
                    assertEquals("""{"entries":{"k":"for-backend"}}""", read(base, cookie, backend).bodyAsText())
                    assertEquals(HttpStatusCode.NoContent, http.localState(base, "$backend/k", cookie, HttpMethod.Delete).status)
                    assertEquals("""{"entries":{}}""", read(base, cookie, backend).bodyAsText())
                }
                assertNotEquals(first, second)
            }
            assertEquals(0, upstreamHits.value)
        } finally {
            withContext(NonCancellable) { upstream.stopSuspend() }
            fs.list(root).forEach { fs.delete(it) }
            fs.delete(root)
        }
    }
}

private suspend fun HttpClient.localState(
    base: String,
    path: String,
    cookie: String?,
    verb: HttpMethod = HttpMethod.Get,
    body: String? = null,
    host: String? = null,
    origin: String? = base,
    fetchSite: String = "same-origin",
): HttpResponse = request("$base$path") {
    method = verb
    cookie?.let { header(HttpHeaders.Cookie, it) }
    origin?.let { header(HttpHeaders.Origin, it) }
    host?.let { header(HttpHeaders.Host, it) }
    header("Sec-Fetch-Site", fetchSite)
    if (body != null) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }
}
