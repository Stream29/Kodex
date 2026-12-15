package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.selects.select
import kotlinx.io.IOException

internal class OpenAiSseIdleTimeoutException(timeoutMillis: Long) :
    IOException("OpenAI Responses SSE made no progress for $timeoutMillis ms.")

/** Bound waits for upstream progress without timing the downstream handling of a progress event. */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
internal fun Flow<ObservedResponseEvent>.withSseIdleTimeout(
    timeoutMillis: Long,
    telemetry: ObservedOpenAiCall? = null,
): Flow<ObservedResponseEvent> = flow {
    coroutineScope {
        fun idleTimer() = async(start = CoroutineStart.UNDISPATCHED) { delay(timeoutMillis) }
        var idle = idleTimer()
        val events = buffer(Channel.RENDEZVOUS).produceIn(this)
        var terminalSeen = false
        try {
            while (true) {
                val next = select {
                    idle.onAwait { null }
                    events.onReceiveCatching { it }
                }
                if (next == null) {
                    // A silent tail cannot turn a delivered terminal event into a retry.
                    if (terminalSeen) break
                    throw OpenAiSseIdleTimeoutException(timeoutMillis)
                }
                if (next.isClosed) {
                    next.exceptionOrNull()?.let { throw it }
                    break
                }
                val event = next.getOrThrow()
                event.receivedAt?.let { telemetry?.consumed(it) }
                val progress = event.event.advancesResponse()
                if (progress) idle.cancel()
                terminalSeen = terminalSeen || event.event is ResponsesStreamEvent.Completed ||
                    event.event is ResponsesStreamEvent.Failed ||
                    event.event is ResponsesStreamEvent.Incomplete ||
                    event.event is ResponsesStreamEvent.Error
                emit(event)
                if (progress) idle = idleTimer()
            }
        } finally {
            idle.cancel()
            events.cancel()
        }
    }
}
