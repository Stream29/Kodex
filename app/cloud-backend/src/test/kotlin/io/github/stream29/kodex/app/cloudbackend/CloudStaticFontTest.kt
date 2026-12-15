package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.brotli.dec.BrotliInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val cloudStaticFontTest by testSuite {
    test("packaged Mermaid engine resolves under a proxy prefix and serves byte-identical hashed representations") {
        val loader = Thread.currentThread().contextClassLoader
        fun packaged(name: String) = assertNotNull(loader.getResourceAsStream("static/web/$name")).use { it.readAllBytes() }
        val manifest = Json.decodeFromString<CloudWebAssetManifest>(packaged("asset-manifest.json").decodeToString())
        val engine = manifest.model.assets.single { it.role == "mermaid-engine" }
        val original = packaged(engine.path)
        assertEquals(2_780_292, original.size)
        assertEquals("2414f23911f25527109f3a0282b9c2fa0704a909d99048fcd5e830ea19f4c430", testSha256Hex(original))
        assertEquals("immutable-sw-startup", engine.policy)
        val prefix = "/gateway/kodex/"
        val publicUrl = URI("https://example.invalid${prefix}index.html").resolve(engine.url)
        assertEquals("${prefix}kodex-mermaid.js", publicUrl.rawPath)
        assertEquals("h=${testSha256Hex(original)}", publicUrl.rawQuery)
        // The reverse proxy owns and strips its mount prefix; Cloud serves the relative path.
        val originPath = "/" + publicUrl.rawPath.removePrefix(prefix)
        testApplication {
            application { routing { installCloudStaticWebRoutes(CloudBackendServerConfig()) } }
            for ((accept, coding) in listOf("identity" to null, "gzip" to "gzip", "br, gzip" to "br")) {
                val response = client.get("$originPath?${publicUrl.rawQuery}") { header(HttpHeaders.AcceptEncoding, accept) }
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("text/javascript; charset=utf-8", response.headers[HttpHeaders.ContentType])
                assertEquals("public, max-age=31536000, immutable", response.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", response.headers[HttpHeaders.Vary])
                assertEquals(coding, response.headers[HttpHeaders.ContentEncoding])
                val encoded = response.bodyAsBytes()
                val decoded = when (coding) {
                    "br" -> BrotliInputStream(encoded.inputStream()).use { it.readAllBytes() }
                    "gzip" -> GZIPInputStream(encoded.inputStream()).use { it.readAllBytes() }
                    else -> encoded
                }
                assertContentEquals(original, decoded)
                if (coding != null) assertTrue(encoded.size < original.size)
                println("Mermaid $accept: ${encoded.size} bytes")
            }
            val wrong = client.get("$originPath?h=${"0".repeat(64)}")
            assertEquals(HttpStatusCode.NotFound, wrong.status)
            assertEquals("no-store", wrong.headers[HttpHeaders.CacheControl])
        }
    }

    test("packaged TrueType font is precompressed and served with font/ttf") {
        val path = "/composeResources/io.github.stream29.kodex.app.ui.browser.resources/font/jetbrains_mono_regular.ttf"
        val loader = Thread.currentThread().contextClassLoader
        fun packaged(extension: String): ByteArray =
            assertNotNull(loader.getResourceAsStream("static/web$path$extension")).use { it.readAllBytes() }
        val original = packaged("")
        val gzip = packaged(".gz")
        val brotli = packaged(".br")
        assertTrue(gzip.size < original.size)
        assertTrue(brotli.size < original.size)

        testApplication {
            application { routing { installCloudStaticWebRoutes(CloudBackendServerConfig()) } }
            for ((encoding, expected) in listOf("gzip" to gzip, "br" to brotli)) {
                val reply = client.get(path) { header(HttpHeaders.AcceptEncoding, encoding) }
                assertEquals(HttpStatusCode.OK, reply.status)
                assertEquals("font/ttf", reply.headers[HttpHeaders.ContentType])
                assertEquals(encoding, reply.headers[HttpHeaders.ContentEncoding])
                assertEquals("no-cache", reply.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", reply.headers[HttpHeaders.Vary])
                assertEquals("\"${testSha256Hex(expected)}\"", reply.headers[HttpHeaders.ETag])
                assertNull(reply.headers[HttpHeaders.LastModified])
                assertContentEquals(expected, reply.bodyAsBytes())
            }
            assertContentEquals(original, GZIPInputStream(ByteArrayInputStream(gzip)).use { it.readAllBytes() })
        }
    }

    test("packaged classpath static/web enforces manifest immutability, strict query rejection, HEAD, 304, 406, and RFC 9110 Accept-Encoding") {
        val index = CloudWebAssetIndex.load(CloudBackendServerConfig())
        val expectedRelease = assertNotNull(index.release)
        assertTrue(expectedRelease.matches(Regex("^[0-9a-f]{64}$")))

        testApplication {
            application { routing { installCloudStaticWebRoutes(CloudBackendServerConfig(), webAssets = index) } }

            // Manifest and entry HTML.
            val manifestResp = client.get("/asset-manifest.json")
            assertEquals(HttpStatusCode.OK, manifestResp.status)
            assertEquals("application/json", manifestResp.headers[HttpHeaders.ContentType])
            assertEquals("no-cache", manifestResp.headers[HttpHeaders.CacheControl])
            assertEquals("Accept-Encoding", manifestResp.headers[HttpHeaders.Vary])
            assertNull(manifestResp.headers[HttpHeaders.ContentEncoding])
            assertNull(manifestResp.headers[HttpHeaders.LastModified])
            val manifestBytes = manifestResp.bodyAsBytes()
            assertEquals("\"${testSha256Hex(manifestBytes)}\"", manifestResp.headers[HttpHeaders.ETag])
            val manifest = Json.decodeFromString<CloudWebAssetManifest>(manifestBytes.toString(Charsets.UTF_8))
            assertEquals(expectedRelease, manifest.release)

            val rootResp = client.get("/")
            assertEquals(HttpStatusCode.OK, rootResp.status)
            assertEquals("text/html; charset=utf-8", rootResp.headers[HttpHeaders.ContentType])
            assertEquals("no-cache", rootResp.headers[HttpHeaders.CacheControl])
            assertEquals("Accept-Encoding", rootResp.headers[HttpHeaders.Vary])
            assertEquals("strict-origin", rootResp.headers["Referrer-Policy"])
            assertNull(rootResp.headers[HttpHeaders.LastModified])
            assertNull(rootResp.headers[HttpHeaders.ContentEncoding])
            val rootBytes = rootResp.bodyAsBytes()
            val rootEtag = "\"${testSha256Hex(rootBytes)}\""
            assertEquals(rootEtag, rootResp.headers[HttpHeaders.ETag])
            assertEquals("\"${manifest.indexSha256}\"", rootEtag)

            val rootHead = client.head("/")
            assertEquals(HttpStatusCode.OK, rootHead.status)
            assertEquals(rootEtag, rootHead.headers[HttpHeaders.ETag])
            assertEquals(rootBytes.size.toString(), rootHead.headers[HttpHeaders.ContentLength])
            assertEquals("no-cache", rootHead.headers[HttpHeaders.CacheControl])
            assertEquals("Accept-Encoding", rootHead.headers[HttpHeaders.Vary])
            assertEquals("strict-origin", rootHead.headers["Referrer-Policy"])
            assertTrue(rootHead.bodyAsBytes().isEmpty())

            // Conditional 304 on If-None-Match; never 304 on If-Modified-Since alone.
            val rootNotModified = client.get("/") { header(HttpHeaders.IfNoneMatch, rootEtag) }
            assertEquals(HttpStatusCode.NotModified, rootNotModified.status)
            assertEquals(rootEtag, rootNotModified.headers[HttpHeaders.ETag])
            assertEquals("no-cache", rootNotModified.headers[HttpHeaders.CacheControl])
            assertEquals("Accept-Encoding", rootNotModified.headers[HttpHeaders.Vary])
            assertEquals("strict-origin", rootNotModified.headers["Referrer-Policy"])
            assertTrue(rootNotModified.bodyAsBytes().isEmpty())

            val rootImsOnly = client.get("/") {
                header(HttpHeaders.IfModifiedSince, "Wed, 01 Jan 2099 00:00:00 GMT")
            }
            assertEquals(HttpStatusCode.OK, rootImsOnly.status)

            // Entry navigation with ANY query string returns no-store and bypasses 304.
            for (queryUrl in listOf("/?device=ABCD-EFGH", "/?kodex-recover=1", "/index.html?foo=1", "/?")) {
                val queryEntry = client.get(queryUrl) { header(HttpHeaders.IfNoneMatch, rootEtag) }
                assertEquals(HttpStatusCode.OK, queryEntry.status, "Expected 200 on $queryUrl")
                assertEquals("no-store", queryEntry.headers[HttpHeaders.CacheControl], "Expected no-store on $queryUrl")
                assertEquals("strict-origin", queryEntry.headers["Referrer-Policy"], "Expected strict-origin on $queryUrl")
                assertEquals("Accept-Encoding", queryEntry.headers[HttpHeaders.Vary])
                assertContentEquals(rootBytes, queryEntry.bodyAsBytes())
            }

            // Query-hashed immutable asset: kodex-web.js + font.
            val appScript = manifest.model.assets.single { it.role == "app-script" }
            val fontAsset = manifest.model.assets.single { it.role == "startup-font-mono-regular" }

            val scriptImmBr = client.get("/${appScript.url}") { header(HttpHeaders.AcceptEncoding, "br") }
            assertEquals(HttpStatusCode.OK, scriptImmBr.status)
            assertEquals("text/javascript; charset=utf-8", scriptImmBr.headers[HttpHeaders.ContentType])
            assertEquals("br", scriptImmBr.headers[HttpHeaders.ContentEncoding])
            assertEquals("public, max-age=31536000, immutable", scriptImmBr.headers[HttpHeaders.CacheControl])
            assertEquals("Accept-Encoding", scriptImmBr.headers[HttpHeaders.Vary])
            val scriptBrBytes = scriptImmBr.bodyAsBytes()
            val scriptBrEtag = "\"${testSha256Hex(scriptBrBytes)}\""
            assertEquals(scriptBrEtag, scriptImmBr.headers[HttpHeaders.ETag])
            assertNotEquals("\"${appScript.sha256}\"", scriptBrEtag)

            val scriptImmIdentity = client.get("/${appScript.url}") { header(HttpHeaders.AcceptEncoding, "") }
            assertEquals(HttpStatusCode.OK, scriptImmIdentity.status)
            assertNull(scriptImmIdentity.headers[HttpHeaders.ContentEncoding])
            assertEquals("public, max-age=31536000, immutable", scriptImmIdentity.headers[HttpHeaders.CacheControl])
            assertEquals("\"${appScript.sha256}\"", scriptImmIdentity.headers[HttpHeaders.ETag])

            // Cross-encoding ETag must NOT false-hit 304.
            val crossEncoding = client.get("/${appScript.url}") {
                header(HttpHeaders.AcceptEncoding, "gzip")
                header(HttpHeaders.IfNoneMatch, scriptBrEtag)
            }
            assertEquals(HttpStatusCode.OK, crossEncoding.status)
            assertEquals("gzip", crossEncoding.headers[HttpHeaders.ContentEncoding])
            assertNotEquals(scriptBrEtag, crossEncoding.headers[HttpHeaders.ETag])

            // Same-encoding If-None-Match hits 304 with immutable preserved.
            val immNotModified = client.get("/${appScript.url}") {
                header(HttpHeaders.AcceptEncoding, "br")
                header(HttpHeaders.IfNoneMatch, scriptBrEtag)
            }
            assertEquals(HttpStatusCode.NotModified, immNotModified.status)
            assertEquals(scriptBrEtag, immNotModified.headers[HttpHeaders.ETag])
            assertEquals("public, max-age=31536000, immutable", immNotModified.headers[HttpHeaders.CacheControl])
            assertEquals("Accept-Encoding", immNotModified.headers[HttpHeaders.Vary])
            assertTrue(immNotModified.bodyAsBytes().isEmpty())

            // Legacy non-h query stays entry (no-cache), never immutable.
            val legacyQuery = client.get("/${appScript.path}?v=0.10.1") { header(HttpHeaders.AcceptEncoding, "br") }
            assertEquals(HttpStatusCode.OK, legacyQuery.status)
            assertEquals("no-cache", legacyQuery.headers[HttpHeaders.CacheControl])
            assertEquals(scriptBrEtag, legacyQuery.headers[HttpHeaders.ETag])

            // Font immutable with exact ?h=.
            val fontImm = client.get("/${fontAsset.url}") { header(HttpHeaders.AcceptEncoding, "br") }
            assertEquals(HttpStatusCode.OK, fontImm.status)
            assertEquals("font/ttf", fontImm.headers[HttpHeaders.ContentType])
            assertEquals("public, max-age=31536000, immutable", fontImm.headers[HttpHeaders.CacheControl])

            // Bad h queries return 404 no-store.
            val wrongHash = "0".repeat(64)
            for (badUrl in listOf(
                "/${appScript.path}?h=$wrongHash",
                "/${appScript.path}?h=",
                "/${appScript.path}?h",
                "/${appScript.path}?h=${appScript.sha256.uppercase()}",
                "/${appScript.path}?h=${appScript.sha256}&h=${appScript.sha256}",
                "/${appScript.path}?h=${appScript.sha256}&v=1",
                "/${appScript.path}?v=1&h=${appScript.sha256}",
                "/sw.js?h=$wrongHash",
                "/asset-manifest.json?h=$wrongHash",
            )) {
                val badResp = client.get(badUrl)
                assertEquals(HttpStatusCode.NotFound, badResp.status, "Expected 404 for $badUrl")
                assertEquals("no-store", badResp.headers[HttpHeaders.CacheControl], "Expected no-store for $badUrl")
            }

            // Path-fingerprinted immutable assets: root <64hex>.wasm and sqlite/<g>/*.
            val appWasm = manifest.model.assets.single { it.role == "app-wasm" }
            val sqliteWasm = manifest.model.assets.single { it.role == "sqlite-wasm" }
            for (asset in listOf(appWasm, sqliteWasm)) {
                val ok = client.get("/${asset.path}") { header(HttpHeaders.AcceptEncoding, "br") }
                assertEquals(HttpStatusCode.OK, ok.status)
                assertEquals("application/wasm", ok.headers[HttpHeaders.ContentType])
                assertEquals("public, max-age=31536000, immutable", ok.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", ok.headers[HttpHeaders.Vary])

                for (badQuery in listOf("?v=1", "?h=${asset.sha256}", "?")) {
                    val rejected = client.get("/${asset.path}$badQuery")
                    assertEquals(HttpStatusCode.NotFound, rejected.status, "Expected 404 for ${asset.path}$badQuery")
                    assertEquals("no-store", rejected.headers[HttpHeaders.CacheControl])
                }
            }

            // Service worker served as entry text/javascript.
            val swResp = client.get("/sw.js")
            assertEquals(HttpStatusCode.OK, swResp.status)
            assertEquals("text/javascript; charset=utf-8", swResp.headers[HttpHeaders.ContentType])
            assertEquals("no-cache", swResp.headers[HttpHeaders.CacheControl])

            // Compressed sidecars and traversal are never directly addressable.
            for (forbidden in listOf(
                "/${appScript.path}.br",
                "/${appScript.path}.gz",
                "/0f9f792f1e04f50557d7.wasm",
                "/%2e%2e/secret",
                "/api/nonexistent",
            )) {
                val resp = client.get(forbidden)
                assertEquals(HttpStatusCode.NotFound, resp.status, "Expected 404 for $forbidden")
                assertEquals("no-store", resp.headers[HttpHeaders.CacheControl], "Expected no-store for $forbidden")
            }

            // RFC 9110 Accept-Encoding negotiation over packaged classpath assets.
            val blankAe = client.get("/${appScript.path}") { header(HttpHeaders.AcceptEncoding, "   ") }
            assertEquals(HttpStatusCode.OK, blankAe.status)
            assertNull(blankAe.headers[HttpHeaders.ContentEncoding])

            val explicitOverWildcard = client.get("/${appScript.path}") {
                header(HttpHeaders.AcceptEncoding, "gzip;q=1, *;q=0")
            }
            assertEquals(HttpStatusCode.OK, explicitOverWildcard.status)
            assertEquals("gzip", explicitOverWildcard.headers[HttpHeaders.ContentEncoding])

            val identityOverWildcard = client.get("/${appScript.path}") {
                header(HttpHeaders.AcceptEncoding, "identity;q=1, *;q=0")
            }
            assertEquals(HttpStatusCode.OK, identityOverWildcard.status)
            assertNull(identityOverWildcard.headers[HttpHeaders.ContentEncoding])

            val qPreference = client.get("/${appScript.path}") {
                header(HttpHeaders.AcceptEncoding, "gzip;q=0.9, br;q=0.5")
            }
            assertEquals(HttpStatusCode.OK, qPreference.status)
            assertEquals("gzip", qPreference.headers[HttpHeaders.ContentEncoding])

            val tieBreakBr = client.get("/${appScript.path}") {
                header(HttpHeaders.AcceptEncoding, "gzip;q=0.8, br;q=0.8")
            }
            assertEquals(HttpStatusCode.OK, tieBreakBr.status)
            assertEquals("br", tieBreakBr.headers[HttpHeaders.ContentEncoding])

            val rejectAll = client.get("/${appScript.path}") { header(HttpHeaders.AcceptEncoding, "*;q=0") }
            assertEquals(HttpStatusCode.NotAcceptable, rejectAll.status)
            assertEquals("no-store", rejectAll.headers[HttpHeaders.CacheControl])
            assertEquals("Accept-Encoding", rejectAll.headers[HttpHeaders.Vary])
            assertTrue(rejectAll.bodyAsBytes().isEmpty())

            val rejectHead = client.head("/${appScript.path}") { header(HttpHeaders.AcceptEncoding, "*;q=0") }
            assertEquals(HttpStatusCode.NotAcceptable, rejectHead.status)
            assertEquals("no-store", rejectHead.headers[HttpHeaders.CacheControl])

            // Identity-only notice file with gzip;q=1, *;q=0 returns 406.
            val notice = manifest.model.assets.first { it.role == "third-party-notice" && it.path.endsWith(".md") }
            val notice406 = client.get("/${notice.path}") { header(HttpHeaders.AcceptEncoding, "gzip;q=1, *;q=0") }
            assertEquals(HttpStatusCode.NotAcceptable, notice406.status)
            assertEquals("no-store", notice406.headers[HttpHeaders.CacheControl])
        }
    }

    test("RFC 9110 Accept-Encoding negotiation handles missing, blank, q-weights, wildcard precedence, and 406") {
        val all = setOf(
            CloudWebContentEncoding.Brotli,
            CloudWebContentEncoding.Gzip,
            CloudWebContentEncoding.Identity,
        )
        val identityOnly = setOf(CloudWebContentEncoding.Identity)

        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(null, all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf(""), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("   "), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf(", ,"), all))
        assertEquals(CloudWebContentEncoding.Brotli, negotiateContentEncoding(listOf("*"), all))
        assertEquals(CloudWebContentEncoding.Brotli, negotiateContentEncoding(listOf("gzip, br"), all))
        assertEquals(CloudWebContentEncoding.Gzip, negotiateContentEncoding(listOf("gzip;q=1.0, br;q=0.8"), all))
        assertEquals(CloudWebContentEncoding.Brotli, negotiateContentEncoding(listOf("br;q=0.5"), all))
        assertEquals(CloudWebContentEncoding.Brotli, negotiateContentEncoding(listOf("br;q=0.001"), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("br;q=0.5, identity;q=0.8"), all))
        assertEquals(CloudWebContentEncoding.Gzip, negotiateContentEncoding(listOf("gzip;q=1, *;q=0"), all))
        assertEquals(CloudWebContentEncoding.Gzip, negotiateContentEncoding(listOf("*;q=0, gzip;q=1"), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("identity;q=1, *;q=0"), all))
        assertEquals(CloudWebContentEncoding.Gzip, negotiateContentEncoding(listOf("br;q=0, *;q=0.5"), all))
        assertEquals(CloudWebContentEncoding.Gzip, negotiateContentEncoding(listOf("br;q=0.8, *"), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("deflate"), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("br;q=0, gzip;q=0"), all))
        assertNull(negotiateContentEncoding(listOf("*;q=0"), all))
        assertNull(negotiateContentEncoding(listOf("br;q=0, gzip;q=0, identity;q=0"), all))
        assertNull(negotiateContentEncoding(listOf("deflate, identity;q=0"), all))
        assertNull(negotiateContentEncoding(listOf("identity;q=0"), all))
        assertNull(negotiateContentEncoding(listOf("gzip;q=1, *;q=0"), identityOnly))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("gzip, br"), identityOnly))
    }

    test("external staticDir manifest mode serves immutable assets, detects same-length package swaps, and rejects tampered manifests") {
        val tempRoot = Files.createTempDirectory("kodex-static-manifest-test").toFile()
        try {
            val fixedMtime = 318_182_400_000L // 1980-01-31T16:00:00Z
            val dirA = File(tempRoot, "release-a")
            val dirB = File(tempRoot, "release-b")
            val releaseA = writeTestManifestRelease(
                dir = dirA,
                scriptBody = "console.log('v1');", // 18 bytes
                brSidecarBody = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), // 8 bytes
                gzSidecarBody = byteArrayOf(10, 20, 30, 40, 50, 60), // 6 bytes
                mtime = fixedMtime,
            )
            val releaseB = writeTestManifestRelease(
                dir = dirB,
                scriptBody = "console.log('v2');", // exact same 18 bytes!
                brSidecarBody = byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2), // exact same 8 bytes!
                gzSidecarBody = byteArrayOf(60, 50, 40, 30, 20, 10), // exact same 6 bytes!
                mtime = fixedMtime,
            )
            assertNotEquals(releaseA.release, releaseB.release)

            val configA = CloudBackendServerConfig(staticDir = dirA.absolutePath)
            val indexA = CloudWebAssetIndex.load(configA)
            assertEquals(releaseA.release, indexA.release)

            var etagAIdentity = ""
            var etagABr = ""
            var etagAGz = ""

            testApplication {
                application { routing { installCloudStaticWebRoutes(configA, webAssets = indexA) } }

                // Check identity, br, gzip, HEAD, 304, 406, immutable, query rejection.
                val idResp = client.get("/kodex-web.js")
                assertEquals(HttpStatusCode.OK, idResp.status)
                assertEquals("no-cache", idResp.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", idResp.headers[HttpHeaders.Vary])
                assertNull(idResp.headers[HttpHeaders.ContentEncoding])
                assertNull(idResp.headers[HttpHeaders.LastModified])
                assertEquals("console.log('v1');", idResp.bodyAsText())
                etagAIdentity = assertNotNull(idResp.headers[HttpHeaders.ETag])

                val brResp = client.get("/kodex-web.js?h=${releaseA.scriptSha}") {
                    header(HttpHeaders.AcceptEncoding, "br")
                }
                assertEquals(HttpStatusCode.OK, brResp.status)
                assertEquals("br", brResp.headers[HttpHeaders.ContentEncoding])
                assertEquals("public, max-age=31536000, immutable", brResp.headers[HttpHeaders.CacheControl])
                etagABr = assertNotNull(brResp.headers[HttpHeaders.ETag])
                assertNotEquals("\"${releaseA.scriptSha}\"", etagABr)

                val gzResp = client.get("/kodex-web.js") {
                    header(HttpHeaders.AcceptEncoding, "gzip;q=1, *;q=0")
                }
                assertEquals(HttpStatusCode.OK, gzResp.status)
                assertEquals("gzip", gzResp.headers[HttpHeaders.ContentEncoding])
                etagAGz = assertNotNull(gzResp.headers[HttpHeaders.ETag])

                val wasmOk = client.get("/${releaseA.wasmPath}") { header(HttpHeaders.AcceptEncoding, "br") }
                assertEquals(HttpStatusCode.OK, wasmOk.status)
                assertEquals("application/wasm", wasmOk.headers[HttpHeaders.ContentType])
                assertEquals("public, max-age=31536000, immutable", wasmOk.headers[HttpHeaders.CacheControl])
                assertEquals(HttpStatusCode.NotFound, client.get("/${releaseA.wasmPath}?v=1").status)

                val sqliteOk = client.get("/${releaseA.sqliteWasmPath}")
                assertEquals(HttpStatusCode.OK, sqliteOk.status)
                assertEquals("public, max-age=31536000, immutable", sqliteOk.headers[HttpHeaders.CacheControl])
                assertEquals(HttpStatusCode.NotFound, client.get("/${releaseA.sqliteWasmPath}?h=${releaseA.scriptSha}").status)

                val badH = client.get("/kodex-web.js?h=${releaseB.scriptSha}")
                assertEquals(HttpStatusCode.NotFound, badH.status)
                assertEquals("no-store", badH.headers[HttpHeaders.CacheControl])

                val notAcceptable = client.get("/kodex-web.js") { header(HttpHeaders.AcceptEncoding, "*;q=0") }
                assertEquals(HttpStatusCode.NotAcceptable, notAcceptable.status)
                assertEquals("no-store", notAcceptable.headers[HttpHeaders.CacheControl])

                val queryEntry = client.get("/?device=WXYZ-1234")
                assertEquals(HttpStatusCode.OK, queryEntry.status)
                assertEquals("no-store", queryEntry.headers[HttpHeaders.CacheControl])
                assertEquals("strict-origin", queryEntry.headers["Referrer-Policy"])
            }

            // Switch to release B (same byte lengths and same mtime): strong ETags must change and never false-304.
            val configB = CloudBackendServerConfig(staticDir = dirB.absolutePath)
            val indexB = CloudWebAssetIndex.load(configB)
            assertEquals(releaseB.release, indexB.release)

            testApplication {
                application { routing { installCloudStaticWebRoutes(configB, webAssets = indexB) } }

                val swappedId = client.get("/kodex-web.js") { header(HttpHeaders.IfNoneMatch, etagAIdentity) }
                assertEquals(HttpStatusCode.OK, swappedId.status)
                assertEquals("console.log('v2');", swappedId.bodyAsText())
                assertNotEquals(etagAIdentity, swappedId.headers[HttpHeaders.ETag])

                val swappedBr = client.get("/kodex-web.js") {
                    header(HttpHeaders.AcceptEncoding, "br")
                    header(HttpHeaders.IfNoneMatch, etagABr)
                }
                assertEquals(HttpStatusCode.OK, swappedBr.status)
                assertEquals("br", swappedBr.headers[HttpHeaders.ContentEncoding])
                assertNotEquals(etagABr, swappedBr.headers[HttpHeaders.ETag])

                val swappedGz = client.get("/kodex-web.js") {
                    header(HttpHeaders.AcceptEncoding, "gzip")
                    header(HttpHeaders.IfNoneMatch, etagAGz)
                }
                assertEquals(HttpStatusCode.OK, swappedGz.status)
                assertEquals("gzip", swappedGz.headers[HttpHeaders.ContentEncoding])
                assertNotEquals(etagAGz, swappedGz.headers[HttpHeaders.ETag])
            }

            // Tampered asset in a manifest directory must fail index verification fast.
            File(dirB, "kodex-web.js").writeText("console.log('v3');")
            assertFailsWith<IllegalArgumentException> {
                CloudWebAssetIndex.load(configB)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    test("no-manifest dev staticDir reads live original files without digest cache or immutable/SW declarations") {
        val devDir = Files.createTempDirectory("kodex-static-dev-test").toFile()
        try {
            val fixedMtime = 318_182_400_000L
            val indexFile = File(devDir, "index.html").apply {
                writeText("<!doctype html><title>Dev</title>")
                setLastModified(fixedMtime)
            }
            val scriptFile = File(devDir, "kodex-web.js").apply {
                writeText("console.log('v1');")
                setLastModified(fixedMtime)
            }
            File(devDir, "sw.js").writeText("// dev sw must not be served")
            val fakeWasmName = "${"a".repeat(64)}.wasm"
            File(devDir, fakeWasmName).writeBytes(byteArrayOf(0, 97, 115, 109))

            val config = CloudBackendServerConfig(staticDir = devDir.absolutePath)
            val index = CloudWebAssetIndex.load(config)
            assertNull(index.release)

            testApplication {
                application { routing { installCloudStaticWebRoutes(config, webAssets = index) } }

                val root = client.get("/")
                assertEquals(HttpStatusCode.OK, root.status)
                assertEquals("no-cache", root.headers[HttpHeaders.CacheControl])
                assertEquals("strict-origin", root.headers["Referrer-Policy"])
                val rootEtag = assertNotNull(root.headers[HttpHeaders.ETag])
                assertEquals("\"${testSha256Hex(indexFile.readBytes())}\"", rootEtag)

                // Query navigation still no-store and bypasses 304.
                val devQuery = client.get("/?device=ABCD-EFGH") { header(HttpHeaders.IfNoneMatch, rootEtag) }
                assertEquals(HttpStatusCode.OK, devQuery.status)
                assertEquals("no-store", devQuery.headers[HttpHeaders.CacheControl])

                // No SW and no immutable declarations in dev mode.
                val sw = client.get("/sw.js")
                assertEquals(HttpStatusCode.NotFound, sw.status)
                assertEquals("no-store", sw.headers[HttpHeaders.CacheControl])

                val wasm = client.get("/$fakeWasmName")
                assertEquals(HttpStatusCode.OK, wasm.status)
                assertEquals("no-cache", wasm.headers[HttpHeaders.CacheControl])

                val hashedQuery = client.get("/kodex-web.js?h=${testSha256Hex(scriptFile.readBytes())}")
                assertEquals(HttpStatusCode.NotFound, hashedQuery.status)
                assertEquals("no-store", hashedQuery.headers[HttpHeaders.CacheControl])

                // Legacy non-h query stays entry no-cache.
                val first = client.get("/kodex-web.js?v=0.10.1") { header(HttpHeaders.AcceptEncoding, "br, gzip") }
                assertEquals(HttpStatusCode.OK, first.status)
                assertNull(first.headers[HttpHeaders.ContentEncoding])
                assertEquals("no-cache", first.headers[HttpHeaders.CacheControl])
                assertEquals("console.log('v1');", first.bodyAsText())
                val firstEtag = assertNotNull(first.headers[HttpHeaders.ETag])

                // Overwrite in place with exact same byte length and identical mtime: must NOT reuse cached digest.
                scriptFile.writeText("console.log('v2');")
                scriptFile.setLastModified(fixedMtime)

                val second = client.get("/kodex-web.js") { header(HttpHeaders.IfNoneMatch, firstEtag) }
                assertEquals(HttpStatusCode.OK, second.status)
                assertEquals("console.log('v2');", second.bodyAsText())
                val secondEtag = assertNotNull(second.headers[HttpHeaders.ETag])
                assertNotEquals(firstEtag, secondEtag)

                val third = client.get("/kodex-web.js") { header(HttpHeaders.IfNoneMatch, secondEtag) }
                assertEquals(HttpStatusCode.NotModified, third.status)
                assertEquals(secondEtag, third.headers[HttpHeaders.ETag])
                assertEquals("no-cache", third.headers[HttpHeaders.CacheControl])
            }
        } finally {
            devDir.deleteRecursively()
        }
    }

    test("bare dev classpath without manifest leaves API routes unaffected and returns 404 no-store for static paths") {
        val bareClassLoader = object : ClassLoader(null) {}
        val emptyIndex = CloudWebAssetIndex.load(CloudBackendServerConfig(), classLoader = bareClassLoader)
        assertNull(emptyIndex.release)

        testApplication {
            application {
                routing {
                    route("/api/v1/ping") {
                        install(NoStoreHeadersPlugin)
                        get { call.respondText("""{"ok":true}""") }
                    }
                    installCloudStaticWebRoutes(CloudBackendServerConfig(), webAssets = emptyIndex)
                }
            }

            val api = client.get("/api/v1/ping")
            assertEquals(HttpStatusCode.OK, api.status)
            assertEquals("no-store", api.headers[HttpHeaders.CacheControl])
            assertEquals("""{"ok":true}""", api.bodyAsText())

            val root = client.get("/")
            assertEquals(HttpStatusCode.NotFound, root.status)
            assertEquals("no-store", root.headers[HttpHeaders.CacheControl])

            val js = client.get("/kodex-web.js")
            assertEquals(HttpStatusCode.NotFound, js.status)
            assertEquals("no-store", js.headers[HttpHeaders.CacheControl])

            val unknownApi = client.get("/api/unknown")
            assertEquals(HttpStatusCode.NotFound, unknownApi.status)
            assertEquals("no-store", unknownApi.headers[HttpHeaders.CacheControl])
        }
    }
}

private data class TestManifestReleaseFixture(
    val release: String,
    val scriptSha: String,
    val wasmPath: String,
    val sqliteWasmPath: String,
)

private fun writeTestManifestRelease(
    dir: File,
    scriptBody: String,
    brSidecarBody: ByteArray,
    gzSidecarBody: ByteArray,
    mtime: Long,
): TestManifestReleaseFixture {
    dir.mkdirs()

    val scriptBytes = scriptBody.toByteArray(Charsets.UTF_8)
    val scriptSha = testSha256Hex(scriptBytes)

    val wasmBytes = byteArrayOf(0, 97, 115, 109, 1, 0, 0, 0) + scriptSha.take(8).toByteArray(Charsets.UTF_8)
    val wasmSha = testSha256Hex(wasmBytes)
    val wasmPath = "$wasmSha.wasm"

    val sqliteWasmBytes = byteArrayOf(0, 97, 115, 109, 1, 0, 0, 0, 42)
    val sqliteWasmSha = testSha256Hex(sqliteWasmBytes)
    val sqliteGroup = testSha256Hex("sqlite3.wasm:$sqliteWasmSha\n".toByteArray(Charsets.UTF_8))
    val sqliteWasmPath = "sqlite/$sqliteGroup/sqlite3.wasm"

    val swBytes = "self.addEventListener('fetch', () => {});".toByteArray(Charsets.UTF_8)
    val swSha = testSha256Hex(swBytes)

    val indexBytes = "<!doctype html><html><body><div data-module=\"./kodex-web.js?h=$scriptSha\"></div></body></html>"
        .toByteArray(Charsets.UTF_8)
    val indexSha = testSha256Hex(indexBytes)

    fun writeWithMtime(relativePath: String, bytes: ByteArray) {
        val file = File(dir, relativePath)
        file.parentFile.mkdirs()
        file.writeBytes(bytes)
        file.setLastModified(mtime)
    }

    writeWithMtime("index.html", indexBytes)
    writeWithMtime("index.html.gz", testGzip(indexBytes))
    writeWithMtime("sw.js", swBytes)
    writeWithMtime("kodex-web.js", scriptBytes)
    writeWithMtime("kodex-web.js.br", brSidecarBody)
    writeWithMtime("kodex-web.js.gz", gzSidecarBody)
    writeWithMtime(wasmPath, wasmBytes)
    writeWithMtime("$wasmPath.br", brSidecarBody)
    writeWithMtime(sqliteWasmPath, sqliteWasmBytes)

    val assets = listOf(
        CloudWebAssetEntry(
            role = "app-script",
            path = "kodex-web.js",
            url = "kodex-web.js?h=$scriptSha",
            sha256 = scriptSha,
            bytes = scriptBytes.size.toLong(),
            mime = "text/javascript",
            policy = "immutable-sw-startup",
        ),
        CloudWebAssetEntry(
            role = "app-wasm",
            path = wasmPath,
            url = wasmPath,
            sha256 = wasmSha,
            bytes = wasmBytes.size.toLong(),
            mime = "application/wasm",
            policy = "immutable-sw-startup",
        ),
        CloudWebAssetEntry(
            role = "service-worker",
            path = "sw.js",
            url = "sw.js",
            sha256 = swSha,
            bytes = swBytes.size.toLong(),
            mime = "text/javascript",
            policy = "entry",
        ),
        CloudWebAssetEntry(
            role = "sqlite-wasm",
            path = sqliteWasmPath,
            url = sqliteWasmPath,
            sha256 = sqliteWasmSha,
            bytes = sqliteWasmBytes.size.toLong(),
            mime = "application/wasm",
            policy = "immutable-http",
        ),
    )

    val templateHash = testSha256Hex("template".toByteArray(Charsets.UTF_8))
    val canonicalModel = buildString {
        append("""{"schema":1,"rendererVersion":"1","protocol":"0.14.2","assets":[""")
        assets.forEachIndexed { idx, a ->
            if (idx > 0) append(',')
            append(
                """{"role":"${a.role}","path":"${a.path}","url":"${a.url}","sha256":"${a.sha256}","bytes":${a.bytes},"mime":"${a.mime}","policy":"${a.policy}"}""",
            )
        }
        append("""],"templateHash":"$templateHash","workerHash":"$swSha"}""")
    }
    val release = testSha256Hex(canonicalModel.toByteArray(Charsets.UTF_8))
    val manifestText = """{"release":"$release","model":$canonicalModel,"indexSha256":"$indexSha"}""" + "\n"
    writeWithMtime("asset-manifest.json", manifestText.toByteArray(Charsets.UTF_8))

    return TestManifestReleaseFixture(
        release = release,
        scriptSha = scriptSha,
        wasmPath = wasmPath,
        sqliteWasmPath = sqliteWasmPath,
    )
}

private fun testSha256Hex(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

private fun testGzip(bytes: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(bytes) }
    return out.toByteArray()
}
