package io.github.stream29.kodex.cli.app

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.time.Duration.Companion.seconds

// A gzip payload can be slightly larger than the uncompressed asset.
internal const val DesktopAssetMaxWireBytes = DesktopAssetMaxBytes + 1024 * 1024

internal expect fun inflateDesktopGzip(input: ByteArray, limit: Int): ByteArray

internal class DesktopStaticReply(val status: Int, val headers: Headers, val body: ByteArray)

internal interface DesktopStaticHttp : AutoCloseable {
    suspend fun get(url: String, etag: String?): DesktopStaticReply
    override fun close() {}
}

internal expect fun newDesktopStaticHttpClient(): DesktopStaticHttp

internal class DesktopStaticProxy(private val http: DesktopStaticHttp, private val cacheRoot: () -> Path) {
    private val downloads = Semaphore(4)

    suspend fun serve(call: ApplicationCall, baseUrl: String, path: String) {
        val asset = try {
            withTimeoutOrNull(60.seconds) {
                downloads.withPermit { fetch(baseUrl, path) }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        when (asset) {
            null -> call.respondText("Could not load the web asset from the cloud backend.", status = HttpStatusCode.BadGateway)
            Asset.NotFound -> call.respondText("Not found.", status = HttpStatusCode.NotFound)
            is Asset.Content -> {
                // This validator describes the decoded bytes we serve, not the upstream wire encoding.
                val tag = "\"${asset.entry.sha256}\""
                call.response.header(HttpHeaders.ETag, tag)
                if (call.request.headers.getAll(HttpHeaders.IfNoneMatch)?.singleOrNull() == tag) {
                    call.respond(HttpStatusCode.NotModified)
                } else {
                    call.respondBytes(asset.bytes, ContentType.parse(asset.entry.contentType))
                }
            }
            Asset.Retry -> error("An unconditional static request cannot request revalidation.")
        }
    }

    private sealed interface Asset {
        data object NotFound : Asset
        data object Retry : Asset
        class Content(val entry: DesktopWebCacheEntry, val bytes: ByteArray) : Asset
    }

    private suspend fun fetch(baseUrl: String, path: String): Asset {
        val cache = runCatching { DesktopWebCache(cacheRoot(), baseUrl) }.getOrNull()
        val entry = cache?.lookup(path)
        if (entry?.immutable == true && HashedWasm.matches(path.substringAfterLast('/'))) {
            cache.read(path, entry)?.let { return Asset.Content(entry, it) }
            // A missing or corrupt immutable blob needs an unconditional download.
            return download(baseUrl, path, cache, null)
        }
        val result = download(baseUrl, path, cache, entry)
        return if (result == Asset.Retry) download(baseUrl, path, cache, null) else result
    }

    private suspend fun download(baseUrl: String, path: String, cache: DesktopWebCache?, previous: DesktopWebCacheEntry?): Asset {
        // This transport accepts neither browser headers nor backend credentials.
        val response = http.get("$baseUrl/$path", previous?.etag)
        return when (response.status) {
            304 -> {
                check(previous?.etag != null && cache != null) { "Unsolicited static 304." }
                val validators = response.headers.getAll(HttpHeaders.ETag)
                if (validators != null && validators != listOf(previous.etag)) return Asset.Retry
                cache.read(path, previous)?.let { Asset.Content(previous, it) } ?: Asset.Retry
            }
            404 -> Asset.NotFound
            200 -> {
                val wire = response.headers.getAll(HttpHeaders.ContentEncoding).orEmpty()
                val encoding = wire.singleOrNull()?.lowercase()
                check(wire.isEmpty() || encoding == "identity" || encoding == "gzip") { "Unexpected asset encoding." }
                val bytes = if (encoding == "gzip") inflateDesktopGzip(response.body, DesktopAssetMaxBytes) else response.body
                check(bytes.size <= DesktopAssetMaxBytes) { "Oversized static asset." }
                val digest = desktopAssetSha256(bytes)
                val basename = path.substringAfterLast('/')
                val wasmName = basename.removeSuffix(".wasm").substringAfterLast('.').substringAfterLast('-')
                // Production Webpack emits 20-hex content hashes. For SHA-256 filenames we
                // can additionally verify the name, independently of the verified disk blob.
                val immutable = HashedWasm.matches(basename) && hasWasmHeader(bytes) &&
                    (wasmName.length != 64 || wasmName == digest)
                val mediaType = response.headers.getAll(HttpHeaders.ContentType)?.singleOrNull()
                    ?.let { runCatching { ContentType.parse(it).toString() }.getOrNull() }
                    ?: ContentType.Application.OctetStream.toString()
                val entry = DesktopWebCacheEntry(
                    response.headers.getAll(HttpHeaders.ETag)?.singleOrNull()?.takeIf(DesktopEntityTag::matches),
                    mediaType, digest, immutable,
                )
                cache?.store(path, entry, bytes)
                Asset.Content(entry, bytes)
            }
            else -> error("Unexpected static asset status.")
        }
    }
}

private val WasmHeader = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)

private fun hasWasmHeader(bytes: ByteArray): Boolean =
    bytes.size >= WasmHeader.size && WasmHeader.indices.all { bytes[it] == WasmHeader[it] }
