package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessSseLimitReason
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.RoutingCall
import io.ktor.utils.io.ByteWriteChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import java.io.IOException
import kotlin.time.Duration

private val keepaliveBytes = BusinessSseKeepalive.encodeToByteArray()

// A53 and G136 are finite for recovery purposes, but their first frame must be accepted before HTTP 200.
internal fun BusinessHttpRoute<*, *, *>.awaitsFirstSnapshot(): Boolean =
    this == StatelessAgentRoutes.streamingContent ||
        this == GlobalBusinessRoutes.listUserNotificationHooks ||
        (response.event == BusinessSseEvent.Snapshot && recovery != BusinessRecovery.FiniteStream)

/** Validate within the one cold collection; probing the first frame would reopen the source. */
internal fun <R> BusinessHttpRoute<*, *, R>.validateStream(source: Flow<R>): Flow<R> {
    if (this != StatelessAgentRoutes.streamingContent) return source
    return flow {
        var first = true
        source.collect { value ->
            if (first) {
                check(value is StreamingContentFrame.Snapshot) { "A53 did not start with a streaming snapshot" }
                first = false
            }
            emit(value)
        }
        if (first) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
    }
}

/** Takes same-resource reads only. Waiting for this writer never creates an unbounded owner queue. */
internal suspend fun <P, B, R> RoutingCall.writeBusinessStream(
    spec: BusinessHttpRoute<P, B, R>,
    observation: BusinessObservation,
    subscriptions: CloudBusinessSubscriptions,
    lease: CloudBusinessSubscriptions.Lease,
    timing: BusinessIoTiming,
    open: suspend () -> Flow<R>,
) = withClientDisconnectCancellation {
    coroutineScope {
    val event = checkNotNull(spec.response.event)
    val idle = checkNotNull(spec.budget.streamIdleTimeout)
    fun frame(value: R): BusinessFrame =
        subscriptions.encodeFrame(BusinessSse.frame(event, spec.responseSerializer, value), spec.budget.responseBytes)

    val source = spec.validateStream(beforeFirst(spec, observation, lease, open))
    val updates = Channel<R>(Channel.RENDEZVOUS)
    val reader = launch {
        try {
            // End the underlying subscription on revocation even when its source is idle.
            lease.whileValid { source.collect { updates.send(it) } }
            updates.close()
        } catch (failure: CancellationException) {
            updates.close(failure)
            throw failure
        } catch (failure: Exception) {
            updates.close(failure)
        }
    }

    var pendingFirst: BusinessFrame? = null
    try {
        if (spec.awaitsFirstSnapshot()) {
            val firstValue = beforeFirst(spec, observation, lease) {
                val result = updates.receiveCatching()
                if (result.isClosed) {
                    throw result.exceptionOrNull() ?: BusinessRejected(BusinessErrorCode.UNAVAILABLE)
                }
                result // A current snapshot can legitimately be a nullable value.
            }
            pendingFirst = frame(firstValue.getOrThrow())
        }
        if (observation.remaining(spec.wait) == Duration.ZERO) throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
        lease.ensureActive()
        response.header("X-Accel-Buffering", "no")
        observation.observeTransport(this@writeBusinessStream, coroutineContext.job)
        val content = object : OutgoingContent.WriteChannelContent() {
            override val contentType: ContentType = ContentType.parse(BusinessSseContentType)
            override val status: HttpStatusCode = HttpStatusCode.OK

            override suspend fun writeTo(channel: ByteWriteChannel) {
                observation.sseHandshake()
                var first = true
                suspend fun write(bytes: ByteArray, businessFrame: Boolean = true) {
                    try {
                        lease.whileValid { channel.writeFrame(bytes, timing.write, lease::ensureActive) }
                    } catch (failure: BusinessSubscriptionStopped) {
                        // If a frame was interrupted, don't append an error to its partial bytes.
                        throw BusinessInterruptedFrame(failure)
                    } catch (failure: IOException) {
                        if (failure is BusinessSlowWriter) throw failure
                        throw BusinessFrameWriteFailure(failure)
                    }
                    if (first) {
                        first = false
                        lease.firstFrameWritten()
                    }
                    if (businessFrame) observation.firstFrame()
                }
                try {
                    val initial = pendingFirst
                    pendingFirst = null
                    if (initial != null) initial.use { write(it.bytes) }
                    else write(keepaliveBytes, businessFrame = false)
                    while (true) {
                        val next = next(lease, updates, minOf(timing.keepalive, idle))
                        if (next == null) {
                            if (timing.keepalive >= idle) {
                                throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED, message = "Stream idle for $idle.")
                            }
                            write(keepaliveBytes, businessFrame = false)
                        } else if (next.isClosed) {
                            next.exceptionOrNull()?.let { throw it }
                            observation.finish(BusinessOutcome.Eof, 200)
                            break
                        } else {
                            frame(next.getOrThrow()).use { write(it.bytes) }
                        }
                    }
                } catch (failure: BusinessInterruptedFrame) {
                    observation.observeWriteFailure(failure)
                    observation.error(failure.stopped, 200)
                    channel.cancel(failure)
                    abortBusinessTransport(failure)
                } catch (failure: BusinessSlowWriter) {
                    observation.observeWriteFailure(failure)
                    observation.finish(BusinessOutcome.SlowWriter, 200, BusinessErrorCode.DEADLINE_EXCEEDED, BusinessSseLimitReason.SlowWriter)
                    channel.cancel(failure)
                    abortBusinessTransport(failure)
                } catch (failure: CancellationException) {
                    observation.isWriteInterrupted(this@writeBusinessStream, failure)
                    channel.cancel(failure)
                    throw failure
                } catch (failure: BusinessFrameWriteFailure) {
                    observation.observeWriteFailure(failure)
                    observation.finish(BusinessOutcome.Cancelled, 200)
                    channel.cancel(failure)
                    abortBusinessTransport(failure)
                } catch (failure: Exception) {
                    // Known read/authorization error between complete frames; no second HTTP response.
                    val error = observation.classifyBusinessFailure(failure)
                    val stale = isStaleStreamingCursor(spec.id, error.code)
                    if (!stale) observation.finishFailure(failure, error, 200)
                    val writeFailure = try {
                        val terminal = BusinessSse.frame(BusinessSseEvent.Error, BusinessError.serializer(), error)
                        subscriptions.encodeFrame(terminal, spec.budget.responseBytes).use {
                            channel.writeFrame(it.bytes, timing.write)
                        }
                        null
                    } catch (cancelled: CancellationException) {
                        observation.isWriteInterrupted(this@writeBusinessStream, cancelled)
                        cancelled
                    } catch (cause: Exception) {
                        observation.observeWriteFailure(cause)
                        when (cause) {
                            is BusinessSlowWriter -> observation.terminalWriteLimited(BusinessSseLimitReason.SlowWriter)
                            is BusinessRejected -> cause.sseLimit?.let(observation::terminalWriteLimited)
                        }
                        cause
                    }
                    if (stale) observation.finishStaleCursor(this@writeBusinessStream, failure, error, writeFailure)
                    if (writeFailure != null) {
                        channel.cancel(writeFailure)
                        if (writeFailure is CancellationException) throw writeFailure
                        abortBusinessTransport(writeFailure)
                    }
                }
            }
        }
        observation.respond(this@writeBusinessStream, bytes = null) { respond(content) }
    } finally {
        pendingFirst?.close()
        reader.cancel()
        updates.cancel()
    }
    }
}

internal class BusinessFrame(val bytes: ByteArray, private val quota: AutoCloseable) : AutoCloseable by quota

internal fun CloudBusinessSubscriptions.encodeFrame(text: String, maxBytes: Int): BusinessFrame {
    val size = BusinessUtf8.byteCount(text)
    if (size > maxBytes.toUInt()) {
        throw BusinessRejected(BusinessErrorCode.RESPONSE_LIMIT, message = "SSE frame of $size bytes exceeds $maxBytes bytes.")
    }
    val quota = reserveFrame(size.toInt())
    return try {
        BusinessFrame(text.encodeToByteArray(), quota)
    } catch (failure: Throwable) {
        quota.close()
        throw failure
    }
}

private suspend fun <T> beforeFirst(
    spec: BusinessHttpRoute<*, *, *>,
    observation: BusinessObservation,
    lease: CloudBusinessSubscriptions.Lease,
    block: suspend () -> T,
): T = withTimeoutOrNull(observation.remaining(spec.wait)) { lease.whileValid(block) }
    ?: throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun <R> next(lease: CloudBusinessSubscriptions.Lease, updates: Channel<R>, wait: Duration) =
    select {
        lease.ended.onAwait { throw it }
        updates.onReceiveCatching { it }
        onTimeout(wait.inWholeMilliseconds) { null }
    }

internal suspend fun ByteWriteChannel.writeFrame(bytes: ByteArray, wait: Duration, beforeChunk: suspend () -> Unit = {}) {
    val maxFrameWait = wait * 4
    val written = withTimeoutOrNull(maxFrameWait) {
        writeBusinessBytes(bytes) { write ->
            withTimeoutOrNull(wait) {
                beforeChunk()
                write()
                true
            } ?: throw BusinessSlowWriter(wait)
        }
        true
    }
    if (written != true) throw BusinessSlowWriter(maxFrameWait)
}

internal class BusinessSlowWriter(wait: Duration) : IOException("SSE socket write exceeded $wait.")
internal class BusinessInterruptedFrame(val stopped: BusinessSubscriptionStopped) : IOException("SSE frame interrupted.", stopped)
internal class BusinessFrameWriteFailure(cause: Throwable) : IOException("SSE frame write failed.", cause)
