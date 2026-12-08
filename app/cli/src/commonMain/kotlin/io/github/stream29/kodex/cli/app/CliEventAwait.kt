@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull

private const val EventReconnectLimit = 8

/** Reconnects finite SSE attempts without resetting the command's timeout budget. */
internal suspend fun awaitCliEvents(
    global: GlobalBusiness,
    request: AwaitEventsRequest,
    now: () -> Instant,
    timeSource: TimeSource,
): AwaitEventsResult {
    val started = timeSource.markNow()
    val wallStart = now()
    // Check representability against wall time once; wall-clock changes cannot extend the wait.
    val timeout = request.timeoutAt(wallStart)?.minus(wallStart)
    fun remainingTime() = timeout?.minus(started.elapsedNow())

    suspend fun awaitResult(): AwaitEventsResult? {
        var reconnects = 0
        var backoff = 100.milliseconds
        var transientFailure: BusinessCallException? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val remaining = remainingTime()
            if (remaining != null && remaining <= Duration.ZERO) return null
            val attempt = if (reconnects > 0 && remaining != null) {
                AwaitEventsRequest(
                    request.events.filterNot { it is CliAwaitEventInput.Timeout } +
                        CliAwaitEventInput.Timeout(remaining.inWholeMilliseconds.coerceAtLeast(1L)),
                )
            } else {
                request
            }

            val result = try {
                global.awaitEvents(attempt).firstOrNull()
            } catch (failure: BusinessCallException) {
                val reported = failure.failure as? BusinessCallFailure.Reported
                if (failure.failure != BusinessCallFailure.Transient && reported?.error?.code != BusinessErrorCode.UNAVAILABLE) {
                    throw failure
                }
                transientFailure = failure
                null
            }
            currentCoroutineContext().ensureActive()
            val timeLeft = remainingTime()
            if (timeLeft != null && timeLeft <= Duration.ZERO) return null
            if (result != null) return result
            if (reconnects == EventReconnectLimit) {
                throw IllegalStateException(
                    "Event wait could not reconnect after $reconnects retries.".withFailureDiagnostic(transientFailure),
                    transientFailure,
                )
            }
            delay(if (timeLeft == null) backoff else minOf(backoff, timeLeft))
            reconnects++
            backoff = minOf(backoff * 2, 2.seconds)
        }
    }

    val budget = remainingTime()
    if (budget == null) return checkNotNull(awaitResult())
    val result = withTimeoutOrNull(budget) { awaitResult() }
    currentCoroutineContext().ensureActive()
    return result ?: AwaitEventsResult(triggered = emptyList(), timedOut = true, timestamp = now())
}
