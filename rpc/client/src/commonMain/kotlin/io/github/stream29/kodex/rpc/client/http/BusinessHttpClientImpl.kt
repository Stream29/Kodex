package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.rpc.contract.http.*
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

public actual fun businessHttpClient(protocolVersion: String, transport: BusinessHttpTransport): BusinessHttpClient =
    HttpBusinessClient(protocolVersion, transport)

internal class HttpBusinessClient(
    private val protocolVersion: String,
    private val transport: BusinessHttpTransport,
    private val mux: ClientSubscriptionMultiplexer? = null,
) : SessionHttpAttempts {
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R {
        require(route.response.event == null)
        val prepared = prepare(protocolVersion, route, parameters, body)
        val canRetry = when (route.recovery) {
            BusinessRecovery.RetrySameQuery -> true
            else -> false
        }
        val failure = try {
            return send(route, prepared)
        } catch (failure: BusinessTransportUnavailable) {
            unconfirmedReply(route.id, failure)
        } catch (failure: RejectedReply) {
            failure
        }
        if (!canRetry || !failure.transient || !mayRetry()) throw failure.publicFailure()
        delay(backoff(1))
        if (!mayRetry()) throw failure.publicFailure()
        return try {
            send(route, prepared)
        } catch (failure: BusinessTransportUnavailable) {
            throw unconfirmedReply(route.id, failure).publicFailure()
        } catch (failure: RejectedReply) {
            throw failure.publicFailure()
        }
    }

    override suspend fun <P, B, R> unaryOnce(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): R {
        require(route.response.event == null)
        val request = prepare(protocolVersion, route, parameters, body).request()
        return sessionAttempt(route, request) { send(route, request) }
    }

    override fun <P, B, R> observeOnce(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, healthy: () -> Unit,
    ): Flow<R> {
        require(route.response == BusinessHttpResponse.Snapshot && route.recovery == BusinessRecovery.RefreshSnapshot)
        return flow {
            val prepared = prepare(protocolVersion, route, parameters, body)
            val request = prepared.request()
            sessionAttempt(route, request) {
                stream(route, prepared, request, healthy) { deliver { emit(it) }; true }
            }
        }
    }

    private suspend fun <P, B, R> send(route: BusinessHttpRoute<P, B, R>, prepared: PreparedRequest): R =
        send(route, prepared.request())

    private suspend fun <P, B, R> send(route: BusinessHttpRoute<P, B, R>, request: BusinessHttpRequest): R =
        withReplyContext(route.id, request) {
          timed(route.wait + BusinessHttpClientDeadlineGrace, "waiting for ${route.id} response") {
            coroutineScope {
                transport.open(this, request).use { reply ->
                    reply.requireSuccess(route, request)
                    if (route.response == BusinessHttpResponse.NoContent) {
                        if (reply.read(ByteArray(1), 0, 1) != -1) {
                            invalidReply("HTTP ${reply.status} contained a body; expected no content")
                        }
                        @Suppress("UNCHECKED_CAST") // canonical 204 routes' response serializer is Unit
                        Unit as R
                    } else {
                        decodeReply("JSON response (HTTP ${reply.status})") {
                            route.decodeValue(reply.readBounded(route.budget.responseBytes))
                        }
                    }
                }
            }
          }
        }

    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> {
        val finite = route.recovery == BusinessRecovery.FiniteStream
        val single = route.recovery == BusinessRecovery.SingleSnapshot
        require(route.response == BusinessHttpResponse.Snapshot && (finite || single || route.recovery == BusinessRecovery.RefreshSnapshot))
        return flow {
            val prepared = prepare(protocolVersion, route, parameters, body)
            if (finite || single) {
                try {
                    stream(route, prepared, {}) { emit(it); !single }
                } catch (failure: BusinessTransportUnavailable) {
                    throw BusinessCallException(BusinessCallFailure.Transient, route.id, cause = failure)
                } catch (failure: RejectedReply) {
                    if (failure.transient && failure.error == null) {
                        throw failure.publicFailure(BusinessCallFailure.Transient)
                    }
                    throw failure.publicFailure()
                }
            } else {
                recoverStream(route.id, mux) { _, healthy -> stream(route, prepared, healthy) { deliver { emit(it) }; true } }
            }
        }
    }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = flow {
        val route = GlobalBusinessRoutes.observeOAuthAttempt
        val p = BusinessParameters.Attempt(ref)
        val prepared = prepare(protocolVersion, route, p, Unit)
        recoverStream(route.id, mux) { reconnect, healthy ->
            if (reconnect) {
                // Use a single GET inside the stream retry budget, not a second nested retry loop.
                val read = GlobalBusinessRoutes.getOAuthAttempt
                val current = send(read, prepare(protocolVersion, read, p, Unit))
                deliver { emit(current) }
                if (current is OAuthAttemptState.Terminal) return@recoverStream
            }
            stream(route, prepared, healthy) {
                deliver { emit(it) }
                it !is OAuthAttemptState.Terminal
            }
        }
    }

    override suspend fun followText(
        start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit,
    ): Unit = retiredAgentHttpMethod("stateless StreamingContent")

    private suspend fun <P, B, R> stream(
        route: BusinessHttpRoute<P, B, R>,
        prepared: PreparedRequest,
        healthy: () -> Unit,
        onValue: suspend (R) -> Boolean,
    ): Unit = stream(route, prepared, prepared.request(), healthy, onValue)

    private suspend fun <P, B, R> stream(
        route: BusinessHttpRoute<P, B, R>,
        prepared: PreparedRequest,
        request: BusinessHttpRequest,
        healthy: () -> Unit,
        onValue: suspend (R) -> Boolean,
    ) = withReplyContext(route.id, request) { coroutineScope {
        if (mux != null && route.isMultiplexableStream()) {
            if (mux.stream(route, prepared, request.requestId, healthy, onValue)) return@coroutineScope
        }
        val first = TimeSource.Monotonic.markNow()
        // Server's admission/first payload clock wins; keep a small grace for its structured error.
        val firstBudget = route.wait + BusinessHttpClientDeadlineGrace
        val idle = checkNotNull(route.budget.streamIdleTimeout)
        val reply = timed(firstBudget, "opening ${route.id} stream") { transport.open(this, request) }
        reply.use {
            timed(firstBudget - first.elapsedNow(), "validating ${route.id} stream response") { reply.requireSuccess(route, request) }
            val reader = SseReader(reply)
            val finite = route.recovery == BusinessRecovery.FiniteStream
            var ready = finite || route.recovery == BusinessRecovery.SingleSnapshot || route.response == BusinessHttpResponse.Text
            while (true) {
                val frame = reader.frame(
                    route.budget.responseBytes, if (ready) idle else idle.coerceAtMost(firstBudget - first.elapsedNow()), finite,
                ) ?: break
                when (val decoded = decodeReply("SSE frame (HTTP ${reply.status})") {
                    BusinessSse.decodeFrame(frame, checkNotNull(route.response.event), route.responseSerializer)
                }) {
                    null -> if (ready && first.elapsedNow() >= BusinessSseKeepaliveInterval) healthy()
                    is BusinessSseFrame.Error -> throw reportedError(route, request, reply, decoded.error, committed = true)
                    is BusinessSseFrame.Value -> {
                        ready = true
                        if (first.elapsedNow() >= BusinessSseKeepaliveInterval) healthy()
                        if (!onValue(decoded.value)) break
                    }
                }
            }
        }
    } }
}

private class CallbackFailure(val original: Throwable) : Exception()
private inline fun <T> deliver(block: () -> T): T =
    try { block() } catch (failure: Throwable) { throw CallbackFailure(failure) }
internal class RejectedReply(
    val error: BusinessError?,
    val transient: Boolean,
    val ambiguousCommandError: BusinessError? = null,
    val routeId: String? = null,
    val detail: String? = null,
    cause: Throwable? = null,
    val requestId: String? = null,
) : Exception(detail, cause) {
    val diagnostic: String?
        get() = listOfNotNull(
            detail,
            ambiguousCommandError?.let { formatBusinessCallFailureMessage(BusinessCallFailure.Reported(it)) },
            requestId?.takeUnless { it == error?.requestId || it == ambiguousCommandError?.requestId || detail?.contains("requestId=$it") == true }
                ?.let { "requestId=$it" },
        ).joinToString("; ").ifEmpty { null }

    fun publicFailure(failure: BusinessCallFailure = error?.let(BusinessCallFailure::Reported) ?: BusinessCallFailure.Unconfirmed) =
        BusinessCallException(failure, routeId, diagnostic, cause, error ?: ambiguousCommandError)
}

internal inline fun <T> withReplyContext(routeId: String, request: BusinessHttpRequest, block: () -> T): T =
    try { block() } catch (failure: RejectedReply) {
        val sourceRoute = failure.routeId?.takeIf { it != routeId }
        val target = "${request.method} ${request.target}"
        val detail = listOfNotNull(
            failure.detail,
            target.takeUnless { failure.detail?.contains(it) == true || failure.cause?.message?.contains(it) == true },
            sourceRoute?.let { "source route=$it; $routeId requestId=${request.requestId}" },
        ).joinToString("; ").ifEmpty { null }
        throw RejectedReply(
            failure.error, failure.transient, failure.ambiguousCommandError,
            routeId, detail, failure.cause, failure.requestId ?: request.requestId,
        )
    } catch (failure: BusinessTransportUnavailable) {
        throw BusinessTransportUnavailable("HTTP call $routeId ${request.method} ${request.target}; requestId=${request.requestId}", failure)
    }

private suspend inline fun <T> sessionAttempt(
    route: BusinessHttpRoute<*, *, *>, request: BusinessHttpRequest, call: () -> T,
): T = try {
    call()
} catch (failure: CallbackFailure) {
    throw failure.original
} catch (failure: BusinessTransportUnavailable) {
    currentCoroutineContext().ensureActive()
    throw BusinessCallException(
        if (request.nonReplayable) BusinessCallFailure.Unconfirmed else BusinessCallFailure.Transient,
        route.id, cause = failure,
    )
} catch (failure: RejectedReply) {
    currentCoroutineContext().ensureActive()
    // A diagnostic must not assert an effect for an ambiguous command.
    val error = failure.error ?: failure.ambiguousCommandError?.copy(effect = BusinessEffect.Unknown)
    throw when {
        error != null -> BusinessCallException(BusinessCallFailure.Reported(error), route.id, failure.detail, failure.cause)
        failure.transient -> BusinessCallException(
            if (request.nonReplayable) BusinessCallFailure.Unconfirmed else BusinessCallFailure.Transient,
            route.id, failure.diagnostic, failure.cause,
        )
        else -> InvalidSessionHttpReply(
            route.id, request.requestId,
            listOfNotNull(
                if (failure.requestId == request.requestId) failure.detail else failure.diagnostic,
                (failure.cause as? BusinessWireException)?.message,
            ).joinToString("; ").ifEmpty { null },
            failure.cause,
        )
    }
}

private suspend fun recoverStream(
    routeId: String,
    mux: ClientSubscriptionMultiplexer?,
    run: suspend (reconnect: Boolean, healthy: () -> Unit) -> Unit,
) {
    var failures = 0
    var reconnect = false
    while (true) {
        val last = try {
            // Neither an immediate first snapshot nor a silent connection is evidence of recovery.
            run(reconnect) { failures = 0 }
            return
        } catch (failure: CallbackFailure) {
            throw failure.original
        } catch (failure: BusinessTransportUnavailable) {
            BusinessCallException(BusinessCallFailure.Unconfirmed, routeId, cause = failure)
        } catch (failure: RejectedReply) {
            if (!failure.transient) throw failure.publicFailure()
            failure.publicFailure()
        }
        currentCoroutineContext().ensureActive()
        if (++failures >= BusinessSseMaxConsecutiveFailures) throw last
        delay(backoff(failures, mux?.reconnectJitter() ?: Random.nextDouble(0.8, 1.2)))
        reconnect = true
    }
}

internal fun backoff(failures: Int, jitter: Double = Random.nextDouble(0.8, 1.2)): Duration =
    (BusinessSseInitialBackoff * (1 shl (failures - 1)) * jitter).coerceAtMost(BusinessSseMaxBackoff)

internal inline fun <T> decodeReply(label: String = "response payload", decode: () -> T): T =
    try { decode() } catch (failure: IllegalArgumentException) {
        invalidReply("Could not decode $label", failure)
    }

internal fun invalidReply(detail: String, cause: Throwable? = null): Nothing =
    throw RejectedReply(null, transient = false, detail = detail, cause = cause)

private fun unconfirmedReply(routeId: String, cause: Throwable, requestId: String? = null): RejectedReply =
    RejectedReply(null, transient = true, routeId = routeId, cause = cause, requestId = requestId)

internal suspend fun BusinessHttpReply.requireSuccess(route: BusinessHttpRoute<*, *, *>, request: BusinessHttpRequest) {
    val media = replyMediaType()
    if (status == route.successStatus) {
        val expected = when (route.response) {
            BusinessHttpResponse.NoContent -> return
            BusinessHttpResponse.Snapshot, BusinessHttpResponse.Text -> "text/event-stream"
            else -> BusinessJsonContentType
        }
        if (media != expected) throw unexpectedReply(route, request, "expected Content-Type $expected")
        val charset = contentType?.split(';')?.drop(1)?.firstNotNullOfOrNull {
            val pair = it.trim().split('=', limit = 2)
            pair.getOrNull(1)?.trim()?.trim('"')?.takeIf { pair[0].trim().equals("charset", ignoreCase = true) }
        }
        if (charset != null && !charset.equals("utf-8", ignoreCase = true)) {
            throw unexpectedReply(route, request, "non-UTF-8 charset; expected UTF-8")
        }
        return
    }
    if (media == BusinessJsonContentType && requestId == request.requestId && status in 400..599) {
        val bytes = readBounded(MaxErrorBytes)
        val error = try {
            BusinessJson.decode(BusinessError.serializer(), bytes)
        } catch (failure: IllegalArgumentException) {
            throw unexpectedReply(route, request, "invalid JSON error response", failure)
        }
        throw reportedError(route, request, this, error, committed = false)
    }
    val reason = when {
        status !in 400..599 -> "expected HTTP ${route.successStatus}"
        media != BusinessJsonContentType -> "expected HTTP ${route.successStatus} or a JSON business error"
        else -> "error response request ID did not match this request"
    }
    throw unexpectedReply(route, request, reason)
}

private fun BusinessHttpReply.replyMediaType(): String? = contentType?.substringBefore(';')?.trim()?.lowercase()

private suspend fun BusinessHttpReply.unexpectedReply(
    route: BusinessHttpRoute<*, *, *>, request: BusinessHttpRequest, reason: String,
    cause: Throwable? = null,
): RejectedReply {
    val content = when (val media = replyMediaType()) {
        null -> "no Content-Type"
        BusinessJsonContentType, "text/event-stream", "text/html", "text/plain" -> media
        else -> "unrecognized Content-Type"
    }
    var diagnosticCause = cause
    val transient = status in setOf(502, 503, 504) && replyMediaType() != BusinessJsonContentType
    // Proxy diagnostics are bounded and must not include reflected credentials.
    val sample = if ((transient || route.scope == BusinessScope.Directory) && content in setOf("text/html", "text/plain")) {
        val bytes = ByteArray(512)
        var count = 0
        try {
            timed(Duration.parse("500ms"), "reading HTTP error response sample") {
                while (count < bytes.size) {
                    val read = read(bytes, count, bytes.size - count)
                    if (read <= 0) break
                    count += read
                }
            }
        } catch (failure: BusinessTransportUnavailable) {
            diagnosticCause = failure
        }
        val text = bytes.decodeToString(0, count)
        // A proxy body can still quote a request header or cookie. Omit the sample in that case,
        // including references cut off at the end of the bounded read.
        text.takeUnless { proxyCredentialMarker.containsMatchIn(it) }.orEmpty()
    } else ""
    val detail = "${request.method} ${request.target}: Unexpected HTTP $status ($content): $reason" +
        if (sample.isEmpty()) "" else "\n$sample"
    return RejectedReply(
        null, transient = transient, routeId = route.id,
        detail = detail.takeUnless { transient },
        cause = if (transient) BusinessTransportUnavailable(detail, diagnosticCause) else diagnosticCause,
        requestId = request.requestId,
    )
}

private val proxyCredentialMarker = Regex(
    """(?i)\b(?:authorization|bearer|cookie|kodex_session|api[_-]?key|password|token|secret|verifier)\b|sk-[a-z0-9_-]+|eyJ[a-z0-9_-]+""",
)

internal fun reportedError(
    route: BusinessHttpRoute<*, *, *>, request: BusinessHttpRequest, reply: BusinessHttpReply, error: BusinessError,
    committed: Boolean,
): RejectedReply {
    val invalid = when {
        request.requestId != reply.requestId -> "response header request ID did not match this request"
        error.requestId != request.requestId -> "error request ID did not match this request"
        !committed && error.code.status != reply.status -> "error code ${error.code} requires HTTP ${error.code.status}"
        error.code !in CommonErrors && error.code !in route.domainErrors &&
            !(request.nonReplayable && error.code == BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED) ->
            "error code ${error.code} is not declared for this route"
        else -> null
    }
    if (invalid != null) invalidReply("Inconsistent HTTP ${reply.status} ${if (committed) "SSE error frame" else "error response"}: $invalid")
    val detail = if (committed) "SSE terminal error (HTTP ${reply.status})" else null
    if (request.nonReplayable && (error.effect == BusinessEffect.Unknown || error.code in CommandUnconfirmedCodes)) {
        // An intermediary/engine might have resent the request after its first admission. Even a
        // validated 401 (e.g. after changing the password) cannot establish that it did not run.
        return RejectedReply(null, transient = false, ambiguousCommandError = error, routeId = route.id, detail = detail)
    }
    return RejectedReply(error, transient = error.code == BusinessErrorCode.UNAVAILABLE, routeId = route.id, detail = detail)
}

private val CommandUnconfirmedCodes = setOf(
    BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, BusinessErrorCode.UNAVAILABLE,
    BusinessErrorCode.UNAUTHENTICATED, BusinessErrorCode.FORBIDDEN, BusinessErrorCode.INVALID_REQUEST,
    BusinessErrorCode.REQUEST_TOO_LARGE, BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE,
)

internal val CommonErrors = setOf(
    BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAUTHENTICATED, BusinessErrorCode.FORBIDDEN,
    BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER, BusinessErrorCode.REQUEST_TOO_LARGE,
    BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE, BusinessErrorCode.BUSY, BusinessErrorCode.INTERNAL,
    BusinessErrorCode.UNAVAILABLE, BusinessErrorCode.RESPONSE_LIMIT, BusinessErrorCode.DEADLINE_EXCEEDED,
)
private const val MaxErrorBytes = 16 * 1024

private suspend fun BusinessHttpReply.readBounded(limit: Int): ByteArray {
    val data = Buffer()
    val chunk = ByteArray(minOf(8192, limit + 1))
    while (true) {
        val count = read(chunk, 0, minOf(chunk.size, limit - data.size.toInt() + 1))
        if (count == -1) return data.readByteArray()
        if (count > limit - data.size) invalidReply("HTTP $status response body exceeds $limit bytes")
        data.write(chunk, endIndex = count)
    }
}

internal class SseReader(
    private val reply: BusinessHttpReply,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val chunk = ByteArray(8192)
    private var pos = 0
    private var end = 0

    suspend fun frame(
        limit: Int, wait: Duration, allowEof: Boolean,
        onBusinessStart: (suspend () -> Unit)? = null,
    ): ByteArray? {
        val startTime = timeSource.markNow()
        val maxFrameWait = wait * 3
        var lastProgress = startTime
        val frame = Buffer()
        var newline = false
        // Error frames are checked against their own smaller budget before JSON decoding.
        var budget = limit
        while (true) {
            if (pos == end) {
                val budget = minOf(wait - lastProgress.elapsedNow(), maxFrameWait - startTime.elapsedNow())
                end = timed(budget, "reading SSE frame (HTTP ${reply.status}, ${frame.size} bytes received)") {
                    reply.read(chunk, 0, chunk.size)
                }
                if (end == -1) {
                    if (allowEof && frame.size == 0L) return null
                    val stage = if (frame.size == 0L) "before the next SSE frame" else "in an SSE frame after ${frame.size} bytes"
                    throw BusinessTransportUnavailable("Unexpected EOF $stage (HTTP ${reply.status})")
                }
                if (end > 0) lastProgress = timeSource.markNow()
                pos = 0
            }
            val start = pos
            if (frame.size == 0L && pos < end && chunk[pos] != ':'.code.toByte()) onBusinessStart?.invoke()
            while (pos < end) {
                val isNewline = chunk[pos++] == 10.toByte()
                if (frame.size + pos - start > budget) invalidReply("SSE frame (HTTP ${reply.status}) exceeds $budget bytes")
                if (newline && isNewline) {
                    frame.write(chunk, start, pos)
                    return frame.readByteArray()
                }
                // The first line determines the error-only budget; it is always ASCII.
                if (isNewline && frame.size + pos - start == 13L &&
                    prefixMatches(frame, chunk, start, pos, "event: error\n")
                ) budget = minOf(limit, MaxErrorBytes)
                newline = isNewline
            }
            frame.write(chunk, start, pos)
        }
    }
}

private fun prefixMatches(buffer: Buffer, bytes: ByteArray, start: Int, end: Int, prefix: String): Boolean {
    val previous = buffer.copy().readByteArray()
    return previous.indices.all { previous[it] == prefix[it].code.toByte() } &&
        (start until end).all { bytes[it] == prefix[previous.size + it - start].code.toByte() }
}

internal suspend fun <T> timed(wait: Duration, label: String, block: suspend () -> T): T =
    (withTimeoutOrNull(wait) { TimedResult(block()) }
        ?: throw BusinessTransportUnavailable("Timed out after ${wait.coerceAtLeast(Duration.ZERO)} $label")).value

private class TimedResult<T>(val value: T)

internal class PreparedRequest(
    val method: BusinessHttpMethod,
    val target: String,
    val body: String?,
    val accept: String,
    val protocol: String,
    val commandNonce: String?,
    val pathParams: Map<String, String> = emptyMap(),
    val queryParams: Map<String, String> = emptyMap(),
) {
    fun request() = BusinessHttpRequest(method, target, body, accept, protocol, Uuid.random().toString(), commandNonce)
}

internal fun <P, B, R> prepare(
    protocolVersion: String,
    route: BusinessHttpRoute<P, B, R>,
    parameters: P,
    body: B,
): PreparedRequest = try {
    val fields = route.url.encode(parameters)
    val path = route.pathTemplate.split('/').joinToString("/") { segment ->
        if (segment.startsWith('{')) escape(fields.path.getValue(segment.substring(1, segment.length - 1))) else segment
    }
    val target = if (fields.query.isEmpty()) path else path + fields.query.entries.joinToString("&", prefix = "?") {
        "${escape(it.key)}=${escape(it.value)}"
    }
    require(BusinessUtf8.byteCount(target) <= BusinessMaxUrlBytes.toUInt()) { "Request URL exceeds $BusinessMaxUrlBytes bytes" }
    val payload = route.requestSerializer?.let { BusinessJson.encode(it, body) }
    require(payload == null || BusinessUtf8.byteCount(payload) <= route.requestBytes.toUInt()) {
        "Request body exceeds ${route.requestBytes} bytes"
    }
    PreparedRequest(
        route.method, target, payload, if (route.response.event == null) BusinessJsonContentType else "text/event-stream",
        protocolVersion,
        if (route.recovery == BusinessRecovery.NeverReplay) "${Clock.System.now().toEpochMilliseconds()}.${Uuid.random()}" else null,
        pathParams = fields.path,
        queryParams = fields.query,
    )
} catch (failure: IllegalArgumentException) {
    throw BusinessCallException(BusinessCallFailure.NotSent, route.id, cause = failure)
}

private fun escape(token: String): String = buildString {
    for (byte in token.encodeToByteArray(throwOnInvalidSequence = true)) {
        val n = byte.toInt() and 255
        val c = n.toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-._~") append(c)
        else append('%').append("0123456789ABCDEF"[n shr 4]).append("0123456789ABCDEF"[n and 15])
    }
}
