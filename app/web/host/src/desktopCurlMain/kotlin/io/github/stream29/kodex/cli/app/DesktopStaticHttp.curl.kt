@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessHttpConnectTimeout
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.cio.parseHeaders
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readLineStrict
import kotlinx.cinterop.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import libcurl.*
import platform.posix.size_t

internal actual fun newDesktopStaticHttpClient(): DesktopStaticHttp = RawCurlStaticHttp

/**
 * Only public GETs use this transport. Native HTTP engines can return a decoded body
 * even when the gzip trailer is incomplete; preserve the wire bytes for zlib.
 */
private object RawCurlStaticHttp : DesktopStaticHttp {
    private val initialized by lazy { curl_global_init(CURL_GLOBAL_ALL.convert()) == CURLE_OK }

    override suspend fun get(url: String, etag: String?): DesktopStaticReply = withContext(Dispatchers.IO) {
        check(initialized) { "Could not initialize Curl." }
        val handle = checkNotNull(curl_easy_init())
        val transfer = StaticTransfer(coroutineContext.job)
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
            curl_easy_setopt(handle, CURLOPT_TIMEOUT_MS, 60_000L).checkOption()
            curl_easy_setopt(handle, CURLOPT_MAXFILESIZE_LARGE, DesktopAssetMaxWireBytes.toLong()).checkOption()
            curl_easy_setopt(handle, CURLOPT_HEADERDATA, ref.asCPointer()).checkOption()
            curl_easy_setopt(handle, CURLOPT_HEADERFUNCTION, staticCFunction(::captureStaticHeader)).checkOption()
            curl_easy_setopt(handle, CURLOPT_WRITEDATA, ref.asCPointer()).checkOption()
            curl_easy_setopt(handle, CURLOPT_WRITEFUNCTION, staticCFunction(::captureStaticBytes)).checkOption()
            curl_easy_setopt(handle, CURLOPT_XFERINFODATA, ref.asCPointer()).checkOption()
            curl_easy_setopt(handle, CURLOPT_XFERINFOFUNCTION, staticCFunction(::checkStaticCancellation)).checkOption()
            curl_easy_setopt(handle, CURLOPT_NOPROGRESS, 0L).checkOption()
            val result = curl_easy_perform(handle)
            ensureActive()
            check(result == CURLE_OK) { "Static transfer failed." }
            val channel = ByteReadChannel(transfer.headers.readByteArray())
            val status = checkNotNull(channel.readLineStrict()).split(' ', limit = 3)[1].toInt()
            val parsed = parseHeaders(channel)
            val responseHeaders = try {
                Headers.build {
                    for (name in listOf(HttpHeaders.ETag, HttpHeaders.ContentType, HttpHeaders.ContentEncoding)) {
                        parsed.getAll(name).forEach { append(name, it.toString()) }
                    }
                }
            } finally {
                parsed.release()
            }
            DesktopStaticReply(status, responseHeaders, transfer.body.readByteArray())
        } finally {
            curl_easy_cleanup(handle)
            curl_slist_free_all(headers)
            ref.dispose()
        }
    }
}

private fun CURLcode.checkOption() {
    check(this == CURLE_OK) { "Could not configure static transfer." }
}

private class StaticTransfer(val job: Job) {
    val headers = Buffer()
    val body = Buffer()
    var finishedHeaders = false
}

private fun captureStaticHeader(data: CPointer<ByteVar>?, size: size_t, count: size_t, user: COpaquePointer?): size_t {
    val bytes = (size * count).toInt()
    if (data == null || user == null || bytes !in 1..65_536) return 0.convert()
    val transfer = user.asStableRef<StaticTransfer>().get()
    return runCatching {
        val line = data.readBytes(bytes)
        // A new status line replaces proxy/1xx headers. Trailers cannot override validators.
        if (bytes >= 5 && line.decodeToString(endIndex = 5) == "HTTP/") {
            transfer.headers.clear()
            transfer.finishedHeaders = false
        }
        if (!transfer.finishedHeaders) {
            check(transfer.headers.size + bytes <= 65_536)
            transfer.headers.write(line)
            transfer.finishedHeaders = bytes == 2 && line[0] == 13.toByte() && line[1] == 10.toByte()
        }
        size * count
    }.getOrElse { 0.convert() }
}

private fun captureStaticBytes(data: CPointer<ByteVar>?, size: size_t, count: size_t, user: COpaquePointer?): size_t {
    val bytes = (size * count).toInt()
    if (data == null || user == null || bytes <= 0) return 0.convert()
    val transfer = user.asStableRef<StaticTransfer>().get()
    return runCatching {
        check(transfer.body.size + bytes <= DesktopAssetMaxWireBytes)
        transfer.body.write(data.readBytes(bytes))
        size * count
    }.getOrElse { 0.convert() }
}

@Suppress("UNUSED_PARAMETER") // Curl supplies the four progress counters.
private fun checkStaticCancellation(user: COpaquePointer?, dlTotal: Long, dl: Long, upTotal: Long, up: Long): Int =
    if (user?.asStableRef<StaticTransfer>()?.get()?.job?.isActive == true) 0 else 1
