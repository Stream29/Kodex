@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessHttpConnectTimeout
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import kotlinx.cinterop.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import libcurl.*
import platform.posix.memcpy
import platform.posix.size_t
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal actual fun newDesktopStaticHttpClient(stallTimeout: Duration): DesktopStaticHttp {
    require(stallTimeout.isFinite() && stallTimeout.isPositive())
    return RawCurlStaticHttp(stallTimeout)
}

/**
 * Only public GETs use this transport. Native HTTP engines can return a decoded body
 * even when the gzip trailer is incomplete; preserve the wire bytes for zlib.
 */
private val curlInitialized by lazy { curl_global_init(CURL_GLOBAL_ALL.convert()) == CURLE_OK }

private class RawCurlStaticHttp(private val stallTimeout: Duration) : DesktopStaticHttp {
    override suspend fun get(
        url: String, etag: String?,
        receiveHeaders: (DesktopStaticHeaders) -> Unit,
        receiveBody: (ByteArray, Int) -> Unit,
    ): Unit = withContext(Dispatchers.IO) {
        check(curlInitialized) { "Could not initialize Curl." }
        val handle = checkNotNull(curl_easy_init())
        val wholeSeconds = stallTimeout.inWholeSeconds
        val useNativeLowSpeed = stallTimeout == wholeSeconds.seconds
        val transfer = StaticTransfer(coroutineContext.job, receiveHeaders, receiveBody, trackProgress = !useNativeLowSpeed)
        val ref = StableRef.create(transfer)
        var headers: CPointer<curl_slist>? = null
        try {
            headers = checkNotNull(curl_slist_append(null, "Cache-Control: no-cache"))
            if (etag != null) headers = checkNotNull(curl_slist_append(headers, "If-None-Match: $etag"))
            curl_easy_setopt(handle, CURLOPT_HTTPHEADER, headers).checkOption()
            curl_easy_setopt(handle, CURLOPT_URL, url).checkOption()
            curl_easy_setopt(handle, CURLOPT_ACCEPT_ENCODING, "gzip").checkOption()
            curl_easy_setopt(handle, CURLOPT_HTTP_CONTENT_DECODING, 0L).checkOption()
            curl_easy_setopt(handle, CURLOPT_FOLLOWLOCATION, 0L).checkOption()
            curl_easy_setopt(handle, CURLOPT_SSL_VERIFYPEER, 1L).checkOption()
            curl_easy_setopt(handle, CURLOPT_SSL_VERIFYHOST, 2L).checkOption()
            curl_easy_setopt(handle, CURLOPT_NOSIGNAL, 1L).checkOption()
            curl_easy_setopt(handle, CURLOPT_CONNECTTIMEOUT_MS, BusinessHttpConnectTimeout.inWholeMilliseconds).checkOption()
            if (useNativeLowSpeed) {
                curl_easy_setopt(handle, CURLOPT_LOW_SPEED_LIMIT, 1L).checkOption()
                curl_easy_setopt(handle, CURLOPT_LOW_SPEED_TIME, wholeSeconds).checkOption()
            }
            curl_easy_setopt(handle, CURLOPT_SUPPRESS_CONNECT_HEADERS, 1L).checkOption()
            curl_easy_setopt(handle, CURLOPT_MAXFILESIZE_LARGE, DesktopAssetMaxWireBytes.toLong()).checkOption()
            curl_easy_setopt(handle, CURLOPT_HEADERDATA, ref.asCPointer()).checkOption()
            curl_easy_setopt(handle, CURLOPT_HEADERFUNCTION, staticCFunction(::captureStaticHeader)).checkOption()
            curl_easy_setopt(handle, CURLOPT_WRITEDATA, ref.asCPointer()).checkOption()
            curl_easy_setopt(handle, CURLOPT_WRITEFUNCTION, staticCFunction(::captureStaticBytes)).checkOption()
            curl_easy_setopt(handle, CURLOPT_XFERINFODATA, ref.asCPointer()).checkOption()
            curl_easy_setopt(handle, CURLOPT_XFERINFOFUNCTION, staticCFunction(::checkStaticCancellation)).checkOption()
            curl_easy_setopt(handle, CURLOPT_NOPROGRESS, 0L).checkOption()
            val result = if (useNativeLowSpeed) curl_easy_perform(handle) else performWithIdleDeadline(handle, transfer, stallTimeout)
            ensureActive()
            transfer.failure?.let { throw it }
            check(transfer.finishedHeaders && (result == CURLE_OK ||
                (transfer.status != 200 && result == CURLE_WRITE_ERROR))
            ) { "Static transfer failed: $result." }
        } finally {
            curl_easy_cleanup(handle)
            curl_slist_free_all(headers)
            ref.dispose()
        }
    }
}

/** libcurl's low-speed timer only accepts whole seconds; bound the socket poll for fractional budgets. */
private fun performWithIdleDeadline(handle: COpaquePointer, transfer: StaticTransfer, timeout: Duration): CURLcode = memScoped {
    val multi = checkNotNull(curl_multi_init())
    try {
        check(curl_multi_add_handle(multi, handle) == CURLM_OK)
        try {
            val running = alloc<IntVar>()
            val queued = alloc<IntVar>()
            do {
                transfer.job.ensureActive()
                check(curl_multi_perform(multi, running.ptr) == CURLM_OK)
                if (running.value == 0) break
                val remaining = timeout - checkNotNull(transfer.lastProgress).elapsedNow()
                if (!remaining.isPositive()) return@memScoped CURLE_OPERATION_TIMEDOUT
                check(curl_multi_poll(multi, null, 0u, remaining.inWholeMilliseconds.coerceIn(1, 100).toInt(), null) == CURLM_OK)
            } while (true)
            val message = checkNotNull(curl_multi_info_read(multi, queued.ptr)).pointed
            check(message.msg == CURLMSG.CURLMSG_DONE)
            message.data.result
        } finally {
            curl_multi_remove_handle(multi, handle)
        }
    } finally {
        curl_multi_cleanup(multi)
    }
}

private fun CURLcode.checkOption() {
    check(this == CURLE_OK) { "Could not configure static transfer." }
}

private class StaticTransfer(
    val job: Job,
    val receiveHeaders: (DesktopStaticHeaders) -> Unit,
    val receiveBody: (ByteArray, Int) -> Unit,
    trackProgress: Boolean,
) {
    var lastProgress = if (trackProgress) TimeSource.Monotonic.markNow() else null
    val chunk = ByteArray(DesktopAssetChunkBytes)
    var headers = HeadersBuilder()
    var headerBytes = 0
    var status = 0
    var finishedHeaders = false
    var failure: Throwable? = null

    fun noteProgress() {
        if (lastProgress != null) lastProgress = TimeSource.Monotonic.markNow()
    }
}

private val StaticHeaders = listOf(HttpHeaders.ETag, HttpHeaders.ContentType, HttpHeaders.ContentEncoding, HttpHeaders.ContentLength)

private fun captureStaticHeader(data: CPointer<ByteVar>?, size: size_t, count: size_t, user: COpaquePointer?): size_t {
    val bytes = (size * count).toInt()
    if (data == null || user == null || bytes !in 1..65_536) return 0.convert()
    val transfer = user.asStableRef<StaticTransfer>().get()
    return runCatching {
        transfer.noteProgress()
        // Ignore trailers, and never allow them to change the representation we accepted.
        if (transfer.finishedHeaders) return size * count
        transfer.headerBytes += bytes
        check(transfer.headerBytes <= 65_536) { "Oversized static asset headers." }
        val line = data.readBytes(bytes).decodeToString().trimEnd('\r', '\n')
        when {
            line.startsWith("HTTP/") -> {
                transfer.status = line.split(' ', limit = 3)[1].toInt()
                transfer.headers = HeadersBuilder()
            }
            line.isEmpty() -> {
                if (transfer.status !in 100..199 || transfer.status == 101) {
                    transfer.receiveHeaders(DesktopStaticHeaders(transfer.status, transfer.headers.build()))
                    transfer.finishedHeaders = true
                    // A 304/404 needs no body, even if the server keeps sending one.
                    if (transfer.status != 200) return 0.convert()
                }
            }
            else -> {
                val split = line.indexOf(':')
                if (split > 0) {
                    val name = line.substring(0, split)
                    val accepted = StaticHeaders.firstOrNull { it.equals(name, ignoreCase = true) }
                    if (accepted != null) transfer.headers.append(accepted, line.substring(split + 1).trim())
                }
            }
        }
        size * count
    }.getOrElse { transfer.failure = it; 0.convert() }
}

private fun captureStaticBytes(data: CPointer<ByteVar>?, size: size_t, count: size_t, user: COpaquePointer?): size_t {
    val bytes = (size * count).toInt()
    if (data == null || user == null || bytes <= 0) return 0.convert()
    val transfer = user.asStableRef<StaticTransfer>().get()
    return runCatching {
        check(transfer.finishedHeaders && transfer.status == 200)
        transfer.job.ensureActive()
        var offset = 0
        while (offset < bytes) {
            val length = minOf(transfer.chunk.size, bytes - offset)
            transfer.chunk.usePinned { memcpy(it.addressOf(0), data + offset, length.convert()) }
            transfer.receiveBody(transfer.chunk, length)
            offset += length
        }
        transfer.noteProgress()
        size * count
    }.getOrElse { transfer.failure = it; 0.convert() }
}

@Suppress("UNUSED_PARAMETER") // Curl supplies the four progress counters.
private fun checkStaticCancellation(user: COpaquePointer?, dlTotal: Long, dl: Long, upTotal: Long, up: Long): Int =
    if (user?.asStableRef<StaticTransfer>()?.get()?.job?.isActive == true) 0 else 1
