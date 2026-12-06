package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.rpc.models.AwaitTriggeredEvent
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.TimeSource

internal class AwaitEventObservation(
    val initial: AwaitTriggeredEvent?,
    /** Rechecks the current level after subscribing, then emits when satisfied. */
    val triggered: Flow<AwaitTriggeredEvent>,
)

internal class AwaitEventsCoordinator(
    private val observe: suspend (CliAwaitEventInput) -> AwaitEventObservation,
    private val clock: Clock = Clock.System,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    /** Validate and check every source before HTTP commits the SSE response. */
    suspend fun open(request: AwaitEventsRequest): Flow<AwaitEventsResult> {
        val started = timeSource.markNow()
        val timeout = try {
            val now = clock.now()
            request.timeoutAt(now)?.minus(now)
        } catch (_: IllegalArgumentException) {
            rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        }
        val sources = request.events.distinct().filterNot { it is CliAwaitEventInput.Timeout }.map { observe(it) }
        val ready = sources.mapNotNull { it.initial }
        return flow {
            val triggered = if (ready.isNotEmpty()) ready else {
                val remaining = timeout?.let { (it - started.elapsedNow()).coerceAtLeast(Duration.ZERO) }
                listOfNotNull(awaitFirst(sources, remaining))
            }
            emit(AwaitEventsResult(triggered, timedOut = triggered.isEmpty(), timestamp = clock.now()))
        }
    }

    private suspend fun awaitFirst(sources: List<AwaitEventObservation>, timeout: Duration?): AwaitTriggeredEvent? {
        suspend fun race(): AwaitTriggeredEvent = coroutineScope {
            val results = Channel<Result<AwaitTriggeredEvent>>(Channel.RENDEZVOUS)
            val readers = sources.map { source ->
                launch {
                    val outcome = try {
                        Result.success(source.triggered.firstOrNull() ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                    results.send(outcome)
                }
            }
            try {
                results.receive().getOrThrow()
            } finally {
                readers.forEach { it.cancel() }
                results.cancel()
            }
        }
        return if (timeout == null) race() else withTimeoutOrNull(timeout) { race() }
    }
}
