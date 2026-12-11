package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.eventrouter.eventWaitSegment
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.rpc.models.AwaitTriggeredEvent
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal class AwaitEventObservation(
    val initial: AwaitTriggeredEvent?,
    /** Checks the durable level after subscribing and on invalidations. */
    val triggered: Flow<AwaitTriggeredEvent>,
)

@OptIn(ExperimentalCoroutinesApi::class)
internal class AwaitEventsCoordinator(
    private val observe: suspend (CliAwaitEventInput) -> AwaitEventObservation,
    private val clock: Clock = Clock.System,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val segmentLimit: Duration = 90.seconds,
    private val keepalive: Duration = 17.seconds,
) {
    suspend fun open(request: AwaitEventsRequest): Flow<AwaitEventsResult> {
        val prepared = prepare(request)
        return flow { emit(prepared.await()) }
    }

    suspend fun openSegment(
        request: AwaitEventsRequest,
        draining: Deferred<Unit>,
        reconnectPayload: (Long?) -> JsonElement,
    ) = prepare(request).let { prepared ->
        eventWaitSegment(prepared.deadline, draining, clock, segmentLimit, keepalive, reconnectPayload) {
            prepared.await()
        }
    }

    private suspend fun prepare(request: AwaitEventsRequest): PreparedWait {
        val started = timeSource.markNow()
        val now = clock.now()
        val deadline = try {
            request.timeoutAt(now)
        } catch (_: IllegalArgumentException) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        }
        // Do not start streaming or return a ready result until all IDs have been checked.
        val sources = request.events.filterNot { it is CliAwaitEventInput.Timeout }.map { observe(it) }
        return PreparedWait(deadline) {
            val initial = sources.mapNotNull { it.initial }
            suspend fun firstEvent(): AwaitTriggeredEvent {
                if (sources.isEmpty()) awaitCancellation()
                return sources.map { it.triggered }.merge().firstOrNull()
                    ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE)
            }
            val triggered = initial.ifEmpty {
                val remaining = deadline?.let { (it - now - started.elapsedNow()).coerceAtLeast(Duration.ZERO) }
                listOfNotNull(if (remaining == null) firstEvent() else withTimeoutOrNull(remaining) { firstEvent() })
            }
            AwaitEventsResult(triggered, timedOut = triggered.isEmpty(), timestamp = clock.now())
        }
    }

    private class PreparedWait(val deadline: kotlin.time.Instant?, val await: suspend () -> AwaitEventsResult)
}
