package io.github.stream29.kodex.launcher

import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.ktorclientext.useOwned
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.io.readByteArray

internal const val MaxCoreBytes = 256L * 1024 * 1024
private const val ManifestTimeoutMs = 2_000L
private const val MaxManifestBytes = 64L * 1024
private val StrongTag = Regex("\"[!#-~]*\"")

internal class ManifestUnavailable(message: String, val silentWithCache: Boolean) : IllegalStateException(message)

internal suspend fun <R> withLauncherHttp(block: suspend (LauncherHttp) -> R): R =
    createPlatformHttpClient {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 1_500
        }
    }.useOwned { block(LauncherHttp(it)) }

internal class LauncherHttp(private val http: HttpClient) {

    internal data class ManifestReply(val manifest: EnvironmentCliManifest?, val etag: String?)

    suspend fun manifest(backend: String, etag: String?): ManifestReply {
        return try {
            withTimeoutOrNull(ManifestTimeoutMs) {
                http.prepareGet("$backend$EnvironmentCliManifestPath") {
                    timeout { requestTimeoutMillis = ManifestTimeoutMs }
                    header(HttpHeaders.Accept, "application/json")
                    header(HttpHeaders.AcceptEncoding, "identity")
                    etag?.takeIf { StrongTag.matches(it) }?.let { header(HttpHeaders.IfNoneMatch, it) }
                }.execute { response ->
                    when (response.status) {
                        HttpStatusCode.NotModified -> ManifestReply(null, etag)
                        HttpStatusCode.OK -> {
                            val bytes = response.bodyAsChannel().readBuffer(MaxManifestBytes + 1).readByteArray()
                            check(bytes.size <= MaxManifestBytes) { "CLI manifest is too large." }
                            val model = try {
                                LauncherJson.decodeFromString<EnvironmentCliManifest>(bytes.decodeToString())
                            } catch (_: IllegalArgumentException) {
                                error("Invalid CLI manifest.")
                            }
                            ManifestReply(model, response.headers[HttpHeaders.ETag]?.takeIf { StrongTag.matches(it) })
                        }
                        HttpStatusCode.NotFound ->
                            throw ManifestUnavailable("This backend does not serve a CLI manifest (HTTP 404).", false)
                        else -> throw ManifestUnavailable(
                            "Could not fetch the CLI manifest (HTTP ${response.status.value}).",
                            response.status.value in 500..599,
                        )
                    }
                }
            } ?: throw ManifestUnavailable("Timed out fetching the CLI manifest.", true)
        } catch (failure: ManifestUnavailable) {
            throw failure
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            throw ManifestUnavailable("Could not reach the backend to fetch the CLI manifest.", true)
        }
    }

    suspend fun download(
        url: String,
        timeoutMs: Long,
        acceptGzip: Boolean,
        gzipObject: Boolean,
        consume: (ByteArray, Int) -> Unit,
    ) {
        withTimeoutOrNull(timeoutMs) {
            http.prepareGet(url) {
                timeout {
                    requestTimeoutMillis = timeoutMs
                    socketTimeoutMillis = timeoutMs
                }
                header(HttpHeaders.AcceptEncoding, if (acceptGzip && !gzipObject) "gzip" else "identity")
            }.execute { response ->
                check(response.status == HttpStatusCode.OK) {
                    "Core download failed (HTTP ${response.status.value})."
                }
                if (gzipObject) {
                    check(response.headers[HttpHeaders.ContentEncoding] == null) {
                        "Static core must be a bare gzip object."
                    }
                }
                streamCoreBytes(response.bodyAsChannel(), gzipObject, consume)
            }
        } ?: error("Timed out downloading Kodex core.")
    }
}

internal expect suspend fun streamCoreBytes(
    channel: ByteReadChannel,
    requireGzip: Boolean,
    consume: (ByteArray, Int) -> Unit,
)
