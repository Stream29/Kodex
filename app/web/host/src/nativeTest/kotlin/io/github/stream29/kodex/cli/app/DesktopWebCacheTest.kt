package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal val GzipScript: ByteArray = Base64.decode("H4sIAAAAAAAC/0vOzyvOz0nVy8lP1zDUtAYAPe4jIA8AAAA=")
private val Wasm = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)

val desktopWebCacheTest by testSuite {
    test("public upstream assets are verified and cached across random ports; refresh revalidates mutable files") {
        withContext(Dispatchers.Default) {
            val version = MutableStateFlow(1)
            val requests = MutableStateFlow<List<Pair<String, String?>>>(emptyList())
            val wasmPath = "/${desktopAssetSha256(Wasm)}.wasm"
            val webpackPath = "/6e23e5428398b92da386.wasm"
            val fs = SystemFileSystem
            withDesktopTestBackend({
                get("/{asset...}") {
                    val path = call.request.path()
                    check(call.request.headers[HttpHeaders.Authorization] == null)
                    check(call.request.headers[HttpHeaders.Cookie] == null)
                    check(call.request.headers[HttpHeaders.Origin] == null)
                    val conditional = call.request.headers[HttpHeaders.IfNoneMatch]
                    requests.value += path to conditional
                    val tag = "\"${version.value}-$path\""
                    call.response.header(HttpHeaders.ETag, tag)
                    call.response.header(HttpHeaders.SetCookie, "upstream=must-not-escape")
                    call.response.header(HttpHeaders.Location, "/outside")
                    call.response.header(HttpHeaders.Authorization, "upstream-only")
                    call.response.header("Content-Security-Policy", "default-src https://example.invalid")
                    call.response.header(HttpHeaders.CacheControl, "public, max-age=3600")
                    call.response.header("X-Unapproved", "hidden")
                    if (conditional == tag) {
                        call.respond(HttpStatusCode.NotModified)
                        return@get
                    }
                    when (path) {
                        "/index.html" -> call.respondText("<title>front-${version.value}</title>", ContentType.Text.Html)
                        "/app.js" -> {
                            call.response.header(HttpHeaders.ContentEncoding, "gzip")
                            call.respondBytes(GzipScript, ContentType.Application.JavaScript)
                        }
                        wasmPath, webpackPath -> call.respondBytes(Wasm, ContentType("application", "wasm"))
                        "/redirect.js" -> call.respondText("redirect body", status = HttpStatusCode.Found)
                        "/bad-gzip.js" -> {
                            call.response.header(HttpHeaders.ContentEncoding, "gzip")
                            call.respondBytes(GzipScript.copyOf(10), ContentType.Application.JavaScript)
                        }
                        "/truncated-gzip.js" -> {
                            call.response.header(HttpHeaders.ContentEncoding, "gzip")
                            call.respondBytes(GzipScript.copyOf(GzipScript.size - 1), ContentType.Application.JavaScript)
                        }
                        "/bad-crc.js" -> {
                            call.response.header(HttpHeaders.ContentEncoding, "gzip")
                            call.respondBytes(GzipScript.copyOf().apply { this[lastIndex - 7] = 0 }, ContentType.Application.JavaScript)
                        }
                        "/unsupported.js" -> {
                            call.response.header(HttpHeaders.ContentEncoding, "unsupported")
                            call.respondBytes(byteArrayOf(1), ContentType.Application.JavaScript)
                        }
                        "/large.wasm" -> call.respondBytes(ByteArray(DesktopAssetMaxBytes + 1))
                        else -> call.respond(HttpStatusCode.NotFound)
                    }
                }
            }) { backend ->
                val originHash = desktopAssetSha256(backend.encodeToByteArray()).take(16)
                val directory = Path(desktopWebCacheRoot(), originHash)
                try {
                    HttpClient(ClientCIO) { followRedirects = false }.use { browser ->
                        var firstOrigin = ""
                        withCloudDesktopFrontendHost("$backend/", "fixture-token", "test", ::newDesktopSecret) { launch ->
                            firstOrigin = launch.substringBefore(DesktopRelayLaunchRoute)
                            val cookie = launchDesktopTestSession(browser, launch)
                            assertEquals(HttpStatusCode.Forbidden, browser.get("$firstOrigin/").status)
                            assertEquals(HttpStatusCode.Forbidden, browser.get("$firstOrigin/app.js") {
                                header(HttpHeaders.Cookie, cookie)
                                header("Sec-Fetch-Site", "cross-site")
                            }.status)
                            assertEquals(HttpStatusCode.Forbidden, browser.get("$firstOrigin/app.js") {
                                header(HttpHeaders.Cookie, cookie)
                                header(HttpHeaders.Host, "else.invalid")
                            }.status)
                            for (path in listOf("/../index.html", "/%2E%2e/index.html", "/a%2Fb.js",
                                "/a%5Cb.js", "/%00.js", "/dir//index.html", "/app.js/", "/api/v1/unknown")) {
                                val reply = browser.get(firstOrigin + path) { header(HttpHeaders.Cookie, cookie) }
                                assertTrue(reply.status.value in 400..499, "$path: ${reply.status}")
                            }
                            assertTrue(requests.value.isEmpty(), "Denied requests must not reach static upstream")
                            val index = browser.get("$firstOrigin/") { header(HttpHeaders.Cookie, cookie) }
                            assertEquals(HttpStatusCode.OK, index.status)
                            assertEquals("<title>front-1</title>", index.bodyAsText())
                            assertEquals("no-cache", index.headers[HttpHeaders.CacheControl])
                            assertEquals("nosniff", index.headers["X-Content-Type-Options"])
                            assertTrue(index.headers["Content-Security-Policy"].orEmpty().contains(
                                "connect-src 'self' ${firstOrigin.replace("http://", "ws://")};",
                            ))
                            for (name in listOf(HttpHeaders.SetCookie, HttpHeaders.Location, HttpHeaders.Authorization, "X-Unapproved")) {
                                assertNull(index.headers[name])
                            }
                            val js = browser.get("$firstOrigin/app.js?bust=1") { header(HttpHeaders.Cookie, cookie) }
                            assertEquals("console.log(1);", js.bodyAsText())
                            assertNull(js.headers[HttpHeaders.ContentEncoding])
                            for (path in listOf(wasmPath, webpackPath)) {
                                assertContentEquals(Wasm, browser.get(firstOrigin + path) {
                                    header(HttpHeaders.Cookie, cookie)
                                }.bodyAsBytes())
                            }
                            assertEquals(listOf("/index.html", "/app.js", wasmPath, webpackPath).map { it to null }, requests.value)
                            for (path in listOf(
                                "/redirect.js", "/bad-gzip.js", "/truncated-gzip.js", "/bad-crc.js", "/unsupported.js", "/large.wasm",
                            )) {
                                val rejected = browser.get(firstOrigin + path) { header(HttpHeaders.Cookie, cookie) }
                                assertEquals(HttpStatusCode.BadGateway, rejected.status, path)
                                assertNull(rejected.headers[HttpHeaders.Location])
                            }
                            assertTrue(requests.value.none { it.first == "/outside" })
                        }

                        fun entries(): Map<String, DesktopWebCacheEntry> = fs.source(Path(directory, "meta.json")).buffered().use {
                            Json.decodeFromString(it.readByteArray().decodeToString())
                        }
                        val first = entries()
                        assertEquals(setOf("index.html", "app.js", wasmPath.drop(1), webpackPath.drop(1)), first.keys)
                        val jsEntry = first.getValue("app.js")
                        assertEquals("\"1-/app.js\"", jsEntry.etag)
                        assertEquals(desktopAssetSha256("console.log(1);".encodeToByteArray()), jsEntry.sha256)
                        assertEquals("console.log(1);", fs.source(Path(directory, "blobs", jsEntry.sha256)).buffered().use {
                            it.readByteArray().decodeToString()
                        })
                        assertTrue(first.getValue(wasmPath.drop(1)).immutable)
                        assertTrue(first.getValue(webpackPath.drop(1)).immutable)
                        assertTrue(fs.list(directory).none { it.name.startsWith(".tmp-") })

                        requests.value = emptyList()
                        withCloudDesktopFrontendHost(backend, "fixture-token", "test", ::newDesktopSecret) { launch ->
                            val secondOrigin = launch.substringBefore(DesktopRelayLaunchRoute)
                            assertNotEquals(firstOrigin, secondOrigin)
                            val cookie = launchDesktopTestSession(browser, launch)
                            suspend fun asset(path: String) = browser.get(secondOrigin + path) { header(HttpHeaders.Cookie, cookie) }
                            assertEquals("<title>front-1</title>", asset("/").bodyAsText())
                            assertEquals("console.log(1);", asset("/app.js").bodyAsText())
                            for (path in listOf(wasmPath, webpackPath)) assertContentEquals(Wasm, asset(path).bodyAsBytes())
                            assertEquals(listOf("/index.html" to "\"1-/index.html\"", "/app.js" to "\"1-/app.js\""), requests.value)
                            version.value = 2
                            assertEquals("<title>front-2</title>", asset("/").bodyAsText())
                            assertEquals("\"2-/index.html\"", entries().getValue("index.html").etag)
                            val index = asset("/")
                            val localTag = assertNotNull(index.headers[HttpHeaders.ETag])
                            assertEquals(HttpStatusCode.NotModified, browser.get("$secondOrigin/") {
                                header(HttpHeaders.Cookie, cookie)
                                header(HttpHeaders.IfNoneMatch, localTag)
                            }.status)
                            // A valid 304 with missing cache content retries once without the validator.
                            fs.delete(Path(directory, "blobs", jsEntry.sha256))
                            requests.value = emptyList()
                            version.value = 1
                            assertEquals("console.log(1);", asset("/app.js").bodyAsText())
                            assertEquals(listOf("/app.js" to "\"1-/app.js\"", "/app.js" to null), requests.value)
                            // Immutable cache hits still verify the actual blob content.
                            val wasmEntry = first.getValue(wasmPath.drop(1))
                            fs.sink(Path(directory, "blobs", wasmEntry.sha256)).buffered().use { it.write(ByteArray(Wasm.size)) }
                            requests.value = emptyList()
                            assertContentEquals(Wasm, asset(wasmPath).bodyAsBytes())
                            assertEquals(listOf(wasmPath to null), requests.value)
                        }
                    }
                } finally {
                    if (fs.exists(directory)) deleteDesktopTestTree(directory)
                }
            }
        }
    }

    test("disk quota evicts least recently used blobs globally, keeping shared and recently accessed content") {
        val scratch = Path(desktopWebCacheRoot(), "test-${newDesktopSecret().take(16)}")
        val fs = SystemFileSystem
        try {
            val a = DesktopWebCache(scratch, "https://a.invalid", maxBytes = 8)
            val b = DesktopWebCache(scratch, "https://b.invalid", maxBytes = 8)
            suspend fun store(cache: DesktopWebCache, path: String, value: String, time: Long): DesktopWebCacheEntry {
                val data = value.encodeToByteArray()
                val entry = DesktopWebCacheEntry("\"$value\"", "text/plain", desktopAssetSha256(data), false, time)
                cache.store(path, entry, data)
                return entry
            }
            val hot = store(a, "hot.txt", "aaaa", 1)
            store(a, "alias.txt", "aaaa", 2)
            val old = store(b, "old.txt", "bbbb", 3)
            assertNotNull(b.lookup("old.txt"))
            assertEquals("aaaa", a.read("hot.txt", hot)?.decodeToString())
            val later = store(b, "later.txt", "cccc", 4)
            assertNull(b.lookup("old.txt"))
            assertNull(b.read("old.txt", old))
            assertEquals("cccc", b.read("later.txt", later)?.decodeToString())
            assertNotNull(a.lookup("alias.txt"))
            val blobs = fs.list(scratch).filter { fs.metadataOrNull(it)?.isDirectory == true }.flatMap {
                fs.list(Path(it, "blobs"))
            }
            assertEquals(8L, blobs.sumOf { fs.metadataOrNull(it)?.size ?: 0L })
        } finally {
            if (fs.exists(scratch)) deleteDesktopTestTree(scratch)
        }
    }

    test("gzip decoder verifies the trailer and caps decoded size") {
        assertEquals("console.log(1);", inflateDesktopGzip(GzipScript, 15).decodeToString())
        assertFails { inflateDesktopGzip(GzipScript, 14) }
        assertFails { inflateDesktopGzip(GzipScript.copyOf(GzipScript.size - 1), 15) }
        assertFails { inflateDesktopGzip(GzipScript.copyOf().apply { this[lastIndex - 7] = 0 }, 15) }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", desktopAssetSha256("abc".encodeToByteArray()))
    }
}

private fun deleteDesktopTestTree(root: Path) {
    val fs = SystemFileSystem
    if (fs.metadataOrNull(root)?.isDirectory == true) for (child in fs.list(root)) deleteDesktopTestTree(child)
    fs.delete(root, mustExist = false)
}
