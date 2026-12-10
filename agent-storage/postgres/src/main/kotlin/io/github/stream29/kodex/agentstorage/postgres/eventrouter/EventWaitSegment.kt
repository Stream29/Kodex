package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/** One bounded transport segment of a durable wait. The caller owns routing/authentication. */
public sealed interface EventWaitFrame<out T> {
    public data class Result<T>(public val value: T) : EventWaitFrame<T>
    public data object KeepAlive : EventWaitFrame<Nothing>
    public data class Reconnect(
        public val selectGroupId: UUID,
        public val remainingMs: Long?,
    ) : EventWaitFrame<Nothing>
}

/** Serialize only the transport frames; the route retains its existing result serializer. */
public fun EventWaitFrame<Nothing>.toSse(): String = when (this) {
    EventWaitFrame.KeepAlive -> ": keepalive\n\n"
    is EventWaitFrame.Reconnect -> "event: reconnect\ndata: ${
        Json.encodeToString(ReconnectData(selectGroupId.toString(), remainingMs))
    }\n\n"
    is EventWaitFrame.Result -> error("A result is serialized by its route")
}

@Serializable
private data class ReconnectData(val selectGroupId: String, val remainingMs: Long?)

/**
 * Emits keepalives and cuts the connection on [shutdown] or [maxSegment], without cancelling
 * or replacing the durable select group. A reconnect opens another segment with the same ID.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
public fun <T> eventWaitSegment(
    selectGroupId: UUID,
    timeoutAt: Instant?,
    shutdown: Deferred<Unit>?,
    clock: Clock = Clock.System,
    maxSegment: Duration = 5.minutes,
    heartbeat: Duration = 17.seconds,
    awaitResult: suspend () -> T,
): Flow<EventWaitFrame<T>> {
    require(maxSegment.isFinite() && maxSegment.isPositive())
    require(heartbeat.isFinite() && heartbeat.isPositive())
    return flow {
        coroutineScope {
            val result = async { awaitResult() }
            val started = TimeSource.Monotonic.markNow()
            fun reconnect() = EventWaitFrame.Reconnect(
                selectGroupId,
                timeoutAt?.let { (it - clock.now()).inWholeMilliseconds.coerceAtLeast(0L) },
            )
            try {
                while (true) {
                    val remaining = maxSegment - started.elapsedNow()
                    val frame = select {
                        result.onAwait { EventWaitFrame.Result(it) }
                        shutdown?.onAwait { reconnect() }
                        onTimeout(minOf(remaining, heartbeat).coerceAtLeast(Duration.ZERO)) {
                            if (remaining <= heartbeat) reconnect() else EventWaitFrame.KeepAlive
                        }
                    }
                    emit(frame)
                    if (frame !is EventWaitFrame.KeepAlive) break
                }
            } finally {
                result.cancel()
            }
        }
    }
}
