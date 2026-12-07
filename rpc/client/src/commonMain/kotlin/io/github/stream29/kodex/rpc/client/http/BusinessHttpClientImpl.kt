package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.rpc.contract.http.*
import io.github.stream29.kodex.rpc.models.ActiveTextMaxChunkBytes
import io.github.stream29.kodex.rpc.models.ActiveTextMaxFieldBytes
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

public actual fun businessHttpClient(transport: BusinessHttpTransport): BusinessHttpClient = HttpBusinessClient(transport)

internal class HttpBusinessClient(
    private val transport: BusinessHttpTransport,
    private val mux: ClientSubscriptionMultiplexer? = null,
) : SessionHttpAttempts {
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R {
        require(route.response.event == null)
        val prepared = prepare(route, parameters, body)
        val canRetry = when (route.recovery) {
            BusinessRecovery.RetrySameQuery -> true
            else -> false
        }
        val failure = try {
            return send(route, prepared)
        } catch (failure: BusinessTransportUnavailable) {
            unconfirmedReply()
        } catch (failure: RejectedReply) {
            failure
        }
        if (!canRetry || !failure.transient || !mayRetry()) throw failure.publicFailure()
        delay(backoff(1))
        if (!mayRetry()) throw failure.publicFailure()
        return try {
            send(route, prepared)
        } catch (_: BusinessTransportUnavailable) {
            throw unconfirmedReply().publicFailure()
        } catch (failure: RejectedReply) {
            throw failure.publicFailure()
        }
    }

    override suspend fun <P, B, R> unaryOnce(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): R {
        require(route.response.event == null)
        val request = prepare(route, parameters, body).request()
        return sessionAttempt(route, request) { send(route, request) }
    }

    override fun <P, B, R> observeOnce(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, healthy: () -> Unit,
    ): Flow<R> {
        require(route.response == BusinessHttpResponse.Snapshot && route.recovery == BusinessRecovery.RefreshSnapshot)
        return flow {
            val prepared = prepare(route, parameters, body)
            val request = prepared.request()
            sessionAttempt(route, request) {
                stream(route, prepared, request, healthy) { deliver { emit(it) }; true }
            }
        }
    }

    private suspend fun <P, B, R> send(route: BusinessHttpRoute<P, B, R>, prepared: PreparedRequest): R =
        send(route, prepared.request())

    private suspend fun <P, B, R> send(route: BusinessHttpRoute<P, B, R>, request: BusinessHttpRequest): R =
        timed(route.wait + BusinessHttpClientDeadlineGrace) {
            coroutineScope {
                transport.open(this, request).use { reply ->
                    reply.requireSuccess(route, request)
                    if (route.response == BusinessHttpResponse.NoContent) {
                        if (reply.read(ByteArray(1), 0, 1) != -1) invalidReply()
                        @Suppress("UNCHECKED_CAST") // canonical 204 routes' response serializer is Unit
                        Unit as R
                    } else {
                        decodeReply { route.decodeValue(reply.readBounded(route.budget.responseBytes)) }
                    }
                }
            }
        }

    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> {
        val finite = route.recovery == BusinessRecovery.FiniteStream
        val single = route.recovery == BusinessRecovery.SingleSnapshot
        require(route.response == BusinessHttpResponse.Snapshot && (finite || single || route.recovery == BusinessRecovery.RefreshSnapshot))
        return flow {
            val prepared = prepare(route, parameters, body)
            if (finite || single) {
                try {
                    stream(route, prepared, {}) { emit(it); !single }
                } catch (_: BusinessTransportUnavailable) {
                    if (single) throw BusinessCallException(BusinessCallFailure.Transient)
                    throw unconfirmedReply().publicFailure()
                } catch (failure: RejectedReply) {
                    if (single && failure.transient && failure.error == null) {
                        throw BusinessCallException(BusinessCallFailure.Transient)
                    }
                    throw failure.publicFailure()
                }
            } else {
                recoverStream(mux) { _, healthy -> stream(route, prepared, healthy) { deliver { emit(it) }; true } }
            }
        }
    }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = flow {
        val route = GlobalBusinessRoutes.observeOAuthAttempt
        val p = BusinessParameters.Attempt(ref)
        val prepared = prepare(route, p, Unit)
        recoverStream(mux) { reconnect, healthy ->
            if (reconnect) {
                // Use a single GET inside the stream retry budget, not a second nested retry loop.
                val read = GlobalBusinessRoutes.getOAuthAttempt
                val current = send(read, prepare(read, p, Unit))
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
    ) {
        val route = AgentBusinessRoutes.followText
        var offset = start.offset
        recoverStream(mux) { _, healthy ->
            if (!deliver(isCurrent)) return@recoverStream
            stream(route, prepare(route, start.copy(offset = offset), Unit), healthy) { text ->
                if (!deliver(isCurrent)) return@stream false
                val next = decodeReply { BusinessUtf8.advance(offset, text) }
                if (next - offset > ActiveTextMaxChunkBytes.toUInt() || next > ActiveTextMaxFieldBytes.toUInt()) invalidReply()
                currentCoroutineContext().ensureActive()
                deliver { apply(offset, text) }
                offset = next
                true
            }
        }
    }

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
    ) = coroutineScope {
        if (mux != null && route.isMultiplexableStream()) {
            if (mux.stream(route, prepared, request.requestId, healthy, onValue)) return@coroutineScope
        }
        val first = TimeSource.Monotonic.markNow()
        // Server's admission/first payload clock wins; keep a small grace for its structured error.
        val firstBudget = route.wait + BusinessHttpClientDeadlineGrace
        val idle = checkNotNull(route.budget.streamIdleTimeout)
        val reply = timed(firstBudget) { transport.open(this, request) }
        reply.use {
            timed(firstBudget - first.elapsedNow()) { reply.requireSuccess(route, request) }
            val reader = SseReader(reply)
            val finite = route.recovery == BusinessRecovery.FiniteStream
            var ready = finite || route.recovery == BusinessRecovery.SingleSnapshot || route.response == BusinessHttpResponse.Text
            while (true) {
                val frame = reader.frame(
                    route.budget.responseBytes, if (ready) idle else idle.coerceAtMost(firstBudget - first.elapsedNow()), finite,
                ) ?: break
                when (val decoded = decodeReply { BusinessSse.decodeFrame(frame, checkNotNull(route.response.event), route.responseSerializer) }) {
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
    }
}

private class CallbackFailure(val original: Throwable) : Exception()
private inline fun <T> deliver(block: () -> T): T =
    try { block() } catch (failure: Throwable) { throw CallbackFailure(failure) }
internal class RejectedReply(
    val error: BusinessError?,
    val transient: Boolean,
    val ambiguousCommandError: BusinessError? = null,
) : Exception() {
    fun publicFailure() = BusinessCallException(error?.let(BusinessCallFailure::Reported) ?: BusinessCallFailure.Unconfirmed)
}

private suspend inline fun <T> sessionAttempt(
    route: BusinessHttpRoute<*, *, *>, request: BusinessHttpRequest, call: () -> T,
): T = try {
    call()
} catch (failure: CallbackFailure) {
    throw failure.original
} catch (_: BusinessTransportUnavailable) {
    currentCoroutineContext().ensureActive()
    throw BusinessCallException(
        if (request.nonReplayable) BusinessCallFailure.Unconfirmed else BusinessCallFailure.Transient,
    )
} catch (failure: RejectedReply) {
    currentCoroutineContext().ensureActive()
    // This path only diagnoses A03 failure; the error must not assert any command effect.
    val error = failure.error ?: failure.ambiguousCommandError?.copy(effect = BusinessEffect.Unknown)
    throw when {
        error != null -> BusinessCallException(BusinessCallFailure.Reported(error))
        failure.transient -> BusinessCallException(
            if (request.nonReplayable) BusinessCallFailure.Unconfirmed else BusinessCallFailure.Transient,
        )
        else -> InvalidSessionHttpReply(route.id, request.requestId)
    }
}

private suspend fun recoverStream(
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
        } catch (_: BusinessTransportUnavailable) {
            BusinessCallException(BusinessCallFailure.Unconfirmed)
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

private fun backoff(failures: Int, jitter: Double = Random.nextDouble(0.8, 1.2)): Duration =
    (BusinessSseInitialBackoff * (1 shl (failures - 1)) * jitter).coerceAtMost(BusinessSseMaxBackoff)

internal inline fun <T> decodeReply(decode: () -> T): T =
    try { decode() } catch (_: IllegalArgumentException) { invalidReply() }

internal fun invalidReply(): Nothing = throw RejectedReply(null, transient = false)
private fun unconfirmedReply(): RejectedReply = RejectedReply(null, transient = true)

internal suspend fun BusinessHttpReply.requireSuccess(route: BusinessHttpRoute<*, *, *>, request: BusinessHttpRequest) {
    val media = contentType?.substringBefore(';')?.trim()?.lowercase()
    if (status == route.response.status) {
        val expected = when (route.response) {
            BusinessHttpResponse.NoContent -> return
            BusinessHttpResponse.Snapshot, BusinessHttpResponse.Text -> "text/event-stream"
            else -> BusinessJsonContentType
        }
        if (media != expected) invalidReply()
        val charset = contentType?.split(';')?.drop(1)?.firstNotNullOfOrNull {
            val pair = it.trim().split('=', limit = 2)
            pair.getOrNull(1)?.trim()?.trim('"')?.takeIf { pair[0].trim().equals("charset", ignoreCase = true) }
        }
        if (charset != null && !charset.equals("utf-8", ignoreCase = true)) invalidReply()
        return
    }
    if (media == BusinessJsonContentType && requestId == request.requestId && status in 400..599) {
        val error = decodeReply { BusinessJson.decode(BusinessError.serializer(), readBounded(MaxErrorBytes)) }
        throw reportedError(route, request, this, error, committed = false)
    }
    throw RejectedReply(null, transient = status == 502 || status == 503 || status == 504)
}

internal fun reportedError(
    route: BusinessHttpRoute<*, *, *>, request: BusinessHttpRequest, reply: BusinessHttpReply, error: BusinessError,
    committed: Boolean,
): RejectedReply {
    if (request.requestId != reply.requestId || error.requestId != request.requestId ||
        (!committed && error.code.status != reply.status) ||
        (error.code !in CommonErrors && error.code !in route.domainErrors &&
            !(request.nonReplayable && error.code == BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED))
    ) invalidReply()
    if (request.nonReplayable && (error.effect == BusinessEffect.Unknown || error.code in CommandUnconfirmedCodes)) {
        // An intermediary/engine might have resent the request after its first admission. Even a
        // validated 401 (e.g. after changing the password) cannot establish that it did not run.
        return RejectedReply(null, transient = false, ambiguousCommandError = error)
    }
    return RejectedReply(error, transient = error.code == BusinessErrorCode.UNAVAILABLE)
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
        if (count > limit - data.size) invalidReply()
        data.write(chunk, endIndex = count)
    }
}

internal class SseReader(private val reply: BusinessHttpReply) {
    private val chunk = ByteArray(8192)
    private var pos = 0
    private var end = 0

    suspend fun frame(limit: Int, wait: Duration, allowEof: Boolean): ByteArray? {
        val startTime = TimeSource.Monotonic.markNow()
        val frame = Buffer()
        var newline = false
        // Error frames are checked against their own smaller budget before JSON decoding.
        var budget = limit
        while (true) {
            if (pos == end) {
                end = timed(wait - startTime.elapsedNow()) { reply.read(chunk, 0, chunk.size) }
                if (end == -1) {
                    if (allowEof && frame.size == 0L) return null
                    throw BusinessTransportUnavailable() // discard any unfinished frame
                }
                pos = 0
            }
            val start = pos
            while (pos < end) {
                val isNewline = chunk[pos++] == 10.toByte()
                if (frame.size + pos - start > budget) invalidReply()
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

internal suspend fun <T> timed(wait: Duration, block: suspend () -> T): T =
    (withTimeoutOrNull(wait) { TimedResult(block()) } ?: throw BusinessTransportUnavailable()).value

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

internal fun <P, B, R> prepare(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): PreparedRequest = try {
    val fields = route.url.encode(parameters)
    val path = route.pathTemplate.split('/').joinToString("/") { segment ->
        if (segment.startsWith('{')) escape(fields.path.getValue(segment.substring(1, segment.length - 1))) else segment
    }
    val target = if (fields.query.isEmpty()) path else path + fields.query.entries.joinToString("&", prefix = "?") {
        "${escape(it.key)}=${escape(it.value)}"
    }
    require(BusinessUtf8.byteCount(target) <= BusinessMaxUrlBytes.toUInt())
    val payload = route.requestSerializer?.let { BusinessJson.encode(it, body) }
    require(payload == null || BusinessUtf8.byteCount(payload) <= route.requestBytes.toUInt())
    PreparedRequest(
        route.method, target, payload, if (route.response.event == null) BusinessJsonContentType else "text/event-stream",
        route.businessProtocol,
        if (route.recovery == BusinessRecovery.NeverReplay) "${Clock.System.now().toEpochMilliseconds()}.${Uuid.random()}" else null,
        pathParams = fields.path,
        queryParams = fields.query,
    )
} catch (_: IllegalArgumentException) {
    throw BusinessCallException(BusinessCallFailure.NotSent)
}

private fun escape(token: String): String = buildString {
    for (byte in token.encodeToByteArray(throwOnInvalidSequence = true)) {
        val n = byte.toInt() and 255
        val c = n.toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-._~") append(c)
        else append('%').append("0123456789ABCDEF"[n shr 4]).append("0123456789ABCDEF"[n and 15])
    }
}
