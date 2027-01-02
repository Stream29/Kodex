package io.github.stream29.kodex.app.web.worker

import io.github.stream29.kodex.frontend.webshell.MAX_INDEX_HTML_BYTES
import io.github.stream29.kodex.frontend.webshell.MAX_MANIFEST_BYTES
import io.github.stream29.kodex.frontend.webshell.SHELL_SCHEMA_VERSION
import io.github.stream29.kodex.frontend.webshell.ValidatedWebManifest
import io.github.stream29.kodex.frontend.webshell.WebAssetRecord
import io.github.stream29.kodex.frontend.webshell.WebShellModel
import io.github.stream29.kodex.frontend.webshell.appendBoundedChunk
import io.github.stream29.kodex.frontend.webshell.bytesToHexLower
import io.github.stream29.kodex.frontend.webshell.canonicalAssetUrl
import io.github.stream29.kodex.frontend.webshell.canonicalStaticOrigin
import io.github.stream29.kodex.frontend.webshell.encodeCanonicalModel
import io.github.stream29.kodex.frontend.webshell.extractEmbeddedManifestRelease
import io.github.stream29.kodex.frontend.webshell.isHex64
import io.github.stream29.kodex.frontend.webshell.isSwCacheableAsset
import io.github.stream29.kodex.frontend.webshell.isValidMermaidEngineAsset
import io.github.stream29.kodex.frontend.webshell.mimeMatches
import io.github.stream29.kodex.frontend.webshell.validateManifestStructure
import io.github.stream29.kodex.frontend.webshell.verifyManifestReleaseDigest
import kotlin.js.JSON
import kotlin.js.Json
import kotlin.js.Promise
import kotlin.js.json
import kotlin.js.jsTypeOf
import kotlin.js.unsafeCast

internal const val MANIFEST_FETCH_TIMEOUT_MS: Int = 8_000
internal const val HTML_FETCH_TIMEOUT_MS: Int = 8_000
internal const val ASSET_FETCH_TIMEOUT_MS: Int = 15_000
internal const val MERMAID_OSS_FETCH_TIMEOUT_MS: Int = 4_000
internal const val STAGE_ASSET_CONCURRENCY: Int = 4

private val staticFontRoles: Set<String> = setOf(
    "startup-font-sc", "startup-font-mono-regular", "startup-font-mono-bold",
    "math-font", "symbols-font", "symbols-2-font", "emoji-font", "katex-font",
)
private val staticFontPathRegex: Regex = Regex("^composeResources/\\w[\\w.]*/font/[\\w-]+\\.ttf$")

internal class ShellCaches(val metaCache: SwCache, val objCache: SwCache)
internal class NavAdmissibleSnapshot(val snapshot: ValidatedWebManifest, val htmlBytes: SwUint8Array)
internal class FoundSnapshotAsset(val release: String, val asset: WebAssetRecord)

internal class SwShellStore(
    val scopeUrl: SwUrl,
    val scopeHref: String,
    val scopePath: String,
    val encodedScopeKey: String,
    val objectsCacheName: String,
    val metaCacheName: String,
) {
    val currentKey: String = SwUrl("__kodex_shell__/current", scopeHref).href
    val staticOriginKey: String = SwUrl("__kodex_shell__/static-origin", scopeHref).href
    val snapshotPrefix: String = SwUrl("__kodex_shell__/snapshot/", scopeHref).href

    // Independent of release identity; serialize CacheStorage writes and ignore late, older probes.
    private var staticOriginState: Promise<String?>? = null
    private var manifestSequence: Int = 0
    private var lastOriginSequence: Int = 0

    fun snapshotMetaKey(release: String): String = "${snapshotPrefix}$release/meta"
    fun snapshotHtmlKey(release: String): String = "${snapshotPrefix}$release/index.html"

    fun hasWebCrypto(): Boolean {
        if (SwGlobalThis.isSecureContext != true) return false
        val subtle = SwGlobalThis.crypto?.subtle ?: return false
        return hasJsFunction(subtle, "digest")
    }

    suspend fun sha256Hex(bufferOrBytes: Any): String {
        val subtle = SwGlobalThis.crypto?.subtle ?: error("WebCrypto unavailable")
        val view = SwDataView(subtle.digest("SHA-256", bufferOrBytes).await())
        return bytesToHexLower(ByteArray(view.byteLength) { view.getInt8(it) })
    }

    suspend fun readBoundedBytes(response: SwResponse, maxBytes: Int): SwUint8Array {
        val body = response.body
        if (body == null || !hasJsFunction(body, "getReader")) {
            val buf = response.arrayBuffer().await()
            appendBoundedChunk(0, buf.byteLength, maxBytes)
            return SwUint8Array(buf)
        }
        val reader = body.getReader()
        val chunks = mutableListOf<SwUint8Array>()
        var total = 0
        try {
            while (true) {
                val step = reader.read().await()
                if (step.done == true) break
                val value = step.value
                if (value == null || value.byteLength == 0) continue
                total = appendBoundedChunk(total, value.byteLength, maxBytes)
                chunks.add(value)
            }
        } catch (error: Throwable) {
            runIgnoring { reader.cancel().ignoreErrors() }
            throw error
        } finally {
            runIgnoring { reader.releaseLock() }
        }
        val out = SwUint8Array(total)
        var offset = 0
        for (chunk in chunks) {
            out.set(chunk, offset)
            offset += chunk.byteLength
        }
        return out
    }

    suspend fun validateManifestJson(raw: Any?, requireIndexSha: Boolean = true): ValidatedWebManifest? {
        val obj = asJsObjectOrNull(raw) ?: return null
        val release = obj["release"] as? String
        val rawIndexSha = obj["indexSha256"]
        val indexSha256 = when (rawIndexSha) {
            null -> null
            is String -> rawIndexSha
            else -> return null
        }
        val m = asJsObjectOrNull(obj["model"]) ?: return null
        val schema = parseSafeNonNegativeInt(m["schema"]) ?: return null
        val rendererVersion = m["rendererVersion"] as? String ?: return null
        val protocol = m["protocol"] as? String ?: return null
        val templateHash = m["templateHash"] as? String ?: return null
        val workerHash = m["workerHash"] as? String ?: return null
        val rawAssets = m["assets"]
        if (!SwArray.isArray(rawAssets)) return null
        val items = rawAssets.unsafeCast<Array<Any?>>()
        val assets = ArrayList<WebAssetRecord>(items.size)
        for (item in items) {
            val a = asJsObjectOrNull(item) ?: return null
            assets.add(
                WebAssetRecord(
                    role = a["role"] as? String ?: return null,
                    path = a["path"] as? String ?: return null,
                    url = a["url"] as? String ?: return null,
                    sha256 = a["sha256"] as? String ?: return null,
                    bytes = parseSafePositiveLong(a["bytes"]) ?: return null,
                    mime = a["mime"] as? String ?: return null,
                    policy = a["policy"] as? String ?: return null,
                ),
            )
        }
        val model = WebShellModel(schema, rendererVersion, protocol, assets, templateHash, workerHash)
        val validated = validateManifestStructure(
            release = release, indexSha256 = indexSha256, model = model,
            scopeHref = scopeHref, requireIndexSha = requireIndexSha, requireProtocolVersion = false,
        ) ?: return null
        if (!hasWebCrypto()) return null
        val computed = sha256Hex(SwTextEncoder().encode(encodeCanonicalModel(validated.model)))
        return if (verifyManifestReleaseDigest(validated, computed)) validated else null
    }

    fun modelToJson(model: WebShellModel): Json = json(
        "schema" to model.schema,
        "rendererVersion" to model.rendererVersion,
        "protocol" to model.protocol,
        "assets" to model.assets.map { a ->
            json(
                "role" to a.role, "path" to a.path, "url" to a.url, "sha256" to a.sha256,
                "bytes" to a.bytes.toDouble(), "mime" to a.mime, "policy" to a.policy,
            )
        }.toTypedArray(),
        "templateHash" to model.templateHash,
        "workerHash" to model.workerHash,
    )

    fun readStaticOrigin(): Promise<String?> {
        staticOriginState?.let { return it }
        return swPromise {
            tryOrNull {
                val caches = SwGlobalThis.caches ?: return@tryOrNull null
                val resp = caches.match(staticOriginKey, json("cacheName" to metaCacheName)).await()
                if (resp != null) canonicalStaticOrigin(resp.text().await()) else null
            }
        }.also { staticOriginState = it }
    }

    fun updateStaticOrigin(sequence: Int, value: String?): Promise<String?> {
        if (sequence < lastOriginSequence) return staticOriginState ?: Promise.resolve(null)
        lastOriginSequence = sequence
        val origin = canonicalStaticOrigin(value)
        val prev = staticOriginState ?: Promise.resolve(null)
        return swPromise {
            runIgnoring { prev.await() }
            tryOrNull {
                val meta = (SwGlobalThis.caches ?: return@tryOrNull null).open(metaCacheName).await()
                if (origin != null) meta.put(staticOriginKey, SwResponse(origin)).await()
                else meta.delete(staticOriginKey).await()
                origin
            }
        }.also { staticOriginState = it }
    }

    private suspend fun fetchSameOriginNoStore(url: String, accept: String, signal: SwAbortSignal): SwResponse = fetch(
        url,
        json(
            "method" to "GET", "mode" to "same-origin", "credentials" to "omit", "cache" to "no-store",
            "redirect" to "error", "referrerPolicy" to "strict-origin",
            "headers" to json("Accept" to accept), "signal" to signal,
        ),
    ).await()

    suspend fun fetchFreshManifest(): ValidatedWebManifest? {
        if (!hasWebCrypto()) return null
        val sequence = ++manifestSequence
        val manifestUrl = SwUrl("asset-manifest.json", scopeHref).href
        return withFetchTimeout(MANIFEST_FETCH_TIMEOUT_MS) { signal ->
            val resp = fetchSameOriginNoStore(manifestUrl, "application/json", signal)
            if (resp.status != 200 || resp.redirected == true || resp.type == "opaque" || resp.url != manifestUrl) {
                return@withFetchTimeout null
            }
            updateStaticOrigin(sequence, resp.headers.get("X-Kodex-Static-Origin")).await()
            val bytes = readBoundedBytes(resp, MAX_MANIFEST_BYTES)
            val parsed = JSON.parse<Any?>(SwTextDecoder("utf-8", json("fatal" to true)).decode(bytes))
            validateManifestJson(parsed, requireIndexSha = true)
        }
    }

    suspend fun fetchVerifiedIndexHtml(expectedRelease: String, expectedIndexSha256: String): SwUint8Array? {
        if (!hasWebCrypto()) return null
        val indexUrl = SwUrl("./", scopeHref).href
        return withFetchTimeout(HTML_FETCH_TIMEOUT_MS) { signal ->
            val resp = fetchSameOriginNoStore(indexUrl, "text/html", signal)
            if (resp.ok != true || resp.status != 200 || resp.redirected == true || resp.type == "opaque") {
                return@withFetchTimeout null
            }
            if (!mimeMatches(resp.headers.get("Content-Type"), "text/html")) return@withFetchTimeout null
            val htmlBytes = readBoundedBytes(resp, MAX_INDEX_HTML_BYTES)
            if (sha256Hex(htmlBytes) != expectedIndexSha256) return@withFetchTimeout null
            val htmlText = SwTextDecoder("utf-8", json("fatal" to true)).decode(htmlBytes)
            if (extractEmbeddedManifestRelease(htmlText) == expectedRelease) htmlBytes else null
        }
    }

    fun freshJsonResponse(payload: Json): SwResponse = SwResponse(
        JSON.stringify(payload),
        json("status" to 200, "headers" to json("Content-Type" to "application/json; charset=utf-8", "Cache-Control" to "no-store")),
    )

    fun freshHtmlResponse(htmlBytes: SwUint8Array, release: String): SwResponse = SwResponse(
        htmlBytes,
        json("status" to 200, "headers" to json("Content-Type" to "text/html; charset=utf-8", "Cache-Control" to "no-cache", "X-Kodex-Shell-Snapshot" to release)),
    )

    fun offlineRetryPageResponse(): SwResponse {
        val html = "<!doctype html>\n<html lang=\"en\">\n<head>\n" +
            "    <meta charset=\"UTF-8\">\n" +
            "    <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n" +
            "    <meta name=\"color-scheme\" content=\"light dark\">\n" +
            "    <title>Kodex - Offline</title>\n    <style>\n" +
            "        html, body { height: 100%; margin: 0; font: 1rem/1.5 system-ui, -apple-system, sans-serif; color-scheme: light dark; background: light-dark(#F9F9FF, #111318); color: light-dark(#191C20, #E1E2E9); display: grid; align-items: start; padding: 3rem 1rem; box-sizing: border-box; }\n" +
            "        .card { max-width: 26rem; width: 100%; margin: 0 auto; padding: 1.5rem; border-radius: 10px; border: 1px solid light-dark(#C4C6D0, #44474F); background: light-dark(#F3F3FA, #191C23); }\n" +
            "        h1 { margin: 0 0 .75rem; font-size: 1.35rem; }\n" +
            "        p { margin: 0 0 1rem; font-size: .925rem; color: light-dark(#44474E, #C4C6D0); }\n" +
            "        button { border: 1px solid transparent; border-radius: 6px; padding: .55rem .9rem; font: inherit; font-weight: 600; background: light-dark(#2E5DA8, #AEC6FF); color: light-dark(#FFFFFF, #002E69); cursor: pointer; }\n" +
            "    </style>\n</head>\n<body>\n    <main class=\"card\" role=\"alert\">\n" +
            "        <h1>Kodex is offline</h1>\n" +
            "        <p id=\"offline-status\">Cannot reach the Kodex server and no verified static shell snapshot is available yet.</p>\n" +
            "        <button id=\"offline-retry\" type=\"button\">Try again</button>\n" +
            "    </main>\n    <script>" + OfflineRecoveryBootScript + "</script>\n</body>\n</html>"
        return SwResponse(
            html,
            json("status" to 503, "headers" to json("Content-Type" to "text/html; charset=utf-8", "Cache-Control" to "no-store", "X-Kodex-Shell-Offline" to "1")),
        )
    }

    fun verifiedObjectResponse(asset: WebAssetRecord, bytesOrBuffer: Any, byteLength: Int): SwResponse = SwResponse(
        bytesOrBuffer,
        json("headers" to json("Content-Type" to asset.mime, "Content-Length" to byteLength.toString(), "Cache-Control" to "public, max-age=31536000, immutable")),
    )

    suspend fun openShellCachesIfExist(): ShellCaches? {
        val caches = SwGlobalThis.caches ?: return null
        if (!hasJsFunction(caches, "has")) return null
        val checks = Promise.all(arrayOf(caches.has(metaCacheName), caches.has(objectsCacheName))).await()
        if (!checks[0] || !checks[1]) return null
        val opened = Promise.all(arrayOf(caches.open(metaCacheName), caches.open(objectsCacheName))).await()
        return ShellCaches(opened[0], opened[1])
    }

    suspend fun openShellCachesForWrite(): ShellCaches {
        val caches = SwGlobalThis.caches ?: error("CacheStorage unavailable")
        val opened = Promise.all(arrayOf(caches.open(metaCacheName), caches.open(objectsCacheName))).await()
        return ShellCaches(opened[0], opened[1])
    }

    suspend fun readCurrentRelease(metaCache: SwCache): String? {
        val resp = metaCache.match(currentKey).await() ?: return null
        return tryOrNull {
            val parsed = asJsObjectOrNull(resp.json().await()) ?: return@tryOrNull null
            val rel = parsed["release"] as? String
            if (parseSafeNonNegativeInt(parsed["schema"]) == SHELL_SCHEMA_VERSION && isHex64(rel)) rel else null
        }
    }

    suspend fun readSnapshotMeta(metaCache: SwCache, release: String): ValidatedWebManifest? {
        if (!isHex64(release)) return null
        val resp = metaCache.match(snapshotMetaKey(release)).await() ?: return null
        return tryOrNull {
            val parsed = asJsObjectOrNull(resp.json().await()) ?: return@tryOrNull null
            if (parseSafeNonNegativeInt(parsed["schema"]) != SHELL_SCHEMA_VERSION || parsed["release"] != release) {
                return@tryOrNull null
            }
            validateManifestJson(parsed, requireIndexSha = true)
        }
    }

    suspend fun listSnapshotReleases(metaCache: SwCache): Set<String> {
        val releases = mutableSetOf<String>()
        for (req in metaCache.keys().await()) {
            if (!req.url.startsWith(snapshotPrefix)) continue
            val rest = req.url.substring(snapshotPrefix.length)
            val slash = rest.indexOf('/')
            if (slash > 0) rest.substring(0, slash).takeIf(::isHex64)?.let(releases::add)
        }
        return releases
    }

    suspend fun checkNavAdmissible(metaCache: SwCache, objCache: SwCache, release: String): NavAdmissibleSnapshot? {
        if (!hasWebCrypto()) return null
        val snapshot = readSnapshotMeta(metaCache, release) ?: return null
        val expectedIndexSha = snapshot.indexSha256 ?: return null
        val htmlResp = metaCache.match(snapshotHtmlKey(release)).await() ?: return null
        val htmlBytes = SwUint8Array(htmlResp.arrayBuffer().await())
        if (sha256Hex(htmlBytes) != expectedIndexSha) return null
        val htmlText = SwTextDecoder("utf-8", json("fatal" to true)).decode(htmlBytes)
        if (extractEmbeddedManifestRelease(htmlText) != release) return null
        if (!allStartupAssetsPresent(objCache, snapshot.startupAssets)) return null
        return NavAdmissibleSnapshot(snapshot, htmlBytes)
    }

    suspend fun allStartupAssetsPresent(objCache: SwCache, startupAssets: List<WebAssetRecord>): Boolean {
        val existingKeys = objCache.keys().await().mapTo(mutableSetOf()) { it.url }
        return startupAssets.all { asset -> canonicalAssetUrl(asset.url, scopeHref)?.let { it in existingKeys } == true }
    }

    suspend fun hasStorageHeadroom(neededBytes: Long): Boolean {
        if (neededBytes <= 0L) return true
        return tryOrNull {
            val storage = SwGlobalThis.navigator?.storage
            if (storage == null || !hasJsFunction(storage, "estimate")) return@tryOrNull true
            val est = storage.estimate().await() ?: return@tryOrNull true
            val q = est.quota
            val u = est.usage
            if (jsTypeOf(q) == "number" && jsTypeOf(u) == "number" && q.unsafeCast<Double>() > 0.0) {
                (q.unsafeCast<Double>() - u.unsafeCast<Double>()) >= neededBytes.toDouble()
            } else true
        } ?: true
    }

    fun isStaticObject(asset: WebAssetRecord): Boolean {
        if (!isSwCacheableAsset(asset)) return false
        if (asset.role == "app-wasm" || asset.role == "skiko-wasm") {
            return asset.mime == "application/wasm" && asset.path == "${asset.sha256}.wasm" && asset.url == asset.path
        }
        if (asset.url != "${asset.path}?h=${asset.sha256}") return false
        if (asset.role == "app-script") return asset.path == "kodex-web.js" && asset.mime == "text/javascript"
        if (isValidMermaidEngineAsset(asset)) return true
        return asset.mime == "font/ttf" && staticFontPathRegex.matches(asset.path) && asset.role in staticFontRoles
    }

    suspend fun fetchVerifiedObject(
        canonicalUrl: String,
        asset: WebAssetRecord,
        cacheMode: String,
        firstVisitUncontrolled: Boolean = false,
    ): SwUint8Array {
        if (asset.bytes > Int.MAX_VALUE.toLong()) error("Static asset exceeds supported byte length")
        val expectedBytes = asset.bytes.toInt()
        val origin = if (isStaticObject(asset)) readStaticOrigin().await() else null

        suspend fun download(url: String, mode: String, cache: String, timeoutMs: Int): SwUint8Array =
            withFetchTimeout(timeoutMs) { signal ->
                val resp = fetch(url, json("mode" to mode, "credentials" to "omit", "redirect" to "error", "cache" to cache, "signal" to signal)).await()
                if (resp.status != 200 || resp.redirected == true || resp.type == "opaque" || resp.type == "opaqueredirect" ||
                    resp.url != url || !mimeMatches(resp.headers.get("Content-Type"), asset.mime)
                ) {
                    runIgnoring { resp.body?.takeIf { hasJsFunction(it, "cancel") }?.cancel()?.ignoreErrors() }
                    error("Unexpected static asset response")
                }
                val bytes = readBoundedBytes(resp, expectedBytes)
                if (bytes.byteLength != expectedBytes || sha256Hex(bytes) != asset.sha256) {
                    error("Static asset integrity verification failed")
                }
                bytes
            }

        if (origin != null) {
            val timeout = if (isValidMermaidEngineAsset(asset)) MERMAID_OSS_FETCH_TIMEOUT_MS else ASSET_FETCH_TIMEOUT_MS
            return try {
                download("$origin/web/${asset.sha256}/${asset.path}", "cors", cacheMode, timeout)
            } catch (_: Throwable) {
                download(canonicalUrl, "same-origin", cacheMode, ASSET_FETCH_TIMEOUT_MS)
            }
        }
        val cacheOnly = firstVisitUncontrolled && !isValidMermaidEngineAsset(asset)
        return download(canonicalUrl, "same-origin", if (cacheOnly) "only-if-cached" else cacheMode, ASSET_FETCH_TIMEOUT_MS)
    }
}
