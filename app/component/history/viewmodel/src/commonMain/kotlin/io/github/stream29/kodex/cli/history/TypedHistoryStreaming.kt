package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal val StreamInvalidatingTypes = AgentCommitType.All.filterTo(mutableSetOf()) { it.track.invalidatesDisplayStream }
internal val noLegacyStreamEvents = MutableSharedFlow<AgentStreamEvent>()

internal fun typedStreamingKind(output: HistoryStreamingOutput): HistoryStreamingKind = when (output.parts.lastOrNull()) {
    is HistoryStreamingPart.Message -> HistoryStreamingKind.Message
    is HistoryStreamingPart.Reasoning -> HistoryStreamingKind.Reasoning
    is HistoryStreamingPart.ToolCall -> HistoryStreamingKind.ToolCall
    null -> HistoryStreamingKind.Unknown
}

/** Resume the same flow at the first unapplied offset; never join payload from different flows. */
internal suspend fun HistoryStreamingSource.collectOutput(
    isRetryableFailure: (Throwable) -> Boolean,
    onExpired: suspend () -> Unit,
    publish: suspend (HistoryStreamingOutput) -> Unit,
) {
    turnState.map { ((it as? TurnState.Active)?.phase as? TurnPhase.RequestLlm)?.stream }
        .distinctUntilChanged().collectLatest { stream ->
            if (stream == null) return@collectLatest
            val parts = mutableMapOf<UInt, HistoryStreamingPart>()
            val openParts = mutableSetOf<UInt>()
            var nextPart = 0u
            var nextOffset = 0uL
            var retryDelayMillis = InitialStreamRetryDelayMillis
            val identity = stream.streamingCursor()
            while (true) {
                val requested = identity.copy(offset = nextOffset)
                var greeted = false
                try {
                    observe(requested).collect { frame ->
                        val position = frame.cursor
                        if (position.copy(offset = 0uL) != identity) return@collect
                        when (frame) {
                            is StreamingContentFrame.Snapshot -> {
                                if (greeted || position != requested) throw InvalidHistoryStreamFrame()
                                greeted = true
                            }
                            is StreamingContentFrame.Deltas -> {
                                if (!greeted) throw InvalidHistoryStreamFrame()
                                // Resume a forward gap only after progress. A repeated gap at the requested cursor is invalid.
                                if (position.offset > nextOffset && nextOffset > requested.offset) throw ReplayGap()
                                if (position.offset > nextOffset) throw InvalidHistoryStreamFrame()
                                val overlap = nextOffset - position.offset
                                if (overlap >= frame.deltas.size.toULong()) return@collect
                                var changed = false
                                for (i in overlap.toInt() until frame.deltas.size) {
                                    val delta = frame.deltas[i]
                                    val index = delta.partIndex
                                    when (delta) {
                                        is StreamingDelta.PartStarted -> {
                                            if (index != nextPart) throw InvalidHistoryStreamFrame()
                                            nextPart++
                                            openParts.add(index)
                                        }
                                        is StreamingDelta.PartEnded -> if (!openParts.remove(index)) throw InvalidHistoryStreamFrame()
                                        else -> {
                                            if (index !in openParts) throw InvalidHistoryStreamFrame()
                                            parts[index] = delta.appendTo(parts[index])
                                            changed = true
                                        }
                                    }
                                    nextOffset++
                                }
                                retryDelayMillis = InitialStreamRetryDelayMillis
                                if (changed) publish(HistoryStreamingOutput(stream, parts.values.sortedBy { it.partIndex }))
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (isStreamNotRetained(failure)) {
                        onExpired()
                        return@collectLatest
                    }
                    if (isRetiredStreamFailure(failure)) return@collectLatest
                    if (failure !is ReplayGap && !isRetryableFailure(failure)) {
                        reportFailure(failure)
                        return@collectLatest
                    }
                }
                delay(retryDelayMillis)
                retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(MaxStreamRetryDelayMillis)
            }
        }
}

private const val InitialStreamRetryDelayMillis: Long = 250L
private const val MaxStreamRetryDelayMillis: Long = 15_000L

private fun StreamingDelta.appendTo(previous: HistoryStreamingPart?): HistoryStreamingPart = when (this) {
    is StreamingDelta.ReasoningDelta -> {
        if (previous != null && previous !is HistoryStreamingPart.Reasoning) throw InvalidHistoryStreamFrame()
        HistoryStreamingPart.Reasoning(partIndex, previous?.text.orEmpty() + text)
    }
    is StreamingDelta.MessageDelta -> {
        val message = previous as? HistoryStreamingPart.Message
        if (previous != null && message?.phase != phase) throw InvalidHistoryStreamFrame()
        HistoryStreamingPart.Message(partIndex, phase, message?.text.orEmpty() + text)
    }
    is StreamingDelta.ToolCallDelta -> {
        val tool = previous as? HistoryStreamingPart.ToolCall
        if (previous != null && (tool?.callId != callId || tool.toolName != toolName)) throw InvalidHistoryStreamFrame()
        HistoryStreamingPart.ToolCall(partIndex, callId, toolName, tool?.args.orEmpty() + argsDelta)
    }
    is StreamingDelta.PartStarted, is StreamingDelta.PartEnded -> throw InvalidHistoryStreamFrame()
}

private class ReplayGap : Exception("History stream skipped an offset during replay.")
private class InvalidHistoryStreamFrame : Exception("History stream returned an invalid frame for the current output cursor.")
