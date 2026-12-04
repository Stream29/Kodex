package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessHttpClientDeadlineGrace
import io.github.stream29.kodex.backend.http.BusinessHttpConnectTimeout
import io.github.stream29.kodex.backend.http.BusinessMaxUrlBytes
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseWriteTimeout
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.BusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.decode
import io.github.stream29.kodex.rpc.contract.http.encode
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
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.method
import io.ktor.server.routing.route
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readRemaining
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
import kotlinx.serialization.SerializationException
import kotlin.time.Duration
import kotlin.time.TimeSource

private const val ErrorBytes = 16 * 1024
private val DesktopJson = ContentType.Application.Json.withParameter("charset", "utf-8")
private val DesktopSse = ContentType.Text.EventStream.withParameter("charset", "utf-8")
private val RequestId = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

// Deliberately not a data class: never include the credential in a diagnostic string.
internal class DesktopBusinessUpstream(val baseUrl: String, val token: String)

internal fun newDesktopBusinessHttpClient(): HttpClient = createPlatformHttpClient {
    followRedirects = false
    expectSuccess = false
    install(HttpSend) { maxSendCount = 1 }
    install(HttpTimeout) { connectTimeoutMillis = BusinessHttpConnectTimeout.inWholeMilliseconds }
}

internal fun Route.installDesktopBusinessRoutes(
    shared: HttpClient,
    newClient: () -> HttpClient,
    authorize: suspend ApplicationCall.() -> DesktopBusinessUpstream?,
) {
    for (spec in BusinessRoutes.all) {
        val verb = if (spec.method == BusinessHttpMethod.GET) HttpMethod.Get else HttpMethod.Post
        route(spec.pathTemplate) {
            method(verb) {
                install(HttpRequestLifecycle) { cancelCallOnClose = true }
                handle {
                    val upstream = call.authorize() ?: return@handle
                    val deadline = TimeSource.Monotonic.markNow() + spec.wait + BusinessHttpClientDeadlineGrace
                    val uri = call.request.uri
                    if (uri.encodeToByteArray().size > BusinessMaxUrlBytes) {
                        call.respond(HttpStatusCode.PayloadTooLarge)
                        return@handle
                    }
                    val target = spec.canonicalTarget(uri)
                    if (target == null) {
                        call.respond(HttpStatusCode.BadRequest)
                        return@handle
                    }
                    val write = spec.recovery == BusinessRecovery.NeverReplay
                    val nonces = if (write) call.request.headers.getAll(BusinessCommandNonceHeader) else null
                    // Comma is not a nonce byte. Reject an already coalesced list as well as
                    // duplicate fields, never split it or choose one of the values.
                    if (nonces != null && (nonces.size != 1 || ',' in nonces.single())) {
                        call.respond(HttpStatusCode.BadRequest)
                        return@handle
                    }
                    val input = try {
                        withTimeout(deadline - TimeSource.Monotonic.markNow()) { call.readRelayBody(spec.requestBytes) }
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
                    // Using a fresh engine for each command also avoids native Curl's stale
                    // connection resend below Ktor. Do not race/fallback/retry this call.
                    val client = if (write) newClient() else shared
                    try {
                        call.relayBusinessResponse(spec, deadline) { accept ->
                            client.prepareRequest(upstream.baseUrl + target) {
                                method = verb
                                header(HttpHeaders.Authorization, "Bearer ${upstream.token}")
                                for (name in listOf(HttpHeaders.Accept, HttpHeaders.XRequestId, "X-Kodex-Protocol")) {
                                    call.request.headers.getAll(name)?.singleOrNull()?.let { header(name, it) }
                                }
                                nonces?.singleOrNull()?.let { header(BusinessCommandNonceHeader, it) }
                                if (spec.requestBytes != 0) {
                                    contentType(DesktopJson)
                                    setBody(input)
                                }
                            }.execute { response ->
                                val body = response.bodyAsChannel()
                                try {
                                    accept(RelayReply(response, body))
                                    awaitCancellation()
                                } finally {
                                    body.cancel()
                                }
                            }
                        }
                    } finally {
                        if (write) client.close()
                    }
                }
            }
        }
    }
}

/** All currently registered tokens are URI unreserved. Match the raw path as well as
 * Ktor's route selection, so a decoded alias, trailing slash or absolute target is not forwarded. */
internal fun <P> BusinessHttpRoute<P, *, *>.canonicalTarget(uri: String): String? {
    val rawPath = uri.substringBefore('?')
    val actual = rawPath.split('/')
    val template = pathTemplate.split('/')
    if (actual.size != template.size) return null
    val path = mutableMapOf<String, List<String>>()
    for (i in template.indices) {
        val part = template[i]
        if (part.startsWith('{') && part.endsWith('}')) {
            path[part.substring(1, part.lastIndex)] = listOf(actual[i])
        } else if (actual[i] != part) return null
    }
    val query = mutableMapOf<String, MutableList<String>>()
    if ('?' in uri) {
        for (field in uri.substringAfter('?').split('&')) {
            val equals = field.indexOf('=')
            if (equals <= 0) return null
            query.getOrPut(field.substring(0, equals)) { mutableListOf() }.add(field.substring(equals + 1))
        }
    }
    val values = try {
        url.encode(url.decode(path, query))
    } catch (_: SerializationException) {
        return null
    }
    val canonicalPath = template.joinToString("/") { values.path[it.removeSurrounding("{", "}")] ?: it }
    if (rawPath != canonicalPath) return null
    return if (values.query.isEmpty()) canonicalPath else values.query.entries.joinToString("&", "$canonicalPath?") {
        "${it.key}=${it.value}"
    }
}

private class RelayInputRejected(val status: HttpStatusCode) : Exception()

private fun String?.isRelayMediaType(expected: ContentType): Boolean {
    val parsed = this?.let { runCatching { ContentType.parse(it) }.getOrNull() } ?: return false
    return parsed.withoutParameters() == expected.withoutParameters() &&
        parsed.parameter("charset")?.equals("utf-8", ignoreCase = true) != false
}

private suspend fun ApplicationCall.readRelayBody(limit: Int): ByteArray {
    val headers = request.headers
    if (headers.getAll(HttpHeaders.ContentEncoding)?.let { it != listOf("identity") } == true ||
        (limit != 0 && !headers.getAll(HttpHeaders.ContentType)?.singleOrNull().isRelayMediaType(DesktopJson))
    ) throw RelayInputRejected(HttpStatusCode.UnsupportedMediaType)
    val count = headers[HttpHeaders.ContentLength]?.toLongOrNull()
    val tooLarge = if (limit == 0) HttpStatusCode.BadRequest else HttpStatusCode.PayloadTooLarge
    if (count != null && count > limit) throw RelayInputRejected(tooLarge)
    val bytes = receiveChannel().readBounded(limit)
    return bytes ?: throw RelayInputRejected(tooLarge)
}

private suspend fun ByteReadChannel.readBounded(limit: Int): ByteArray? =
    readRemaining(limit.toLong() + 1).use { it.readByteArray().takeIf { bytes -> bytes.size <= limit } }

private class RelayReply(val response: HttpResponse, val body: ByteReadChannel)

private suspend fun ApplicationCall.relayBusinessResponse(
    spec: BusinessHttpRoute<*, *, *>,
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
        val success = status.value == spec.response.status
        val error = status.value in 400..599
        if ((!success && !error) ||
            upstream.getAll(HttpHeaders.ContentEncoding)?.let { it != listOf("identity") } == true
        ) {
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
            success && spec.response.event != null -> {
                if (!mediaType.isRelayMediaType(DesktopSse)) {
                    respond(HttpStatusCode.BadGateway)
                    return@coroutineScope
                }
                copyRequestId()
                respondBytesWriter(DesktopSse, status) {
                    try {
                        relaySse(
                            reply.body, spec.budget.responseBytes, deadline, checkNotNull(spec.budget.streamIdleTimeout),
                            requireFirstEvent = spec.response.event == BusinessSseEvent.Snapshot,
                        )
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
                        reply.body.readBounded(if (error) ErrorBytes else spec.budget.responseBytes)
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
    firstDeadline: TimeSource.Monotonic.ValueTimeMark,
    idle: Duration,
    requireFirstEvent: Boolean,
) {
    val buffer = ByteArray(8192)
    val errorLine = "event: error\n".encodeToByteArray()
    var until = firstDeadline
    var previousLf = false
    var frameBytes = 0
    var currentLimit = frameLimit
    var errorPrefix = true
    var comment = false
    var awaitingFirstEvent = requireFirstEvent
    while (true) {
        val count = withTimeout(until - TimeSource.Monotonic.markNow()) { body.readAvailable(buffer, 0, buffer.size) }
        if (count < 0) return
        if (count == 0) continue
        for (i in 0 until count) {
            val byte = buffer[i]
            val lf = byte == 10.toByte()
            if (frameBytes == 0) comment = byte == ':'.code.toByte()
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
                if (!comment) awaitingFirstEvent = false
                if (!awaitingFirstEvent) until = TimeSource.Monotonic.markNow() + idle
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
