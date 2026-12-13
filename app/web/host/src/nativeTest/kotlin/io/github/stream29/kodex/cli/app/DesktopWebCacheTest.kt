package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestCompartment
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.Route
import io.ktor.utils.io.readFully
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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
                        withCloudDesktopFrontendHost(TestBusinessProtocolVersion, "$backend/", "fixture-token", "test", ::newDesktopSecret) { launch ->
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
                                val diagnostic = rejected.bodyAsText()
                                assertTrue(path in diagnostic && "Exception:" in diagnostic)
                                if (path == "/redirect.js") assertTrue("HTTP status 302" in diagnostic)
                                if (path == "/unsupported.js") assertTrue("Content-Encoding: unsupported" in diagnostic)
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
                        withCloudDesktopFrontendHost(TestBusinessProtocolVersion, backend, "fixture-token", "test", ::newDesktopSecret) { launch ->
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
                cache.stage().use { part ->
                    part.sink.write(data)
                    part.publish(path, entry)
                }
                return entry
            }
            suspend fun contents(cache: DesktopWebCache, path: String, entry: DesktopWebCacheEntry): String {
                val asset = assertNotNull(cache.read(path, entry))
                return asset.reader.use {
                    val bytes = ByteArray(asset.size)
                    it.read(0, bytes, bytes.size)
                    bytes.decodeToString()
                }
            }
            val hot = store(a, "hot.txt", "aaaa", 1)
            store(a, "alias.txt", "aaaa", 2)
            val old = store(b, "old.txt", "bbbb", 3)
            assertNotNull(b.lookup("old.txt"))
            assertEquals("aaaa", contents(a, "hot.txt", hot))
            val later = b.stage().use { active ->
                val stale = Path(scratch, desktopAssetSha256("https://b.invalid".encodeToByteArray()).take(16), ".part-stale")
                fs.sink(stale).close()
                store(b, "later.txt", "cccc", 4).also {
                    assertTrue(!fs.exists(stale))
                    active.openReader().close()
                }
            }
            assertNull(b.lookup("old.txt"))
            assertNull(b.read("old.txt", old))
            assertEquals("cccc", contents(b, "later.txt", later))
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
        fun inflateDesktopGzip(input: ByteArray, limit: Int): ByteArray = DesktopGzipInflater(limit).use { gzip ->
            val result = Buffer()
            for (chunk in input.asList().chunked(3)) {
                val bytes = chunk.toByteArray()
                gzip.push(bytes, bytes.size) { decoded, count -> result.write(decoded, 0, count) }
            }
            gzip.finish()
            result.readByteArray()
        }
        assertEquals("console.log(1);", inflateDesktopGzip(GzipScript, 15).decodeToString())
        assertFails { inflateDesktopGzip(GzipScript, 14) }
        assertFails { inflateDesktopGzip(GzipScript.copyOf(GzipScript.size - 1), 15) }
        assertFails { inflateDesktopGzip(GzipScript.copyOf().apply { this[lastIndex - 7] = 0 }, 15) }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", desktopAssetSha256("abc".encodeToByteArray()))
    }
}

private val LargeGzip = Base64.decode(
    "H4sIAAAAAAAAA+3HsREAEBAAsFUYjfOlxn9je4NIumSdGDtWm7cie0t3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3d3f/8g+JZD8vAAABAA==",
)

val desktopStaticStreamingTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("cold concurrent clients receive bytes before EOF from one upstream GET") {
        val chunk = ByteArray(DesktopAssetChunkBytes + 1024) { (it % 113).toByte() }
        val release = CompletableDeferred<Unit>()
        val requests = MutableStateFlow(0)
        withStreamingFixture({
            get("/stream.ttf") {
                requests.update { it + 1 }
                call.respondBytesWriter(ContentType("font", "ttf")) {
                    writeFully(chunk)
                    flush()
                    release.await()
                    writeFully(chunk)
                }
            }
        }) { browser, origin, cookie, _ ->
            coroutineScope {
                val firstBytes = List(2) { CompletableDeferred<Unit>() }
                val downloads = firstBytes.map { signal ->
                    async {
                        browser.prepareGet("$origin/stream.ttf") { header(HttpHeaders.Cookie, cookie) }.execute { reply ->
                            assertEquals(HttpStatusCode.OK, reply.status)
                            val channel = reply.bodyAsChannel()
                            val prefix = ByteArray(1024)
                            channel.readFully(prefix)
                            signal.complete(Unit)
                            val rest = ByteArray(chunk.size * 2 - prefix.size)
                            channel.readFully(rest)
                            prefix + rest
                        }
                    }
                }
                try {
                    withTimeout(10.seconds) { firstBytes.forEach { it.await() } }
                    assertEquals(1, requests.value)
                } finally {
                    release.complete(Unit)
                }
                downloads.forEach { assertContentEquals(chunk + chunk, it.await()) }
            }
        }
    }

    test("a corrupt gzip trailer aborts the committed body and discards the part") {
        val corrupt = LargeGzip.copyOf().apply { this[size - 8] = (this[size - 8].toInt() xor 1).toByte() }
        val release = CompletableDeferred<Unit>()
        withStreamingFixture({
            get("/corrupt.ttf") {
                call.response.header(HttpHeaders.ContentEncoding, "gzip")
                call.respondBytesWriter(ContentType("font", "ttf")) {
                    writeFully(corrupt, 0, corrupt.size - 8)
                    flush()
                    release.await()
                    writeFully(corrupt, corrupt.size - 8)
                }
            }
        }) { _, origin, cookie, directory ->
            try {
                withTimeout(10.seconds) {
                    val port = origin.substringAfterLast(':').toInt()
                    SelectorManager(Dispatchers.Default).use { selector ->
                        aSocket(selector).tcp().connect("127.0.0.1", port).use { socket ->
                            val request = socket.openWriteChannel(autoFlush = true)
                            request.writeStringUtf8("GET /corrupt.ttf HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nCookie: $cookie\r\n\r\n")
                            val response = socket.openReadChannel()
                            assertEquals("HTTP/1.1 200 OK", response.readLineStrict())
                            var chunked = false
                            while (true) {
                                val line = checkNotNull(response.readLineStrict())
                                if (line.isEmpty()) break
                                if (line.equals("Transfer-Encoding: chunked", ignoreCase = true)) chunked = true
                            }
                            assertTrue(chunked)
                            val firstSize = checkNotNull(response.readLineStrict()).toInt(16)
                            val first = ByteArray(firstSize)
                            response.readFully(first)
                            assertTrue(first.decodeToString().startsWith("streamed bytes! "))
                            assertEquals("", response.readLineStrict())
                            release.complete(Unit)
                            // The CIO client accepts EOF between chunks. Check the HTTP framing directly.
                            val remainder = response.readBuffer().readByteArray().decodeToString()
                            assertTrue(remainder != "0\r\n\r\n" && !remainder.endsWith("\r\n0\r\n\r\n"))
                        }
                    }
                }
            } finally {
                release.complete(Unit)
            }
            assertTrue(SystemFileSystem.list(directory).isEmpty())
        }
    }

    test("continuous progress outlives the stall budget, but an unfinished idle response times out") {
        val chunk = ByteArray(DesktopAssetChunkBytes + 1) { (it % 113).toByte() }
        val stallTimeout = 250.milliseconds
        val releaseIdle = CompletableDeferred<Unit>()
        withDesktopTestBackend({
            get("/slow.ttf") {
                call.respondBytesWriter {
                    repeat(4) { index ->
                        if (index > 0) delay(100.milliseconds)
                        writeFully(chunk)
                        flush()
                    }
                }
            }
            get("/idle.ttf") {
                call.respondBytesWriter {
                    writeFully(byteArrayOf(1))
                    flush()
                    releaseIdle.await()
                }
            }
        }) { upstream ->
            val scratch = Path(desktopWebCacheRoot(), "test-${newDesktopSecret().take(16)}")
            try {
                coroutineScope {
                    newDesktopStaticHttpClient(stallTimeout).use { transport ->
                        val proxy = DesktopStaticProxy(this, transport) { scratch }
                        try {
                            withDesktopTestBackend({
                                get("/{asset}") {
                                    proxy.serve(call, upstream, checkNotNull(call.parameters["asset"]))
                                }
                            }) { origin ->
                                HttpClient(ClientCIO).use { browser ->
                                    withTimeout(2.seconds) {
                                        val slow = async { browser.get("$origin/slow.ttf") }
                                        val idle = async { browser.get("$origin/idle.ttf") }
                                        assertEquals(HttpStatusCode.BadGateway, idle.await().status)
                                        val response = slow.await()
                                        assertEquals(HttpStatusCode.OK, response.status)
                                        assertContentEquals(chunk + chunk + chunk + chunk, response.bodyAsBytes())
                                        assertNull(DesktopWebCache(scratch, upstream).lookup("idle.ttf"))
                                    }
                                }
                            }
                        } finally {
                            withContext(NonCancellable) { proxy.closeAndJoin() }
                        }
                    }
                }
            } finally {
                releaseIdle.complete(Unit)
                if (SystemFileSystem.exists(scratch)) deleteDesktopTestTree(scratch)
            }
        }
    }
}

private suspend fun withStreamingFixture(
    routes: Route.() -> Unit,
    block: suspend (HttpClient, String, String, Path) -> Unit,
) = withDesktopTestBackend(routes) { upstream ->
    val directory = Path(desktopWebCacheRoot(), desktopAssetSha256(upstream.encodeToByteArray()).take(16))
    try {
        HttpClient(ClientCIO) {
            followRedirects = false
            engine { requestTimeout = 0 }
        }.use { browser ->
            withCloudDesktopFrontendHost(TestBusinessProtocolVersion, upstream, "fixture-token", "test", ::newDesktopSecret) { launch ->
                val origin = launch.substringBefore(DesktopRelayLaunchRoute)
                block(browser, origin, launchDesktopTestSession(browser, launch), directory)
            }
        }
    } finally {
        if (SystemFileSystem.exists(directory)) deleteDesktopTestTree(directory)
    }
}

private fun deleteDesktopTestTree(root: Path) {
    val fs = SystemFileSystem
    if (fs.metadataOrNull(root)?.isDirectory == true) for (child in fs.list(root)) deleteDesktopTestTree(child)
    fs.delete(root, mustExist = false)
}
