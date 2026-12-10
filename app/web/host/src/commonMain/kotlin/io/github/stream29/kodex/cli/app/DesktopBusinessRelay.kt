package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessControlAcceptedStatus
import io.github.stream29.kodex.backend.http.BusinessHttpClientDeadlineGrace
import io.github.stream29.kodex.backend.http.BusinessHttpConnectTimeout
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessMaxUrlBytes
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.BusinessSseWriteTimeout
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.install
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val ErrorBytes = 16 * 1024
internal const val DesktopBusinessMaxBodyBytes = 16 * 1024 * 1024
private val UnaryBudget = 15.minutes + BusinessHttpClientDeadlineGrace
private val SseIdle = 45.seconds
private val DesktopJson = ContentType.Application.Json.withParameter("charset", "utf-8")
private val DesktopSse = ContentType.Text.EventStream.withParameter("charset", "utf-8")
private val RequestId = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

// Deliberately not a data class: never include the credential in a diagnostic string.
internal class DesktopBusinessUpstream(val baseUrl: String, val token: String)

internal fun newDesktopUpstreamHttpClient(): HttpClient = createPlatformHttpClient {
    followRedirects = false
    expectSuccess = false
    install(HttpSend) { maxSendCount = 1 }
    install(HttpTimeout) { connectTimeoutMillis = BusinessHttpConnectTimeout.inWholeMilliseconds }
}

// Ktor's native engines record transparent decodings before stripping the wire headers.
private val EngineDecompressions = AttributeKey<MutableList<String>>("DecompressionListAttribute")

internal val HttpResponse.engineDecompressions: List<String>
    get() = call.attributes.getOrNull(EngineDecompressions).orEmpty()

internal fun Application.installDesktopCliBlock(secureResponse: ApplicationCall.() -> Unit) {
    intercept(ApplicationCallPipeline.Plugins) {
        if (isDesktopCliPath(context.request.uri.substringBefore('?'))) {
            context.secureResponse()
            context.respond(HttpStatusCode.Forbidden)
            finish()
        }
    }
}

internal fun Route.installDesktopBusinessRoutes(
    shared: HttpClient,
    newClient: () -> HttpClient,
    secureResponse: ApplicationCall.() -> Unit,
    authorize: suspend ApplicationCall.() -> DesktopBusinessUpstream?,
) {
    route("$BusinessHttpPrefix/{business...}") {
        install(HttpRequestLifecycle) { cancelCallOnClose = true }
        handle {
            call.secureResponse()
            val uri = call.request.uri
            val path = uri.substringBefore('?')
            if (path == BusinessHttpPrefix || path == "$BusinessHttpPrefix/" ||
                isDesktopAuthPath(path) || isDesktopLocalStatePath(path)
            ) {
                call.respond(HttpStatusCode.NotFound)
                return@handle
            }
            if (uri.encodeToByteArray().size > BusinessMaxUrlBytes) {
                call.respond(HttpStatusCode.PayloadTooLarge)
                return@handle
            }
            if (!isDesktopBusinessTarget(uri)) {
                call.respond(HttpStatusCode.BadRequest)
                return@handle
            }
            val verb = call.request.local.method
            val post = verb == HttpMethod.Post
            if (!post && verb != HttpMethod.Get) {
                call.response.header(HttpHeaders.Allow, "GET, POST")
                call.respond(HttpStatusCode.MethodNotAllowed)
                return@handle
            }
            val upstream = call.authorize() ?: return@handle
            val headers = call.request.headers
            val protocol = headers.getAll(BusinessProtocolHeader)?.singleOrNull()
            if (post && protocol != BackendBusinessProtocol) {
                call.respond(HttpStatusCode.Forbidden)
                return@handle
            }
            val nonces = headers.getAll(BusinessCommandNonceHeader)
            // Reject coalesced lists as well as duplicate fields.
            if (nonces != null && (nonces.size != 1 || nonces.single().isBlank() || ',' in nonces.single())) {
                call.respond(HttpStatusCode.BadRequest)
                return@handle
            }
            val accept = headers.getAll(HttpHeaders.Accept)?.singleOrNull()
            val acceptsSse = accept.isRelayMediaType(DesktopSse)
            val deadline = TimeSource.Monotonic.markNow() + UnaryBudget
            val input = try {
                withTimeout(deadline - TimeSource.Monotonic.markNow()) {
                    call.readRelayBody(if (post) DesktopBusinessMaxBodyBytes else 0)
                }
            } catch (rejected: RelayInputRejected) {
                call.respond(rejected.status)
                return@handle
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                call.respond(HttpStatusCode.GatewayTimeout)
                return@handle
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                call.respond(HttpStatusCode.BadRequest)
                return@handle
            }
            // A fresh engine avoids native Curl's stale-connection resend for commands.
            val isolated = nonces != null || (post && !acceptsSse)
            val client = if (isolated) newClient() else shared
            try {
                call.relayBusinessResponse(acceptsSse, deadline) { deliver ->
                    client.prepareRequest(upstream.baseUrl + uri) {
                        method = verb
                        header(HttpHeaders.Authorization, "Bearer ${upstream.token}")
                        header(HttpHeaders.AcceptEncoding, "identity")
                        accept?.let { header(HttpHeaders.Accept, it) }
                        headers.getAll(HttpHeaders.XRequestId)?.singleOrNull()?.takeIf(RequestId::matches)?.let {
                            header(HttpHeaders.XRequestId, it)
                        }
                        protocol?.let { header(BusinessProtocolHeader, it) }
                        nonces?.single()?.let { header(BusinessCommandNonceHeader, it) }
                        if (post && (input.isNotEmpty() || headers.contains(HttpHeaders.ContentType))) {
                            contentType(DesktopJson)
                            setBody(input)
                        }
                    }.execute { response ->
                        val body = response.bodyAsChannel()
                        try {
                            deliver(RelayReply(response, body))
                            awaitCancellation()
                        } finally {
                            body.cancel()
                        }
                    }
                }
            } finally {
                if (isolated) client.close()
            }
        }
    }
}

private val EncodedByte = "%[0-9a-fA-F]{2}"
private val PathSegment = Regex("(?:[A-Za-z0-9_~.!$&'()*+,=:@-]|$EncodedByte)+")
private val QueryField = Regex("(?:[A-Za-z0-9_~.!$'()*+,;:@/?-]|$EncodedByte)+=" +
    "(?:[A-Za-z0-9_~.!$'()*+,;=:@/?-]|$EncodedByte)*")
private val ForbiddenPathEncoding = Regex("%(?:2f|5c|2e|25)", RegexOption.IGNORE_CASE)
private val CliPathEscape = Regex("%(?:25)*([0-9a-fA-F]{2})")

/** Reserve the CLI namespace even when the router or another HTTP layer decodes the path. */
private fun isDesktopCliPath(path: String): Boolean {
    val decoded = if ('%' !in path) path else CliPathEscape.replace(path) {
        it.groupValues[1].toInt(16).toChar().toString()
    }
    val segments = decoded.splitToSequence('/', '\\').filter { it.isNotEmpty() }.iterator()
    if (!segments.hasNext()) return false
    val first = segments.next().substringBefore(';')
    val namespace = if (first.equals(BusinessHttpPrefix.removePrefix("/"), ignoreCase = true) && segments.hasNext()) {
        segments.next().substringBefore(';')
    } else {
        first
    }
    return namespace.equals("cli", ignoreCase = true)
}

private fun isDesktopAuthPath(path: String): Boolean =
    path.equals("/api/v1", ignoreCase = true) || path.startsWith("/api/v1/", ignoreCase = true)

/** Validate the raw origin-form target before building an upstream URL. Business parameter
 * names, types and multiplicity are the upstream's responsibility, not the desktop's. */
internal fun isDesktopBusinessTarget(uri: String): Boolean {
    val path = uri.substringBefore('?')
    if (!path.startsWith("$BusinessHttpPrefix/") || ".." in path || ForbiddenPathEncoding.containsMatchIn(path)) return false
    val segments = path.removePrefix("$BusinessHttpPrefix/").split('/')
    if (segments.any { it == "." || !PathSegment.matches(it) }) return false
    val decodedPath = path.decodeTargetComponent() ?: return false
    if (isDesktopCliPath(decodedPath) || isDesktopAuthPath(decodedPath) || isDesktopLocalStatePath(decodedPath) ||
        decodedPath.any { it <= ' ' || it == '\u007f' || it in "\\#?;" }
    ) {
        return false
    }
    return '?' !in uri || uri.substringAfter('?').split('&').all { field ->
        QueryField.matches(field) && field.decodeTargetComponent()?.none { it < ' ' || it == '\u007f' } == true
    }
}

/** Called only after the ASCII URI grammar has verified every escape. */
private fun String.decodeTargetComponent(): String? {
    if ('%' !in this) return this
    val bytes = ByteArray(length)
    var source = 0
    var count = 0
    while (source < length) {
        val ch = this[source++]
        bytes[count++] = if (ch == '%') {
            (this[source++].digitToInt(16) * 16 + this[source++].digitToInt(16)).toByte()
        } else {
            ch.code.toByte()
        }
    }
    return runCatching { bytes.decodeToString(endIndex = count, throwOnInvalidSequence = true) }.getOrNull()
}

private class RelayInputRejected(val status: HttpStatusCode) : Exception()

private fun String?.isRelayMediaType(expected: ContentType): Boolean {
    val parsed = this?.let { runCatching { ContentType.parse(it) }.getOrNull() } ?: return false
    return parsed.withoutParameters() == expected.withoutParameters() &&
        parsed.parameter("charset")?.equals("utf-8", ignoreCase = true) != false
}

private suspend fun ApplicationCall.readRelayBody(limit: Int): ByteArray {
    val headers = request.headers
    val media = headers.getAll(HttpHeaders.ContentType)
    if (headers.getAll(HttpHeaders.ContentEncoding)?.let { it != listOf("identity") } == true ||
        (limit != 0 && media != null && !media.singleOrNull().isRelayMediaType(DesktopJson))
    ) throw RelayInputRejected(HttpStatusCode.UnsupportedMediaType)
    val count = headers[HttpHeaders.ContentLength]?.toLongOrNull()
    val tooLarge = if (limit == 0) HttpStatusCode.BadRequest else HttpStatusCode.PayloadTooLarge
    if (count != null && count > limit) throw RelayInputRejected(tooLarge)
    val bytes = receiveChannel().readBounded(limit) ?: throw RelayInputRejected(tooLarge)
    // Existing bodyless commands omit Content-Type. A non-empty POST still requires JSON.
    if (limit != 0 && bytes.isNotEmpty() && media == null) {
        throw RelayInputRejected(HttpStatusCode.UnsupportedMediaType)
    }
    return bytes
}

internal suspend fun ByteReadChannel.readBounded(limit: Int): ByteArray? =
    readBuffer(limit.toLong() + 1).readByteArray().takeIf { it.size <= limit }

private class RelayReply(val response: HttpResponse, val body: ByteReadChannel)

private suspend fun ApplicationCall.relayBusinessResponse(
    acceptsSse: Boolean,
    deadline: TimeSource.Monotonic.ValueTimeMark,
    exchange: suspend ((RelayReply) -> Unit) -> Unit,
) = coroutineScope {
    val headers = CompletableDeferred<RelayReply?>()
    val reader = launch {
        try {
            exchange { headers.complete(it) }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        } finally {
            headers.complete(null)
        }
    }
    try {
        val reply = withTimeoutOrNull(deadline - TimeSource.Monotonic.markNow()) { headers.await() }
        if (reply == null) {
            respond(if (deadline.hasPassedNow()) HttpStatusCode.GatewayTimeout else HttpStatusCode.BadGateway)
            return@coroutineScope
        }
        val status = HttpStatusCode.fromValue(reply.response.status.value)
        val upstream = reply.response.headers
        val mediaType = upstream.getAll(HttpHeaders.ContentType)?.singleOrNull()
        // In particular, never forward Location, Set-Cookie, Authorization, other origin's
        // policies, transfer framing, or a redirect response body. Status descriptions are local.
        val success = status == HttpStatusCode.OK || status == HttpStatusCode.NoContent ||
            status.value == BusinessControlAcceptedStatus
        val error = status.value in 400..599
        val encodings = upstream.getAll(HttpHeaders.ContentEncoding).orEmpty() + reply.response.engineDecompressions
        if ((!success && !error) || (encodings.isNotEmpty() && encodings != listOf("identity"))) {
            respond(HttpStatusCode.BadGateway)
            return@coroutineScope
        }
        fun copyRequestId() {
            upstream.getAll(HttpHeaders.XRequestId)?.singleOrNull()?.takeIf(RequestId::matches)?.let {
                response.header(HttpHeaders.XRequestId, it)
            }
        }
        when {
            success && status == HttpStatusCode.NoContent -> {
                copyRequestId()
                respond(status)
            }
            status == HttpStatusCode.OK && acceptsSse && mediaType.isRelayMediaType(DesktopSse) -> {
                copyRequestId()
                respondBytesWriter(DesktopSse, status) {
                    try {
                        relaySse(reply.body, DesktopBusinessMaxBodyBytes, SseIdle)
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        // End the stream without appending a synthetic frame after a partial one.
                    }
                }
            }
            !mediaType.isRelayMediaType(DesktopJson) -> {
                copyRequestId()
                respond(if (error) status else HttpStatusCode.BadGateway)
            }
            else -> {
                val bytes = try {
                    withTimeout(deadline - TimeSource.Monotonic.markNow()) {
                        reply.body.readBounded(if (error) ErrorBytes else DesktopBusinessMaxBodyBytes)
                    }
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                copyRequestId()
                if (bytes != null) respondBytes(bytes, DesktopJson, status)
                else respond(when {
                    error -> status
                    deadline.hasPassedNow() -> HttpStatusCode.GatewayTimeout
                    else -> HttpStatusCode.BadGateway
                })
            }
        }
    } finally {
        reader.cancel()
    }
}

/** Count canonical LF-framed bytes across chunks, without buffering a complete SSE event. */
private suspend fun ByteWriteChannel.relaySse(
    body: ByteReadChannel,
    frameLimit: Int,
    idle: Duration,
) {
    val buffer = ByteArray(8192)
    val errorLine = "event: error\n".encodeToByteArray()
    var until = TimeSource.Monotonic.markNow() + idle
    var previousLf = false
    var frameBytes = 0
    var currentLimit = frameLimit
    var errorPrefix = true
    while (true) {
        val count = withTimeout(until - TimeSource.Monotonic.markNow()) { body.readAvailable(buffer, 0, buffer.size) }
        if (count < 0) return
        if (count == 0) continue
        for (i in 0 until count) {
            val byte = buffer[i]
            val lf = byte == 10.toByte()
            if (errorPrefix && frameBytes < errorLine.size) {
                errorPrefix = byte == errorLine[frameBytes]
                if (errorPrefix && frameBytes == errorLine.lastIndex) currentLimit = minOf(ErrorBytes, frameLimit)
            }
            if (++frameBytes > currentLimit) {
                if (i != 0) withTimeout(BusinessSseWriteTimeout) { writeFully(buffer, 0, i); flush() }
                return
            }
            if (lf && previousLf) {
                frameBytes = 0
                currentLimit = frameLimit
                errorPrefix = true
                until = TimeSource.Monotonic.markNow() + idle
                previousLf = false
            } else {
                previousLf = lf
            }
        }
        withTimeout(BusinessSseWriteTimeout) {
            writeFully(buffer, 0, count)
            flush()
        }
    }
}
