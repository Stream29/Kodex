package io.github.stream29.kodex.cli.app

import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

internal actual fun newDesktopStaticHttpClient(): DesktopStaticHttp = object : DesktopStaticHttp {
    private val http = newDesktopUpstreamHttpClient()

    override suspend fun get(
        url: String, etag: String?,
        receiveHeaders: (DesktopStaticHeaders) -> Unit,
        receiveBody: (ByteArray, Int) -> Unit,
    ): Unit = withContext(Dispatchers.IO) {
        http.prepareGet(url) {
            header(HttpHeaders.AcceptEncoding, "gzip")
            header(HttpHeaders.CacheControl, "no-cache")
            etag?.let { header(HttpHeaders.IfNoneMatch, it) }
        }.execute { response ->
            check(response.engineDecompressions.isEmpty()) { "Expected an undecoded WinHTTP response." }
            val headers = DesktopStaticHeaders(response.status.value, response.headers)
            receiveHeaders(headers)
            if (headers.status == 200) {
                val body = response.bodyAsChannel()
                val chunk = ByteArray(DesktopAssetChunkBytes)
                while (true) {
                    val count = withTimeoutOrNull(DesktopAssetIdleSeconds.seconds) { body.readAvailable(chunk) }
                        ?: error("Static transfer stalled.")
                    if (count < 0) break
                    if (count > 0) receiveBody(chunk, count)
                }
                body.closedCause?.let { throw it }
            }
        }
    }

    override fun close() = http.close()
}
