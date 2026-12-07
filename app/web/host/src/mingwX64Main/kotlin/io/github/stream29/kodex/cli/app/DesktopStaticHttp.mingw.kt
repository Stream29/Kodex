package io.github.stream29.kodex.cli.app

import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders

internal actual fun newDesktopStaticHttpClient(): DesktopStaticHttp = object : DesktopStaticHttp {
    private val http = newDesktopUpstreamHttpClient()

    override suspend fun get(url: String, etag: String?): DesktopStaticReply = http.prepareGet(url) {
        header(HttpHeaders.AcceptEncoding, "gzip")
        header(HttpHeaders.CacheControl, "no-cache")
        etag?.let { header(HttpHeaders.IfNoneMatch, it) }
    }.execute { response ->
        check(response.engineDecompressions.isEmpty()) { "Expected an undecoded WinHTTP response." }
        val payload = if (response.status.value == 200) {
            checkNotNull(response.bodyAsChannel().readBounded(DesktopAssetMaxWireBytes)) { "Oversized static asset." }
        } else {
            ByteArray(0)
        }
        DesktopStaticReply(response.status.value, response.headers, payload)
    }

    override fun close() = http.close()
}
