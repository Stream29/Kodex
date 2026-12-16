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
            var lastReportedFailureSignature: String? = null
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
                            is StreamingContentFrame.Delta -> {
                                if (position.offset < nextOffset) return@collect
                                // Resume a forward gap only after progress. A repeated gap at the requested cursor is invalid.
                                if (position.offset > nextOffset && nextOffset > requested.offset) throw ReplayGap()
                                if (!greeted || position.offset != nextOffset) throw InvalidHistoryStreamFrame()
                                val delta = frame.delta
                                val index = delta.partIndex
                                val previous = parts[index]
                                val part = when (delta) {
                                    is StreamingDelta.PartStarted -> {
                                        if (index != nextPart) throw InvalidHistoryStreamFrame()
                                        nextPart++
                                        openParts.add(index)
                                        null
                                    }
                                    is StreamingDelta.PartEnded -> {
                                        if (!openParts.remove(index)) throw InvalidHistoryStreamFrame()
                                        null
                                    }
                                    is StreamingDelta.ReasoningDelta -> {
                                        if (previous != null && previous !is HistoryStreamingPart.Reasoning) {
                                            throw InvalidHistoryStreamFrame()
                                        }
                                        HistoryStreamingPart.Reasoning(
                                            index, previous?.text.orEmpty() + delta.text,
                                        )
                                    }
                                    is StreamingDelta.MessageDelta -> {
                                        val message = previous as? HistoryStreamingPart.Message
                                        if (previous != null && message?.phase != delta.phase) throw InvalidHistoryStreamFrame()
                                        HistoryStreamingPart.Message(index, delta.phase, message?.text.orEmpty() + delta.text)
                                    }
                                    is StreamingDelta.ToolCallDelta -> {
                                        val tool = previous as? HistoryStreamingPart.ToolCall
                                        if (previous != null && (tool?.callId != delta.callId || tool.toolName != delta.toolName)) {
                                            throw InvalidHistoryStreamFrame()
                                        }
                                        HistoryStreamingPart.ToolCall(
                                            index, delta.callId, delta.toolName, tool?.args.orEmpty() + delta.argsDelta,
                                        )
                                    }
                                }
                                if (part != null && index !in openParts) throw InvalidHistoryStreamFrame()
                                nextOffset++
                                retryDelayMillis = InitialStreamRetryDelayMillis
                                lastReportedFailureSignature = null
                                if (part != null) {
                                    parts[index] = part
                                    publish(HistoryStreamingOutput(stream, parts.values.sortedBy { it.partIndex }))
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (isRetiredStreamFailure(failure)) return@collectLatest
                    if (failure !is ReplayGap && !isRetryableFailure(failure)) {
                        reportFailure(failure)
                        return@collectLatest
                    }
                    val signature = failure.streamFailureSignature()
                    if (signature != lastReportedFailureSignature) {
                        lastReportedFailureSignature = signature
                        reportFailure(failure)
                    }
                }
                delay(retryDelayMillis)
                retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(MaxStreamRetryDelayMillis)
            }
        }
}

private const val InitialStreamRetryDelayMillis: Long = 250L
private const val MaxStreamRetryDelayMillis: Long = 15_000L

private fun Throwable.streamFailureSignature(): String =
    "${this::class.simpleName}:${message.orEmpty()}"

private class ReplayGap : Exception("History stream skipped an offset during replay.")
private class InvalidHistoryStreamFrame : Exception("History stream returned an invalid frame for the current output cursor.")
