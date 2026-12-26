package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

internal const val KodexWebReleaseHeader: String = "X-Kodex-Web-Release"
internal const val KodexStaticOriginHeader: String = "X-Kodex-Static-Origin"
internal const val WebAssetManifestPath: String = "asset-manifest.json"

private val webAssetsLogger = KotlinLogging.logger {}
private val ApplicationCall.staticRouteLabel: String get() = "${request.httpMethod.value} /{path...}"

private const val IndexHtmlPath: String = "index.html"
private const val ServiceWorkerPath: String = "sw.js"
private const val ClasspathWebRootPrefix: String = "static/web"
private const val ManifestSchemaVersion: Int = 1

private const val CacheControlNoCache: String = "no-cache"
private const val CacheControlNoStore: String = "no-store"
private const val CacheControlImmutable: String = "public, max-age=31536000, immutable"
private const val VaryAcceptEncoding: String = "Accept-Encoding"
private const val ReferrerPolicyHeader: String = "Referrer-Policy"
private const val EntryReferrerPolicy: String = "strict-origin"

private val Hex64Regex = Regex("^[0-9a-f]{64}$")
private val RootWasmImmutableRegex = Regex("^[0-9a-f]{64}\\.wasm$")
private val SqliteGroupImmutableRegex = Regex("^sqlite/[0-9a-f]{64}/[^/]+$")
private val HttpTokenRegex = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")

private val ManifestJson: Json = Json {
    ignoreUnknownKeys = false
}

@Serializable
internal data class CloudWebAssetEntry(
    val role: String,
    val path: String,
    val url: String,
    val sha256: String,
    val bytes: Long,
    val mime: String,
    val policy: String,
)

@Serializable
internal data class CloudWebShellModel(
    val schema: Int,
    val rendererVersion: String,
    val protocol: String,
    val assets: List<CloudWebAssetEntry>,
    val templateHash: String,
    val workerHash: String,
)

@Serializable
internal data class CloudWebAssetManifest(
    val release: String,
    val model: CloudWebShellModel,
    val indexSha256: String,
)

internal enum class CloudWebContentEncoding(
    val headerValue: String?,
    val suffix: String,
    val tieBreakPriority: Int,
) {
    Brotli(headerValue = "br", suffix = ".br", tieBreakPriority = 3),
    Gzip(headerValue = "gzip", suffix = ".gz", tieBreakPriority = 2),
    Identity(headerValue = null, suffix = "", tieBreakPriority = 1),
}

internal sealed interface CloudWebAssetIndex {
    val release: String?

    fun lookup(logicalPath: String): CloudWebAssetLookup?

    companion object {
        fun load(
            config: CloudBackendServerConfig,
            classLoader: ClassLoader = defaultWebAssetClassLoader(),
        ): CloudWebAssetIndex {
            val configuredStaticDir = config.staticDir
            if (configuredStaticDir != null) {
                val rootDir = File(configuredStaticDir)
                require(rootDir.isDirectory) { "Static web directory does not exist: $configuredStaticDir" }
                val source = FileStaticSource(rootDir)
                val manifestFile = File(rootDir, WebAssetManifestPath)
                val manifestGzFile = File(rootDir, "$WebAssetManifestPath${CloudWebContentEncoding.Gzip.suffix}")
                return when {
                    manifestFile.exists() -> {
                        require(manifestFile.isFile) { "Static web manifest is not a regular file: ${manifestFile.path}" }
                        loadManifestIndex(source, manifestFile.readBytes())
                    }
                    manifestGzFile.exists() -> {
                        require(manifestGzFile.isFile) { "Static web manifest is not a regular file: ${manifestGzFile.path}" }
                        val manifestBytes = manifestGzFile.inputStream().buffered().use { raw ->
                            GZIPInputStream(raw).use { it.readBytes() }
                        }
                        loadManifestIndex(source, manifestBytes)
                    }
                    else -> DevDirectoryIndex(source)
                }
            }
            val classpathSource = ClasspathStaticSource(classLoader, ClasspathWebRootPrefix)
            val manifestBytes = readIdentityBytesOrNull(classpathSource, WebAssetManifestPath)
            return if (manifestBytes != null) {
                loadManifestIndex(classpathSource, manifestBytes)
            } else {
                EmptyIndex
            }
        }
    }
}

internal sealed interface StaticCacheKind {
    data object EntryIndex : StaticCacheKind
    data object EntryAsset : StaticCacheKind
    data class QueryHashedImmutable(val expectedSha256: String) : StaticCacheKind
    data object PathFingerprintedImmutable : StaticCacheKind
}

internal sealed interface StaticByteBody {
    class InMemory(val bytes: ByteArray) : StaticByteBody
    class Stream(val open: () -> InputStream) : StaticByteBody
}

internal data class SelectedStaticRepresentation(
    val encoding: CloudWebContentEncoding,
    val contentType: ContentType,
    val contentLength: Long,
    val strongEtag: String,
    val body: StaticByteBody,
)

internal interface CloudWebAssetLookup {
    val cacheKind: StaticCacheKind
    val availableEncodings: Set<CloudWebContentEncoding>
    suspend fun materialize(encoding: CloudWebContentEncoding): SelectedStaticRepresentation?
}

internal fun Routing.installCloudWebAssetsRoutes(webAssets: CloudWebAssetIndex, publicStaticBaseUrl: String?) {
    get("/") { handleCloudStaticWebRequest(call, webAssets, publicStaticBaseUrl, headOnly = false) }
    head("/") { handleCloudStaticWebRequest(call, webAssets, publicStaticBaseUrl, headOnly = true) }
    get("/{path...}") { handleCloudStaticWebRequest(call, webAssets, publicStaticBaseUrl, headOnly = false) }
    head("/{path...}") { handleCloudStaticWebRequest(call, webAssets, publicStaticBaseUrl, headOnly = true) }
}

/**
 * RFC 9110 §12.5.3 content-coding negotiation:
 * 1. Missing Accept-Encoding header defaults to identity.
 * 2. Blank/whitespace-only Accept-Encoding header means no coding desired (identity only).
 * 3. Explicit codings take precedence over `*`; unlisted codings fall back to `*` if present,
 *    otherwise only identity remains acceptable at minimal positive weight below explicit q >= 0.001.
 * 4. Choose highest effective weight > 0 with tie-break `br > gzip > identity`; return null (-> 406)
 *    only when every physically available representation has effective weight 0.
 */
internal fun negotiateContentEncoding(
    acceptEncodingHeaders: List<String>?,
    available: Set<CloudWebContentEncoding>,
): CloudWebContentEncoding? {
    require(available.isNotEmpty()) { "Available representation set must not be empty." }
    if (acceptEncodingHeaders == null || acceptEncodingHeaders.all { it.isBlank() }) {
        return CloudWebContentEncoding.Identity.takeIf { it in available }
    }

    val explicitWeights = HashMap<String, Int>()
    var wildcardWeight: Int? = null
    var sawNonEmptyItem = false

    for (headerValue in acceptEncodingHeaders) {
        for (rawItem in headerValue.split(',')) {
            val trimmed = rawItem.trim()
            if (trimmed.isEmpty()) continue
            sawNonEmptyItem = true
            val parsed = parseAcceptEncodingItem(trimmed) ?: continue
            val scaledWeight = parsed.qMilli * 10
            if (parsed.coding == "*") {
                wildcardWeight = maxOf(wildcardWeight ?: -1, scaledWeight)
            } else {
                explicitWeights[parsed.coding] = maxOf(explicitWeights[parsed.coding] ?: -1, scaledWeight)
            }
        }
    }

    if (!sawNonEmptyItem) {
        return CloudWebContentEncoding.Identity.takeIf { it in available }
    }

    var bestEncoding: CloudWebContentEncoding? = null
    var bestWeight = 0
    for (candidate in available) {
        val token = candidate.headerValue ?: "identity"
        val effectiveWeight = when {
            token in explicitWeights -> explicitWeights.getValue(token)
            wildcardWeight != null -> wildcardWeight
            candidate == CloudWebContentEncoding.Identity -> 1
            else -> 0
        }
        if (effectiveWeight <= 0) continue
        if (bestEncoding == null ||
            effectiveWeight > bestWeight ||
            (effectiveWeight == bestWeight && candidate.tieBreakPriority > bestEncoding.tieBreakPriority)
        ) {
            bestEncoding = candidate
            bestWeight = effectiveWeight
        }
    }
    return bestEncoding
}

internal fun ifNoneMatchMatches(headerValues: List<String>?, currentStrongEtag: String): Boolean {
    if (headerValues.isNullOrEmpty()) return false
    for (raw in headerValues) {
        if (ifNoneMatchHeaderMatches(raw, currentStrongEtag)) return true
    }
    return false
}

private suspend fun handleCloudStaticWebRequest(
    call: ApplicationCall,
    webAssets: CloudWebAssetIndex,
    publicStaticBaseUrl: String?,
    headOnly: Boolean,
) {
    call.trackBusinessDisconnect()
    val rawUri = call.request.uri
    val fragmentIndex = rawUri.indexOf('#')
    val uriWithoutFragment = if (fragmentIndex >= 0) rawUri.substring(0, fragmentIndex) else rawUri
    val queryIndex = uriWithoutFragment.indexOf('?')
    val rawPath = if (queryIndex >= 0) uriWithoutFragment.substring(0, queryIndex) else uriWithoutFragment
    val hasQuery = queryIndex >= 0
    val rawQuery = if (queryIndex >= 0) uriWithoutFragment.substring(queryIndex + 1) else ""

    val parsedPath = parseStaticLogicalPath(rawPath)
    if (parsedPath == null) {
        call.respondStaticStatus(HttpStatusCode.NotFound, varyAcceptEncoding = false)
        return
    }
    val asset = webAssets.lookup(parsedPath.logicalPath)
    if (asset == null) {
        call.respondStaticStatus(HttpStatusCode.NotFound, varyAcceptEncoding = false)
        return
    }

    val query = parseStaticQuery(hasQuery, rawQuery)
    val decision = decideCachePolicy(asset.cacheKind, parsedPath.isEntryNavigation, query)
    if (decision == null) {
        call.respondStaticStatus(HttpStatusCode.NotFound, varyAcceptEncoding = false)
        return
    }

    val encoding = negotiateContentEncoding(
        acceptEncodingHeaders = call.request.headers.getAll(HttpHeaders.AcceptEncoding),
        available = asset.availableEncodings,
    )
    if (encoding == null) {
        call.markHttpRequestClass(HttpRequestClass.Static)
        call.respondStaticStatus(HttpStatusCode.NotAcceptable, varyAcceptEncoding = true)
        return
    }

    val representation = asset.materialize(encoding)
    if (representation == null) {
        call.respondStaticStatus(HttpStatusCode.NotFound, varyAcceptEncoding = false)
        return
    }
    call.markHttpRequestClass(HttpRequestClass.Static)

    if (decision.allowConditional304 &&
        ifNoneMatchMatches(call.request.headers.getAll(HttpHeaders.IfNoneMatch), representation.strongEtag)
    ) {
        val notModifiedHeaders = Headers.build {
            append(HttpHeaders.ETag, representation.strongEtag)
            append(HttpHeaders.CacheControl, decision.cacheControl)
            append(HttpHeaders.Vary, VaryAcceptEncoding)
            if (decision.isEntryNavigation) {
                append(ReferrerPolicyHeader, EntryReferrerPolicy)
            }
        }
        call.respondStaticContent(
            object : OutgoingContent.NoContent() {
                override val status: HttpStatusCode = HttpStatusCode.NotModified
                override val headers: Headers = notModifiedHeaders
            },
        )
        return
    }

    val responseHeaders = Headers.build {
        if (parsedPath.logicalPath == WebAssetManifestPath && publicStaticBaseUrl != null) {
            append(KodexStaticOriginHeader, publicStaticBaseUrl)
        }
        append(HttpHeaders.ETag, representation.strongEtag)
        append(HttpHeaders.CacheControl, decision.cacheControl)
        append(HttpHeaders.Vary, VaryAcceptEncoding)
        representation.encoding.headerValue?.let { coding ->
            append(HttpHeaders.ContentEncoding, coding)
        }
        if (decision.isEntryNavigation) {
            append(ReferrerPolicyHeader, EntryReferrerPolicy)
        }
    }

    if (headOnly) {
        call.respondStaticContent(
            object : OutgoingContent.NoContent() {
                override val status: HttpStatusCode = HttpStatusCode.OK
                override val contentType: ContentType = representation.contentType
                override val contentLength: Long = representation.contentLength
                override val headers: Headers = responseHeaders
            },
        )
        return
    }

    when (val body = representation.body) {
        is StaticByteBody.InMemory -> {
            call.respondStaticContent(
                object : OutgoingContent.ByteArrayContent() {
                    override val status: HttpStatusCode = HttpStatusCode.OK
                    override val contentType: ContentType = representation.contentType
                    override val headers: Headers = responseHeaders
                    override fun bytes(): ByteArray = body.bytes
                },
            )
        }
        is StaticByteBody.Stream -> {
            call.respondAssetStream(
                routeLabel = call.staticRouteLabel,
                logger = webAssetsLogger,
                contentType = representation.contentType,
                open = body.open,
                lengthOf = { representation.contentLength },
            ) {
                responseHeaders.forEach { name, values ->
                    values.forEach { value -> call.response.headers.append(name, value) }
                }
            }
        }
    }
}

private suspend fun ApplicationCall.respondStaticContent(content: OutgoingContent) {
    val routeLabel = staticRouteLabel
    val status = checkNotNull(content.status)
    try {
        respondPureWrite(routeLabel, status, webAssetsLogger) { respond(content) }
    } catch (failure: Exception) {
        finishAssetFailure(routeLabel, webAssetsLogger, failure)
    }
}

private suspend fun ApplicationCall.respondStaticStatus(
    statusCode: HttpStatusCode,
    varyAcceptEncoding: Boolean,
) {
    val responseHeaders = Headers.build {
        append(HttpHeaders.CacheControl, CacheControlNoStore)
        if (varyAcceptEncoding) {
            append(HttpHeaders.Vary, VaryAcceptEncoding)
        }
    }
    respondStaticContent(
        object : OutgoingContent.NoContent() {
            override val status: HttpStatusCode = statusCode
            override val headers: Headers = responseHeaders
        },
    )
}

private data class ParsedStaticPath(
    val logicalPath: String,
    val isEntryNavigation: Boolean,
)

private sealed interface StaticQuery {
    data object None : StaticQuery
    data class ExactSingleH(val hash: String) : StaticQuery
    data object InvalidH : StaticQuery
    data object NonH : StaticQuery
}

private data class CachePolicyDecision(
    val cacheControl: String,
    val allowConditional304: Boolean,
    val isEntryNavigation: Boolean,
)

private fun decideCachePolicy(
    cacheKind: StaticCacheKind,
    isEntryNavigation: Boolean,
    query: StaticQuery,
): CachePolicyDecision? = when (cacheKind) {
    StaticCacheKind.EntryIndex -> when (query) {
        StaticQuery.None -> CachePolicyDecision(
            cacheControl = CacheControlNoCache,
            allowConditional304 = true,
            isEntryNavigation = true,
        )
        StaticQuery.NonH, is StaticQuery.ExactSingleH, StaticQuery.InvalidH -> CachePolicyDecision(
            cacheControl = CacheControlNoStore,
            allowConditional304 = false,
            isEntryNavigation = true,
        )
    }

    StaticCacheKind.EntryAsset -> when (query) {
        StaticQuery.None, StaticQuery.NonH -> CachePolicyDecision(
            cacheControl = CacheControlNoCache,
            allowConditional304 = true,
            isEntryNavigation = isEntryNavigation,
        )
        is StaticQuery.ExactSingleH, StaticQuery.InvalidH -> null
    }

    is StaticCacheKind.QueryHashedImmutable -> when (query) {
        StaticQuery.None, StaticQuery.NonH -> CachePolicyDecision(
            cacheControl = CacheControlNoCache,
            allowConditional304 = true,
            isEntryNavigation = false,
        )
        is StaticQuery.ExactSingleH -> if (query.hash == cacheKind.expectedSha256) {
            CachePolicyDecision(
                cacheControl = CacheControlImmutable,
                allowConditional304 = true,
                isEntryNavigation = false,
            )
        } else {
            null
        }
        StaticQuery.InvalidH -> null
    }

    StaticCacheKind.PathFingerprintedImmutable -> when (query) {
        StaticQuery.None -> CachePolicyDecision(
            cacheControl = CacheControlImmutable,
            allowConditional304 = true,
            isEntryNavigation = false,
        )
        StaticQuery.NonH, is StaticQuery.ExactSingleH, StaticQuery.InvalidH -> null
    }
}

private fun parseStaticLogicalPath(rawPath: String): ParsedStaticPath? {
    // Ktor's Url.fullPath omits the leading slash for root query URLs (e.g. "/?device=..." -> "?device=..."),
    // matching SegmentedPath.parse("") == emptyList(). Normalize empty rawPath to "/" so root queries resolve to index.html.
    val normalizedPath = if (rawPath.isEmpty()) "/" else rawPath
    if (!normalizedPath.startsWith("/")) return null
    if (!isStaticWebPath(normalizedPath)) return null
    if (normalizedPath == "/" || normalizedPath == "/invite") {
        return ParsedStaticPath(logicalPath = IndexHtmlPath, isEntryNavigation = true)
    }
    val rawRelative = normalizedPath.substring(1)
    if (rawRelative.isEmpty() || rawRelative.endsWith("/") || '\\' in rawRelative || '\u0000' in rawRelative) {
        return null
    }
    val rawSegments = rawRelative.split('/')
    val decodedSegments = ArrayList<String>(rawSegments.size)
    for (rawSegment in rawSegments) {
        if (rawSegment.isEmpty() || rawSegment == "." || rawSegment == "..") return null
        val decoded = decodePercentUtf8(rawSegment, plusAsSpace = false) ?: return null
        if (decoded.isEmpty() || decoded == "." || decoded == "..") return null
        if ('/' in decoded || '\\' in decoded || '\u0000' in decoded || '?' in decoded || '#' in decoded) {
            return null
        }
        decodedSegments += decoded
    }
    val logicalPath = decodedSegments.joinToString("/")
    if (!isStaticWebPath("/$logicalPath")) return null
    if (logicalPath.endsWith(".br", ignoreCase = true) || logicalPath.endsWith(".gz", ignoreCase = true)) {
        return null
    }
    return ParsedStaticPath(
        logicalPath = logicalPath,
        isEntryNavigation = logicalPath == IndexHtmlPath,
    )
}

private fun parseStaticQuery(hasQuery: Boolean, rawQuery: String): StaticQuery {
    if (!hasQuery) return StaticQuery.None
    if (rawQuery.isEmpty()) return StaticQuery.NonH
    val parts = rawQuery.split('&')
    var hasHKey = false
    for (part in parts) {
        val eq = part.indexOf('=')
        val rawKey = if (eq >= 0) part.substring(0, eq) else part
        if (rawKey == "h" || decodePercentUtf8(rawKey, plusAsSpace = true) == "h") {
            hasHKey = true
            break
        }
    }
    if (!hasHKey) return StaticQuery.NonH
    if (parts.size != 1) return StaticQuery.InvalidH
    val single = parts[0]
    if (!single.startsWith("h=")) return StaticQuery.InvalidH
    val value = single.substring(2)
    return if (Hex64Regex.matches(value)) StaticQuery.ExactSingleH(value) else StaticQuery.InvalidH
}

private fun decodePercentUtf8(raw: String, plusAsSpace: Boolean): String? {
    if ('%' !in raw && (!plusAsSpace || '+' !in raw)) return raw
    val out = ByteArrayOutputStream(raw.length)
    var index = 0
    while (index < raw.length) {
        val ch = raw[index]
        when {
            ch == '%' -> {
                if (index + 2 >= raw.length) return null
                val hi = hexDigit(raw[index + 1]) ?: return null
                val lo = hexDigit(raw[index + 2]) ?: return null
                out.write((hi shl 4) or lo)
                index += 3
            }
            plusAsSpace && ch == '+' -> {
                out.write(' '.code)
                index++
            }
            else -> {
                val utf8 = ch.toString().toByteArray(Charsets.UTF_8)
                out.write(utf8, 0, utf8.size)
                index++
            }
        }
    }
    return out.toByteArray().toString(Charsets.UTF_8)
}

private fun hexDigit(ch: Char): Int? = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> null
}

private data class ParsedAcceptEncodingItem(
    val coding: String,
    val qMilli: Int,
)

private fun parseAcceptEncodingItem(item: String): ParsedAcceptEncodingItem? {
    val parts = item.split(';')
    val rawCoding = parts[0].trim().lowercase(Locale.ROOT)
    if (rawCoding != "*" && !HttpTokenRegex.matches(rawCoding)) return null
    val normalizedCoding = if (rawCoding == "x-gzip") "gzip" else rawCoding
    var qMilli: Int? = null
    for (paramIndex in 1 until parts.size) {
        val param = parts[paramIndex].trim()
        if (param.isEmpty()) return null
        val eq = param.indexOf('=')
        if (eq <= 0) return null
        val name = param.substring(0, eq).trim().lowercase(Locale.ROOT)
        val value = param.substring(eq + 1).trim()
        if (name == "q") {
            if (qMilli != null) return null
            qMilli = parseQValueMilli(value) ?: return null
        }
    }
    return ParsedAcceptEncodingItem(normalizedCoding, qMilli ?: 1000)
}

private fun parseQValueMilli(raw: String): Int? {
    if (raw.isEmpty()) return null
    return when (raw[0]) {
        '0' -> {
            if (raw.length == 1) return 0
            if (raw[1] != '.' || raw.length > 5) return null
            val frac = raw.substring(2)
            if (frac.any { it !in '0'..'9' }) return null
            when (frac.length) {
                0 -> 0
                1 -> frac.toInt() * 100
                2 -> frac.toInt() * 10
                3 -> frac.toInt()
                else -> null
            }
        }
        '1' -> {
            if (raw.length == 1) return 1000
            if (raw[1] != '.' || raw.length > 5) return null
            val frac = raw.substring(2)
            if (frac.any { it != '0' }) return null
            1000
        }
        else -> null
    }
}

private fun ifNoneMatchHeaderMatches(header: String, currentStrongEtag: String): Boolean {
    var index = 0
    val len = header.length
    while (index < len) {
        while (index < len && (header[index] == ' ' || header[index] == '\t' || header[index] == ',')) {
            index++
        }
        if (index >= len) break
        if (header[index] == '*') {
            index++
            while (index < len && (header[index] == ' ' || header[index] == '\t')) index++
            if (index == len || header[index] == ',') return true
            while (index < len && header[index] != ',') index++
            continue
        }
        if (index + 2 <= len && header[index] == 'W' && header[index + 1] == '/') {
            index += 2
        }
        if (index >= len || header[index] != '"') {
            while (index < len && header[index] != ',') index++
            continue
        }
        val quoteStart = index
        index++
        while (index < len && header[index] != '"') {
            index++
        }
        if (index >= len) break
        val quoteEnd = index + 1
        index = quoteEnd
        val opaqueTag = header.substring(quoteStart, quoteEnd)
        if (opaqueTag == currentStrongEtag) return true
    }
    return false
}

private interface StaticAssetSource {
    fun exists(relativePath: String): Boolean
    fun openStream(relativePath: String): InputStream?
    fun readBytesOrNull(relativePath: String): ByteArray?
}

private class FileStaticSource(private val rootDir: File) : StaticAssetSource {
    private val canonicalRoot: Path = rootDir.canonicalFile.toPath()

    fun resolveSafeFile(relativePath: String): File? {
        val candidate = rootDir.toPath().resolve(relativePath).normalize().toFile()
        if (!candidate.isFile) return null
        val canonical = runCatching { candidate.canonicalFile.toPath() }.getOrNull() ?: return null
        if (!canonical.startsWith(canonicalRoot)) return null
        return candidate
    }

    override fun exists(relativePath: String): Boolean = resolveSafeFile(relativePath) != null

    override fun openStream(relativePath: String): InputStream? = resolveSafeFile(relativePath)?.inputStream()

    override fun readBytesOrNull(relativePath: String): ByteArray? = resolveSafeFile(relativePath)?.readBytes()
}

private class ClasspathStaticSource(
    private val classLoader: ClassLoader,
    private val prefix: String,
) : StaticAssetSource {
    private fun resourcePath(relativePath: String): String = "$prefix/$relativePath"

    override fun exists(relativePath: String): Boolean {
        val url = classLoader.getResource(resourcePath(relativePath)) ?: return false
        return if (url.protocol == "file") {
            runCatching { File(url.toURI()).isFile }.getOrDefault(false)
        } else {
            true
        }
    }

    override fun openStream(relativePath: String): InputStream? {
        if (!exists(relativePath)) return null
        return classLoader.getResourceAsStream(resourcePath(relativePath))
    }

    override fun readBytesOrNull(relativePath: String): ByteArray? = openStream(relativePath)?.use { it.readBytes() }
}

private data class RepresentationDigest(
    val bytes: Long,
    val sha256: String,
)

private data object EmptyIndex : CloudWebAssetIndex {
    override val release: String? = null
    override fun lookup(logicalPath: String): CloudWebAssetLookup? = null
}

private class DevDirectoryIndex(private val source: FileStaticSource) : CloudWebAssetIndex {
    override val release: String? = null

    override fun lookup(logicalPath: String): CloudWebAssetLookup? {
        if (logicalPath == ServiceWorkerPath || logicalPath == WebAssetManifestPath) return null
        val file = source.resolveSafeFile(logicalPath) ?: return null
        val cacheKind = if (logicalPath == IndexHtmlPath) StaticCacheKind.EntryIndex else StaticCacheKind.EntryAsset
        val contentType = contentTypeForFilename(logicalPath)
        return object : CloudWebAssetLookup {
            override val cacheKind: StaticCacheKind = cacheKind
            override val availableEncodings: Set<CloudWebContentEncoding> = setOf(CloudWebContentEncoding.Identity)

            override suspend fun materialize(encoding: CloudWebContentEncoding): SelectedStaticRepresentation? {
                if (encoding != CloudWebContentEncoding.Identity) return null
                return withContext(Dispatchers.IO) {
                    val bytes = runCatching { file.takeIf(File::isFile)?.readBytes() }.getOrNull() ?: return@withContext null
                    val sha = sha256HexBytes(bytes)
                    SelectedStaticRepresentation(
                        encoding = CloudWebContentEncoding.Identity,
                        contentType = contentType,
                        contentLength = bytes.size.toLong(),
                        strongEtag = "\"$sha\"",
                        body = StaticByteBody.InMemory(bytes),
                    )
                }
            }
        }
    }
}

private class ManifestIndex(
    override val release: String,
    private val source: StaticAssetSource,
    private val entries: Map<String, IndexedAssetEntry>,
) : CloudWebAssetIndex {
    private val representationDigests = ConcurrentHashMap<String, RepresentationDigest>()

    override fun lookup(logicalPath: String): CloudWebAssetLookup? {
        val entry = entries[logicalPath] ?: return null
        return object : CloudWebAssetLookup {
            override val cacheKind: StaticCacheKind = entry.cacheKind
            override val availableEncodings: Set<CloudWebContentEncoding> = entry.availableEncodings

            override suspend fun materialize(encoding: CloudWebContentEncoding): SelectedStaticRepresentation? {
                if (encoding !in entry.availableEncodings) return null
                if (encoding == CloudWebContentEncoding.Identity) {
                    return SelectedStaticRepresentation(
                        encoding = encoding,
                        contentType = entry.contentType,
                        contentLength = entry.identityDigest.bytes,
                        strongEtag = "\"${entry.identityDigest.sha256}\"",
                        body = StaticByteBody.Stream {
                            checkNotNull(openIdentityStream(source, entry.path)) {
                                "Static web identity representation disappeared after index verification: ${entry.path}"
                            }
                        },
                    )
                }
                val representationPath = "${entry.path}${encoding.suffix}"
                val digest = representationDigests[representationPath] ?: withContext(Dispatchers.IO) {
                    val computed = source.openStream(representationPath)?.use(::digestStream)
                        ?: return@withContext null
                    representationDigests.putIfAbsent(representationPath, computed) ?: computed
                } ?: return null
                return SelectedStaticRepresentation(
                    encoding = encoding,
                    contentType = entry.contentType,
                    contentLength = digest.bytes,
                    strongEtag = "\"${digest.sha256}\"",
                    body = StaticByteBody.Stream {
                        checkNotNull(source.openStream(representationPath)) {
                            "Static web representation disappeared after index verification: $representationPath"
                        }
                    },
                )
            }
        }
    }
}

private data class IndexedAssetEntry(
    val path: String,
    val contentType: ContentType,
    val cacheKind: StaticCacheKind,
    val availableEncodings: Set<CloudWebContentEncoding>,
    val identityDigest: RepresentationDigest,
)

private fun loadManifestIndex(source: StaticAssetSource, manifestBytes: ByteArray): ManifestIndex {
    val manifest = ManifestJson.decodeFromString<CloudWebAssetManifest>(manifestBytes.toString(Charsets.UTF_8))
    require(Hex64Regex.matches(manifest.release)) { "Invalid manifest release digest: '${manifest.release}'" }
    require(Hex64Regex.matches(manifest.indexSha256)) { "Invalid manifest indexSha256: '${manifest.indexSha256}'" }

    val model = manifest.model
    require(model.schema == ManifestSchemaVersion) { "Unsupported web asset manifest schema: ${model.schema}" }
    require(model.rendererVersion.isNotBlank()) { "Manifest rendererVersion must not be blank." }
    require(model.protocol.isNotBlank()) { "Manifest protocol must not be blank." }
    require(Hex64Regex.matches(model.templateHash)) { "Invalid manifest templateHash: '${model.templateHash}'" }
    require(Hex64Regex.matches(model.workerHash)) { "Invalid manifest workerHash: '${model.workerHash}'" }
    require(model.assets.isNotEmpty()) { "Manifest assets list must not be empty." }

    val seenPaths = HashSet<String>(model.assets.size)
    var previous: CloudWebAssetEntry? = null
    val entries = LinkedHashMap<String, IndexedAssetEntry>(model.assets.size + 2)

    for (asset in model.assets) {
        require(asset.role.isNotBlank()) { "Manifest asset role must not be blank." }
        validateManifestRelativePath(asset.path)
        require(asset.path != IndexHtmlPath && asset.path != WebAssetManifestPath) {
            "Manifest assets must not declare reserved root file: '${asset.path}'"
        }
        require(seenPaths.add(asset.path)) { "Duplicate asset path in manifest: '${asset.path}'" }
        require(Hex64Regex.matches(asset.sha256)) { "Invalid asset sha256 for '${asset.path}'" }
        require(asset.bytes > 0L) { "Asset byte count must be positive for '${asset.path}'" }
        require(asset.mime.isNotBlank()) { "Asset mime must not be blank for '${asset.path}'" }

        if (previous != null) {
            val roleCmp = compareUtf8(previous.role, asset.role)
            val orderCmp = if (roleCmp != 0) roleCmp else compareUtf8(previous.path, asset.path)
            require(orderCmp < 0) {
                "Manifest assets are not strictly sorted by UTF-8 (role, path): '${previous.role}:${previous.path}' >= '${asset.role}:${asset.path}'"
            }
        }
        previous = asset

        val cacheKind = classifyManifestAsset(asset)
        val actualDigest = openIdentityStream(source, asset.path)?.use(::digestStream)
            ?: error("Manifest asset is missing from static source: '${asset.path}'")
        require(actualDigest.bytes == asset.bytes && actualDigest.sha256 == asset.sha256) {
            "Manifest digest mismatch for '${asset.path}': expected (${asset.bytes}, ${asset.sha256}), got (${actualDigest.bytes}, ${actualDigest.sha256})"
        }
        entries[asset.path] = IndexedAssetEntry(
            path = asset.path,
            contentType = contentTypeFromMime(asset.mime, asset.path),
            cacheKind = cacheKind,
            availableEncodings = discoverAvailableEncodings(source, asset.path),
            identityDigest = actualDigest,
        )
    }

    val canonicalModelJson = encodeCanonicalWebShellModel(model)
    val computedRelease = sha256HexBytes(canonicalModelJson.toByteArray(Charsets.UTF_8))
    require(computedRelease == manifest.release) {
        "Manifest release digest mismatch: expected $computedRelease, got ${manifest.release}"
    }

    val indexDigest = openIdentityStream(source, IndexHtmlPath)?.use(::digestStream)
        ?: error("Missing required $IndexHtmlPath in static web source.")
    require(indexDigest.sha256 == manifest.indexSha256) {
        "$IndexHtmlPath SHA-256 mismatch: expected ${manifest.indexSha256}, got ${indexDigest.sha256}"
    }
    entries[IndexHtmlPath] = IndexedAssetEntry(
        path = IndexHtmlPath,
        contentType = ContentType.Text.Html.withParameter("charset", "utf-8"),
        cacheKind = StaticCacheKind.EntryIndex,
        availableEncodings = discoverAvailableEncodings(source, IndexHtmlPath),
        identityDigest = indexDigest,
    )

    val manifestDigest = RepresentationDigest(
        bytes = manifestBytes.size.toLong(),
        sha256 = sha256HexBytes(manifestBytes),
    )
    entries[WebAssetManifestPath] = IndexedAssetEntry(
        path = WebAssetManifestPath,
        contentType = ContentType.Application.Json,
        cacheKind = StaticCacheKind.EntryAsset,
        availableEncodings = discoverAvailableEncodings(source, WebAssetManifestPath),
        identityDigest = manifestDigest,
    )

    return ManifestIndex(
        release = manifest.release,
        source = source,
        entries = entries,
    )
}

private fun classifyManifestAsset(asset: CloudWebAssetEntry): StaticCacheKind = when (asset.policy) {
    "entry" -> {
        require(asset.url == asset.path) {
            "Entry asset '${asset.path}' must have url == path, got '${asset.url}'"
        }
        StaticCacheKind.EntryAsset
    }
    "immutable-sw-startup", "immutable-sw-lazy", "immutable-http" -> when (asset.url) {
        "${asset.path}?h=${asset.sha256}" -> StaticCacheKind.QueryHashedImmutable(asset.sha256)
        asset.path -> {
            require(
                RootWasmImmutableRegex.matches(asset.path) || SqliteGroupImmutableRegex.matches(asset.path),
            ) {
                "Path-fingerprinted immutable asset has non-fingerprinted path: '${asset.path}'"
            }
            StaticCacheKind.PathFingerprintedImmutable
        }
        else -> error("Invalid immutable asset url '${asset.url}' for path '${asset.path}'")
    }
    else -> error("Unsupported manifest asset policy '${asset.policy}' for '${asset.path}'")
}

private fun openIdentityStream(source: StaticAssetSource, path: String): InputStream? {
    source.openStream(path)?.let { return it }
    val gzipPath = "$path${CloudWebContentEncoding.Gzip.suffix}"
    val compressed = source.openStream(gzipPath) ?: return null
    return try {
        GZIPInputStream(compressed.buffered())
    } catch (failure: Throwable) {
        try {
            compressed.close()
        } catch (closeFailure: Exception) {
            failure.addSuppressed(closeFailure)
        }
        throw failure
    }
}

private fun readIdentityBytesOrNull(source: StaticAssetSource, path: String): ByteArray? =
    openIdentityStream(source, path)?.use { it.readBytes() }

private fun discoverAvailableEncodings(
    source: StaticAssetSource,
    path: String,
): Set<CloudWebContentEncoding> = buildSet {
    val hasGzip = source.exists("$path${CloudWebContentEncoding.Gzip.suffix}")
    if (source.exists(path) || hasGzip) {
        add(CloudWebContentEncoding.Identity)
    }
    if (hasGzip) {
        add(CloudWebContentEncoding.Gzip)
    }
    if (source.exists("$path${CloudWebContentEncoding.Brotli.suffix}")) {
        add(CloudWebContentEncoding.Brotli)
    }
}

private fun validateManifestRelativePath(path: String) {
    require(path.isNotEmpty() && !path.startsWith("/") && !path.endsWith("/")) {
        "Invalid relative asset path in manifest: '$path'"
    }
    require('\\' !in path && '?' !in path && '#' !in path && '\u0000' !in path) {
        "Unsafe character in manifest asset path: '$path'"
    }
    require(!path.endsWith(".br", ignoreCase = true) && !path.endsWith(".gz", ignoreCase = true)) {
        "Manifest must not declare compressed sidecar as logical asset path: '$path'"
    }
    val segments = path.split('/')
    require(segments.none { it.isEmpty() || it == "." || it == ".." }) {
        "Out-of-bounds segment in manifest asset path: '$path'"
    }
}

private fun compareUtf8(left: String, right: String): Int {
    val a = left.toByteArray(Charsets.UTF_8)
    val b = right.toByteArray(Charsets.UTF_8)
    val minLen = minOf(a.size, b.size)
    for (index in 0 until minLen) {
        val diff = (a[index].toInt() and 0xFF) - (b[index].toInt() and 0xFF)
        if (diff != 0) return diff
    }
    return a.size - b.size
}

private fun encodeCanonicalWebShellModel(model: CloudWebShellModel): String = buildString {
    append('{')
    append("\"schema\":").append(model.schema)
    append(",\"rendererVersion\":").append(encodeJsonString(model.rendererVersion))
    append(",\"protocol\":").append(encodeJsonString(model.protocol))
    append(",\"assets\":[")
    model.assets.forEachIndexed { index, asset ->
        if (index > 0) append(',')
        append('{')
        append("\"role\":").append(encodeJsonString(asset.role))
        append(",\"path\":").append(encodeJsonString(asset.path))
        append(",\"url\":").append(encodeJsonString(asset.url))
        append(",\"sha256\":").append(encodeJsonString(asset.sha256))
        append(",\"bytes\":").append(asset.bytes)
        append(",\"mime\":").append(encodeJsonString(asset.mime))
        append(",\"policy\":").append(encodeJsonString(asset.policy))
        append('}')
    }
    append(']')
    append(",\"templateHash\":").append(encodeJsonString(model.templateHash))
    append(",\"workerHash\":").append(encodeJsonString(model.workerHash))
    append('}')
}

private fun encodeJsonString(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            } else {
                append(ch)
            }
        }
    }
    append('"')
}

private fun contentTypeFromMime(mime: String, path: String): ContentType =
    when (mime.trim().lowercase(Locale.ROOT)) {
        "application/wasm" -> ApplicationWasm
        "font/ttf" -> ContentType.Font.Ttf
        "application/json" -> ContentType.Application.Json
        "text/javascript", "application/javascript" -> ContentType.Text.JavaScript.withParameter("charset", "utf-8")
        "text/css" -> ContentType.Text.CSS.withParameter("charset", "utf-8")
        "text/html" -> ContentType.Text.Html.withParameter("charset", "utf-8")
        "text/plain" -> ContentType.Text.Plain.withParameter("charset", "utf-8")
        "text/markdown" -> ContentType("text", "markdown").withParameter("charset", "utf-8")
        "image/svg+xml" -> ContentType("image", "svg+xml")
        else -> runCatching { ContentType.parse(mime) }.getOrElse { contentTypeForFilename(path) }
    }

private fun contentTypeForFilename(path: String): ContentType {
    val fileName = path.substringAfterLast('/')
    if (fileName.equals("LICENSE", ignoreCase = true)) {
        return ContentType.Text.Plain.withParameter("charset", "utf-8")
    }
    return when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "wasm" -> ApplicationWasm
        "ttf" -> ContentType.Font.Ttf
        "js", "mjs" -> ContentType.Text.JavaScript.withParameter("charset", "utf-8")
        "css" -> ContentType.Text.CSS.withParameter("charset", "utf-8")
        "html", "htm" -> ContentType.Text.Html.withParameter("charset", "utf-8")
        "json", "map" -> ContentType.Application.Json
        "svg" -> ContentType("image", "svg+xml")
        "md" -> ContentType("text", "markdown").withParameter("charset", "utf-8")
        "txt" -> ContentType.Text.Plain.withParameter("charset", "utf-8")
        else -> ContentType.Application.OctetStream
    }
}

private fun digestStream(input: InputStream): RepresentationDigest {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (read > 0) {
            digest.update(buffer, 0, read)
            total += read
        }
    }
    return RepresentationDigest(
        bytes = total,
        sha256 = HexFormat.of().formatHex(digest.digest()),
    )
}

private fun sha256HexBytes(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

private fun defaultWebAssetClassLoader(): ClassLoader =
    Thread.currentThread().contextClassLoader ?: CloudWebAssetIndex::class.java.classLoader
