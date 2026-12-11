package io.github.stream29.kodex.app.test

import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublisher
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import io.github.stream29.kodex.rpc.server.AgentOperationRejected
import io.github.stream29.kodex.rpc.server.StreamingContentReader
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/**
 * In-memory counterpart to T16c's typed single-stream store.
 *
 * Append-only per `(agentId, epoch, turnClock, flowId)` flow. [TurnStore] remains the sole source
 * of which flow is current, so parallel A-track (`AskUser`) or O-track (`TokenUsage`/`Retry`)
 * writes never invalidate an active stream.
 */
public class InMemoryStreamingStore(
    private val turnStore: TurnStore,
) : StreamingContentReader, TurnStreamPublisher, AutoCloseable {
    private data class StreamKey(
        val agentId: AgentId,
        val epoch: RevertClock,
        val turnClock: TurnClock,
        val flowId: String,
    )

    private sealed interface OpenPartKind {
        data object Reasoning : OpenPartKind
        data class Message(val phase: MessagePhase) : OpenPartKind
        data class ToolCall(val callId: String, val toolName: String) : OpenPartKind
    }

    private class FlowLog {
        val frames = mutableListOf<StreamingDelta>()
        val subscribers = mutableSetOf<Channel<Unit>>()
        var nextPartIndex: UInt = 0u
        var openPartIndex: UInt? = null
        var openPartKind: OpenPartKind? = null
        val sentBySlot = mutableMapOf<String, String>()

        fun notifySubscribers() {
            for (subscriber in subscribers.toList()) {
                subscriber.trySend(Unit)
            }
        }
    }

    private val lock = Any()
    private var closed = false
    private val logs = mutableMapOf<StreamKey, FlowLog>()

    public fun initialize(agentId: AgentId, stream: TurnStream): Boolean = synchronized(lock) {
        if (closed) return@synchronized false
        val key = keyOf(agentId, stream.streamingCursor())
        if (key in logs) return@synchronized false
        logs[key] = FlowLog()
        true
    }

    public suspend fun append(agentId: AgentId, cursor: StreamingCursor, delta: StreamingDelta): Boolean {
        if (cursor.offset == ULong.MAX_VALUE || !isCurrent(agentId, cursor)) return false
        return synchronized(lock) {
            if (closed) return@synchronized false
            val log = logs.getOrPut(keyOf(agentId, cursor)) { FlowLog() }
            val index = cursor.offset.toInt()
            when {
                index == log.frames.size -> {
                    log.frames.add(delta)
                    log.notifySubscribers()
                    true
                }
                index in 0 until log.frames.size && log.frames[index] == delta -> true
                else -> false
            }
        }
    }

    override suspend fun publish(agentId: AgentId, stream: TurnStream, offset: Long, event: AgentStreamEvent) {
        val cursor = stream.streamingCursor()
        if (!isCurrent(agentId, cursor)) return
        synchronized(lock) {
            if (closed) return
            val log = logs.getOrPut(keyOf(agentId, cursor)) { FlowLog() }
            val emitted = translateEvent(log, event)
            if (emitted.isNotEmpty()) {
                log.frames.addAll(emitted)
                log.notifySubscribers()
            }
        }
    }

    override fun follow(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame> = flow {
        val key = keyOf(agentId, cursor)
        val wakeup = Channel<Unit>(capacity = Channel.CONFLATED)
        val log = synchronized(lock) {
            check(!closed) { "InMemoryStreamingStore is closed." }
            logs.getOrPut(key) { FlowLog() }.also { it.subscribers.add(wakeup) }
        }
        try {
            coroutineScope {
                val turnMonitor = launch {
                    turnStore.subscribeTurnState(agentId).collect {
                        wakeup.trySend(Unit)
                    }
                }
                try {
                    requireCurrent(agentId, cursor)
                    val highWater = synchronized(lock) { log.frames.size.toULong() }
                    requireCurrent(agentId, cursor)
                    if (cursor.offset > highWater) {
                        throw AgentOperationRejected(
                            BusinessErrorCode.OFFSET_OUT_OF_RANGE,
                            "Requested offset ${cursor.offset} exceeds high-water $highWater.",
                        )
                    }
                    emit(StreamingContentFrame.Snapshot(cursor, highWater))
                    var next = cursor.offset
                    while (true) {
                        requireCurrent(agentId, cursor)
                        val batch = synchronized(lock) {
                            if (closed) return@synchronized null
                            val start = next.toInt()
                            if (start < log.frames.size) log.frames.subList(start, log.frames.size).toList()
                            else emptyList()
                        } ?: break
                        if (batch.isNotEmpty()) {
                            requireCurrent(agentId, cursor)
                            for (delta in batch) {
                                emit(StreamingContentFrame.Delta(cursor.copy(offset = next), delta))
                                next++
                            }
                        } else {
                            val signal = wakeup.receiveCatching()
                            if (signal.isClosed) break
                        }
                    }
                } finally {
                    turnMonitor.cancel()
                }
            }
        } finally {
            synchronized(lock) { log.subscribers.remove(wakeup) }
            wakeup.close()
        }
    }

    private suspend fun requireCurrent(agentId: AgentId, cursor: StreamingCursor) {
        if (!isCurrent(agentId, cursor)) {
            throw AgentOperationRejected(BusinessErrorCode.STREAM_NOT_CURRENT, "Streaming flow is no longer current.")
        }
    }

    private suspend fun isCurrent(agentId: AgentId, cursor: StreamingCursor): Boolean {
        val active = turnStore.getTurnState(agentId) as? TurnState.Active ?: return false
        val stream = (active.phase as? TurnPhase.RequestLlm)?.stream ?: return false
        return stream.streamingCursor(cursor.offset) == cursor
    }

    private fun translateEvent(log: FlowLog, event: AgentStreamEvent): List<StreamingDelta> {
        val out = mutableListOf<StreamingDelta>()
        fun closeOpenPart() {
            val open = log.openPartIndex ?: return
            out.add(StreamingDelta.PartEnded(open))
            log.openPartIndex = null
            log.openPartKind = null
            log.sentBySlot.clear()
        }
        fun openPart(kind: OpenPartKind): UInt {
            closeOpenPart()
            val idx = log.nextPartIndex
            log.nextPartIndex = idx + 1u
            log.openPartIndex = idx
            log.openPartKind = kind
            out.add(StreamingDelta.PartStarted(idx))
            return idx
        }
        when (event) {
            is AgentStreamEvent.MessageStarted -> {
                openPart(OpenPartKind.Message(event.phase ?: MessagePhase.FinalAnswer))
            }
            is AgentStreamEvent.AgentMessageStarted -> {
                openPart(OpenPartKind.Message(MessagePhase.FinalAnswer))
            }
            is AgentStreamEvent.ReasoningStarted -> {
                val idx = openPart(OpenPartKind.Reasoning)
                val initial = event.initialSummary
                if (!initial.isNullOrEmpty()) {
                    out.add(StreamingDelta.ReasoningDelta(idx, initial))
                    log.sentBySlot["0"] = initial
                }
            }
            is AgentStreamEvent.ToolCallStarted -> {
                val callId = event.callId.orEmpty()
                val idx = openPart(OpenPartKind.ToolCall(callId, event.name))
                val initial = event.initialInput
                if (!initial.isNullOrEmpty()) {
                    out.add(StreamingDelta.ToolCallDelta(idx, callId, event.name, initial))
                    log.sentBySlot["0"] = initial
                }
            }
            is AgentStreamEvent.TextDelta -> {
                val idx = if (log.openPartKind is OpenPartKind.Message) {
                    checkNotNull(log.openPartIndex)
                } else {
                    openPart(OpenPartKind.Message(MessagePhase.FinalAnswer))
                }
                val kind = log.openPartKind as OpenPartKind.Message
                if (event.delta.isNotEmpty()) {
                    out.add(StreamingDelta.MessageDelta(idx, kind.phase, event.delta))
                    log.sentBySlot[event.slot] = log.sentBySlot[event.slot].orEmpty() + event.delta
                }
            }
            is AgentStreamEvent.TextReplace -> {
                val idx = if (log.openPartKind is OpenPartKind.Message) {
                    checkNotNull(log.openPartIndex)
                } else {
                    openPart(OpenPartKind.Message(MessagePhase.FinalAnswer))
                }
                val kind = log.openPartKind as OpenPartKind.Message
                val prior = log.sentBySlot[event.slot].orEmpty()
                val suffix = when {
                    event.text == prior -> ""
                    event.text.startsWith(prior) -> event.text.substring(prior.length)
                    prior.isEmpty() -> event.text
                    else -> ""
                }
                if (suffix.isNotEmpty()) {
                    out.add(StreamingDelta.MessageDelta(idx, kind.phase, suffix))
                    log.sentBySlot[event.slot] = prior + suffix
                }
            }
            is AgentStreamEvent.ReasoningDelta -> {
                val idx = if (log.openPartKind is OpenPartKind.Reasoning) {
                    checkNotNull(log.openPartIndex)
                } else {
                    openPart(OpenPartKind.Reasoning)
                }
                if (event.delta.isNotEmpty()) {
                    out.add(StreamingDelta.ReasoningDelta(idx, event.delta))
                    log.sentBySlot[event.slot] = log.sentBySlot[event.slot].orEmpty() + event.delta
                }
            }
            is AgentStreamEvent.ReasoningReplace -> {
                val idx = if (log.openPartKind is OpenPartKind.Reasoning) {
                    checkNotNull(log.openPartIndex)
                } else {
                    openPart(OpenPartKind.Reasoning)
                }
                val prior = log.sentBySlot[event.slot].orEmpty()
                val suffix = when {
                    event.text == prior -> ""
                    event.text.startsWith(prior) -> event.text.substring(prior.length)
                    prior.isEmpty() -> event.text
                    else -> ""
                }
                if (suffix.isNotEmpty()) {
                    out.add(StreamingDelta.ReasoningDelta(idx, suffix))
                    log.sentBySlot[event.slot] = prior + suffix
                }
            }
            is AgentStreamEvent.ToolInputDelta -> {
                val kind = log.openPartKind as? OpenPartKind.ToolCall
                val idx = log.openPartIndex
                if (kind != null && idx != null && event.delta.isNotEmpty()) {
                    out.add(StreamingDelta.ToolCallDelta(idx, kind.callId, kind.toolName, event.delta))
                    log.sentBySlot[event.slot] = log.sentBySlot[event.slot].orEmpty() + event.delta
                }
            }
            is AgentStreamEvent.PartEnded -> closeOpenPart()
            is AgentStreamEvent.ToolStatusChanged, is AgentStreamEvent.UnknownItem -> Unit
        }
        return out
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            logs.values.forEach { log ->
                log.subscribers.forEach { it.close() }
                log.subscribers.clear()
            }
            logs.clear()
        }
    }

    private fun keyOf(agentId: AgentId, cursor: StreamingCursor): StreamKey =
        StreamKey(agentId, cursor.epoch, cursor.turnClock, cursor.flowId)
}
