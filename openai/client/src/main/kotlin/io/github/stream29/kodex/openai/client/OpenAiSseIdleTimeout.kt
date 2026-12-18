package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.isResponseTerminal
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

internal class OpenAiSseIdleTimeoutException(timeoutMillis: Long) :
    IOException("OpenAI Responses SSE made no progress for $timeoutMillis ms.")

/** Charge only upstream waits. Control frames consume the remaining budget without renewing it. */
internal fun Flow<ObservedResponseEvent>.withSseIdleTimeout(
    timeoutMillis: Long,
    telemetry: ObservedOpenAiCall? = null,
    clock: TimeSource = TimeSource.Monotonic,
): Flow<ObservedResponseEvent> = flow {
    coroutineScope {
        val timeout = timeoutMillis.milliseconds
        var remaining = timeout
        val events = buffer(Channel.RENDEZVOUS).produceIn(this)
        try {
            while (true) {
                val start = clock.markNow()
                val next = withTimeoutOrNull(remaining) { events.receiveCatching() }
                    ?: throw OpenAiSseIdleTimeoutException(timeoutMillis)
                if (next.isClosed) {
                    next.exceptionOrNull()?.let { throw it }
                    break
                }
                val event = next.getOrThrow()
                remaining = if (event.event.advancesResponse()) timeout else remaining - start.elapsedNow()
                event.receivedAt?.let { telemetry?.consumed(it) }
                emit(event)
                if (event.event.isResponseTerminal()) break
            }
        } finally {
            events.cancel()
        }
    }
}
