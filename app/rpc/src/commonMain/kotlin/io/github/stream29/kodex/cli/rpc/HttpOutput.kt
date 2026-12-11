package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Validates one wire attempt without advancing past an unapplied frame or conflating deltas. */
internal fun checkedOutputAttempt(
    requested: StreamingCursor,
    observe: (StreamingCursor) -> Flow<StreamingContentFrame>,
): Flow<StreamingContentFrame> = flow {
    var next = requested
    var greeted = false
    observe(requested).collect { frame ->
        val cursor = frame.cursor
        if (cursor.copy(offset = requested.offset) != requested) return@collect
        when (frame) {
            is StreamingContentFrame.Snapshot -> {
                if (greeted || cursor != requested) {
                    throw InvalidOutputFrame("Unexpected output snapshot at offset ${cursor.offset}; requested ${requested.offset}.")
                }
                greeted = true
            }
            is StreamingContentFrame.Delta -> {
                if (cursor.offset < next.offset) return@collect
                if (!greeted || cursor != next) {
                    throw InvalidOutputFrame("Unexpected output delta at offset ${cursor.offset}; expected ${next.offset}, snapshot received=$greeted.")
                }
                next = next.copy(offset = next.offset + 1uL)
            }
        }
        emit(frame)
    }
}

/** Each subscription attempt starts at the first unapplied delta, including part boundaries. */
internal suspend fun TurnStream.collectHttpOutput(
    observe: (StreamingCursor) -> Flow<StreamingContentFrame>,
    publish: (HistoryStreamingOutput) -> Unit,
) {
    val output = HttpOutput(this)
    while (true) {
        val requested = output.next
        try {
            checkedOutputAttempt(requested, observe).collect { frame ->
                if (frame is StreamingContentFrame.Delta) {
                    output.apply(frame.delta)?.let(publish)
                }
            }
        } catch (failure: InvalidOutputFrame) {
            // A gap or malformed frame did not advance the cursor or change any part.
            outputLogger.warn { failure.frontendDiagnostic() }
        } catch (failure: BusinessCallException) {
            // A retired/expired stream cannot be recovered at offset zero. Wait for Head/TurnState.
            outputLogger.warn { failure.frontendDiagnostic() }
            if (!failure.isRetryableOutputRead) return
        }
        // A clean EOF can be a disconnect between complete frames.
        delay(OutputRetryDelayMillis)
    }
}

internal const val OutputRetryDelayMillis = 250L

internal val BusinessCallException.isRetryableOutputRead: Boolean
    get() = failure == BusinessCallFailure.Transient ||
        failure == BusinessCallFailure.NotSent ||
        reportedError?.code == BusinessErrorCode.UNAVAILABLE

private val outputLogger = KotlinLogging.logger {}
private class InvalidOutputFrame(message: String = "Invalid output delta for the current stream part.") : Exception(message)

private class HttpOutput(private val stream: TurnStream) {
    private class Part(var value: HistoryStreamingPart? = null, var open: Boolean = true)

    private val parts = mutableListOf<Part>()
    var next: StreamingCursor = stream.streamingCursor()
        private set

    fun apply(delta: StreamingDelta): HistoryStreamingOutput? {
        val index = delta.partIndex
        val changed = when (delta) {
            is StreamingDelta.PartStarted -> {
                if (index != parts.size.toUInt()) throw InvalidOutputFrame()
                parts.add(Part())
                false
            }
            is StreamingDelta.PartEnded -> {
                openPart(index).open = false
                false
            }
            else -> {
                val part = openPart(index)
                part.value = delta.appendTo(part.value)
                true
            }
        }
        next = next.copy(offset = next.offset + 1uL)
        return if (changed) HistoryStreamingOutput(stream, parts.mapNotNull(Part::value)) else null
    }

    private fun openPart(index: UInt): Part {
        if (index >= parts.size.toUInt()) throw InvalidOutputFrame()
        return parts[index.toInt()].takeIf { it.open } ?: throw InvalidOutputFrame()
    }

    private fun StreamingDelta.appendTo(previous: HistoryStreamingPart?): HistoryStreamingPart = when (this) {
        is StreamingDelta.ReasoningDelta -> {
            if (previous != null && previous !is HistoryStreamingPart.Reasoning) throw InvalidOutputFrame()
            HistoryStreamingPart.Reasoning(partIndex, previous?.text.orEmpty() + text)
        }
        is StreamingDelta.MessageDelta -> {
            val message = previous as? HistoryStreamingPart.Message
            if (previous != null && message?.phase != phase) throw InvalidOutputFrame()
            HistoryStreamingPart.Message(partIndex, phase, message?.text.orEmpty() + text)
        }
        is StreamingDelta.ToolCallDelta -> {
            val tool = previous as? HistoryStreamingPart.ToolCall
            if (previous != null && (tool == null || tool.callId != callId || tool.toolName != toolName)) {
                throw InvalidOutputFrame()
            }
            HistoryStreamingPart.ToolCall(partIndex, callId, toolName, tool?.args.orEmpty() + argsDelta)
        }
        is StreamingDelta.PartStarted, is StreamingDelta.PartEnded -> throw InvalidOutputFrame()
    }
}
