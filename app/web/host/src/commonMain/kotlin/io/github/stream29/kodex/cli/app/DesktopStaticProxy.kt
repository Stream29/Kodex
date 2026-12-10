@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// A gzip payload can be slightly larger than the uncompressed asset.
internal const val DesktopAssetMaxWireBytes = DesktopAssetMaxBytes + 1024 * 1024
internal val DesktopAssetStallTimeout = 30.seconds

internal expect class DesktopGzipInflater(limit: Int) : AutoCloseable {
    fun push(input: ByteArray, count: Int, emit: (ByteArray, Int) -> Unit)
    fun finish()
    override fun close()
}

internal class DesktopStaticHeaders(status: Int, headers: Headers) {
    val status = status.also { check(it == 200 || it == 304 || it == 404) { "Unexpected static asset status." } }
    val gzip = headers.getAll(HttpHeaders.ContentEncoding)?.let { encodings ->
        when (encodings.singleOrNull()?.trim()?.lowercase()) {
            "", "identity" -> false
            "gzip" -> true
            else -> error("Unexpected asset encoding.")
        }
    } ?: false
    val length = headers.getAll(HttpHeaders.ContentLength)?.let { lengths ->
        val value = lengths.singleOrNull()?.takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }
        val size = checkNotNull(value?.toIntOrNull()) { "Invalid static asset length." }
        check(size <= DesktopAssetMaxWireBytes && (status != 200 || gzip || size <= DesktopAssetMaxBytes)) {
            "Oversized static asset."
        }
        size
    }
    val validators = headers.getAll(HttpHeaders.ETag)
    val contentType = headers.getAll(HttpHeaders.ContentType)?.singleOrNull()
        ?.let { runCatching { ContentType.parse(it) }.getOrNull() }
        ?: ContentType.Application.OctetStream
}

internal interface DesktopStaticHttp : AutoCloseable {
    /** Deliver validated headers once and borrow a chunk only for the duration of its callback. */
    suspend fun get(
        url: String,
        etag: String?,
        receiveHeaders: (DesktopStaticHeaders) -> Unit,
        receiveBody: (ByteArray, Int) -> Unit,
    )

    override fun close() {}
}

internal expect fun newDesktopStaticHttpClient(stallTimeout: Duration = DesktopAssetStallTimeout): DesktopStaticHttp

internal class DesktopStaticProxy(
    scope: CoroutineScope,
    private val http: DesktopStaticHttp,
    private val cacheRoot: () -> Path,
) {
    private val owner = Job(scope.coroutineContext.job)
    private val workers = CoroutineScope(scope.coroutineContext + owner + Dispatchers.IO)
    private val downloads = Semaphore(4)
    private val flightsLock = Mutex()
    private val flights = mutableMapOf<Pair<String, String>, Flight>()

    suspend fun closeAndJoin() = owner.cancelAndJoin()

    suspend fun serve(call: ApplicationCall, baseUrl: String, path: String) {
        val key = baseUrl to path
        val flight = flightsLock.withLock {
            flights.getOrPut(key) {
                Flight().apply {
                    worker = workers.launch(start = CoroutineStart.LAZY) { load(baseUrl, path, this@apply) }
                }
            }.also {
                it.subscribers++
                it.worker.start()
            }
        }
        try {
            when (val first = flight.progress.first { it != Progress.Pending }) {
                is Progress.Failed -> call.respondText(
                    "Could not load the web asset from the cloud backend.", status = HttpStatusCode.BadGateway,
                )
                Progress.NotFound -> call.respondText("Not found.", status = HttpStatusCode.NotFound)
                is Progress.Complete -> {
                    // The browser sees validators for the decoded representation.
                    val etag = "\"${first.entry.sha256}\""
                    call.response.header(HttpHeaders.ETag, etag)
                    if (call.request.headers.getAll(HttpHeaders.IfNoneMatch)?.singleOrNull() == etag) {
                        call.respond(HttpStatusCode.NotModified)
                    } else {
                        call.respondBytesWriter(ContentType.parse(first.entry.contentType), contentLength = first.size.toLong()) {
                            flight.copyTo(this)
                        }
                    }
                }
                is Progress.Live -> call.respondBytesWriter(first.type) { flight.copyTo(this) }
                Progress.Pending -> error("Unexpected pending static asset.")
            }
        } finally {
            withContext(NonCancellable) {
                val abandoned = flightsLock.withLock {
                    --flight.subscribers
                    (flight.subscribers == 0).also { if (it) flights.remove(key) }
                }
                if (abandoned) {
                    flight.worker.cancelAndJoin()
                    withContext(Dispatchers.IO) { flight.reader?.close() }
                }
            }
        }
    }

    private sealed interface Progress {
        data object Pending : Progress
        data object NotFound : Progress
        class Live(val type: ContentType, val size: Int) : Progress
        class Complete(val entry: DesktopWebCacheEntry, val size: Int) : Progress
        class Failed(val cause: Exception) : Progress
    }

    private class Flight {
        var subscribers = 0
        lateinit var worker: Job
        val progress = MutableStateFlow<Progress>(Progress.Pending)
        var reader: DesktopAssetReader? = null
        private val readLock = Mutex()

        suspend fun copyTo(channel: ByteWriteChannel) {
            val chunk = ByteArray(DesktopAssetChunkBytes)
            var offset = 0
            try {
                while (true) {
                    val current = progress.first { it !is Progress.Live || it.size > offset }
                    val available = when (current) {
                        is Progress.Live -> current.size
                        is Progress.Complete -> current.size
                        is Progress.Failed -> throw current.cause
                        else -> error("Static asset response cannot be streamed.")
                    }
                    if (offset == available) return
                    val count = minOf(available - offset, chunk.size)
                    withContext(Dispatchers.IO) {
                        readLock.withLock { checkNotNull(reader).read(offset, chunk, count) }
                    }
                    channel.writeFully(chunk, 0, count)
                    channel.flush()
                    offset += count
                }
            } catch (failure: Throwable) {
                channel.cancel(failure)
                throw failure
            }
        }
    }

    private suspend fun load(baseUrl: String, path: String, flight: Flight) {
        try {
            downloads.withPermit {
                val cache = DesktopWebCache(cacheRoot(), baseUrl)
                val previous = cache.lookup(path)
                if (previous?.immutable == true && HashedWasm.matches(path.substringAfterLast('/'))) {
                    if (!useCached(cache, path, previous, flight)) download(baseUrl, path, cache, null, flight)
                } else if (!download(baseUrl, path, cache, previous, flight)) {
                    check(download(baseUrl, path, cache, null, flight)) { "Unsolicited static 304." }
                }
            }
        } catch (cancelled: CancellationException) {
            flight.progress.value = Progress.Failed(cancelled)
            throw cancelled
        } catch (failure: Exception) {
            flight.progress.value = Progress.Failed(failure)
        }
    }

    private suspend fun useCached(
        cache: DesktopWebCache, path: String, entry: DesktopWebCacheEntry, flight: Flight,
    ): Boolean {
        val asset = cache.read(path, entry) ?: return false
        flight.reader = asset.reader
        flight.progress.value = Progress.Complete(entry, asset.size)
        return true
    }

    /** False means revalidation could not use the cached representation and requires an unconditional GET. */
    private suspend fun download(
        baseUrl: String, path: String, cache: DesktopWebCache, previous: DesktopWebCacheEntry?, flight: Flight,
    ): Boolean {
        val context = currentCoroutineContext()
        lateinit var response: DesktopStaticHeaders
        var inflater: DesktopGzipInflater? = null
        val hash = SHA256()
        var wireBytes = 0
        var decodedBytes = 0
        val prefix = ByteArray(WasmHeader.size)
        val part = cache.stage()
        part.use {
            fun decode(bytes: ByteArray, count: Int) {
                context.ensureActive()
                check(count <= DesktopAssetMaxBytes - decodedBytes) { "Oversized static asset." }
                if (decodedBytes < prefix.size) {
                    bytes.copyInto(prefix, decodedBytes, endIndex = minOf(count, prefix.size - decodedBytes))
                }
                hash.update(bytes, 0, count)
                part.sink.write(bytes, 0, count)
                decodedBytes += count
                if (decodedBytes > DesktopAssetChunkBytes) {
                    part.sink.flush()
                    flight.progress.value = Progress.Live(response.contentType, decodedBytes)
                }
            }

            try {
                // The transport receives neither browser headers nor backend credentials.
                http.get("$baseUrl/$path", previous?.etag, receiveHeaders = { headers ->
                    context.ensureActive()
                    response = headers
                    if (headers.status == 200) {
                        flight.reader = part.openReader()
                        if (headers.gzip) inflater = DesktopGzipInflater(DesktopAssetMaxBytes)
                    }
                }, receiveBody = { bytes, count ->
                    wireBytes += count
                    check(wireBytes <= (response.length ?: DesktopAssetMaxWireBytes)) { "Oversized static asset." }
                    val gzip = inflater
                    if (gzip == null) decode(bytes, count) else gzip.push(bytes, count, ::decode)
                })
                if (response.status == 200) {
                    check(response.length == null || response.length == wireBytes) { "Incomplete static asset." }
                    inflater?.finish()
                }
            } finally {
                inflater?.close()
            }

            context.ensureActive()
            if (response.status == 200) {
                val digest = hash.digest().toHexString()
                val basename = path.substringAfterLast('/')
                val wasmName = basename.removeSuffix(".wasm").substringAfterLast('.').substringAfterLast('-')
                // Webpack uses 20-hex content hashes. SHA-256 filenames can also verify the digest.
                val immutable = HashedWasm.matches(basename) && decodedBytes >= prefix.size &&
                    prefix.contentEquals(WasmHeader) && (wasmName.length != 64 || wasmName == digest)
                val entry = DesktopWebCacheEntry(
                    response.validators?.singleOrNull()?.takeIf(DesktopEntityTag::matches),
                    response.contentType.toString(), digest, immutable,
                )
                part.publish(path, entry)
                flight.progress.value = Progress.Complete(entry, decodedBytes)
                return true
            }
        }
        if (response.status == 404) {
            flight.progress.value = Progress.NotFound
            return true
        }
        check(previous?.etag != null) { "Unsolicited static 304." }
        if (response.validators != null && response.validators != listOf(previous.etag)) return false
        return useCached(cache, path, previous, flight)
    }
}

private val WasmHeader = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)
