package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessStringPrefix
import io.github.stream29.kodex.backend.http.BusinessWireException
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal sealed interface StreamingBatch {
    class Ready(val payloads: List<String>) : StreamingBatch
    class Rejected(val reason: String) : StreamingBatch
}

private fun StreamingDelta.encode(): String = BusinessJson.encode(StreamingDelta.serializer(), this)

// A zero offset works even when the requested cursor has no remaining positions.
private fun StreamingCursor.zeroOffsetBudget(): Long {
    val route = StatelessAgentRoutes.streamingContent
    val sample = StreamingDelta.PartStarted(0u)
    val frame = BusinessSse.frame(
        checkNotNull(route.response.event), route.responseSerializer,
        StreamingContentFrame.Deltas(copy(offset = 0uL), listOf(sample)),
    )
    return route.budget.responseBytes.toLong() - frame.encodeToByteArray().size + sample.encode().encodeToByteArray().size
}

private fun Long.atOffset(offset: ULong): Long = this - (offset.toString().length - 1)

// Bound the time between cancellation checks without introducing a cut at a scan boundary.
private suspend fun String.prefix(start: Int = 0, budget: Long = Long.MAX_VALUE): BusinessStringPrefix {
    var end = start
    var bytes = 0L
    while (end < length && bytes < budget) {
        currentCoroutineContext().ensureActive()
        val part = BusinessJson.stringPrefix(this, end, minOf(64 * 1024L, budget - bytes))
        if (part.endExclusive == end) break
        end = part.endExclusive
        bytes += part.bytes
    }
    currentCoroutineContext().ensureActive()
    return BusinessStringPrefix(end, bytes)
}

private class MeasuredDelta(val delta: StreamingDelta, val body: String, val fixed: Long) {
    fun slice(start: Int, end: Int): StreamingDelta {
        if (start == 0 && end == body.length) return delta
        val text = body.substring(start, end)
        return when (delta) {
            is StreamingDelta.MessageDelta -> delta.copy(text = text)
            is StreamingDelta.ReasoningDelta -> delta.copy(text = text)
            is StreamingDelta.ToolCallDelta -> delta.copy(argsDelta = text)
            is StreamingDelta.PartStarted, is StreamingDelta.PartEnded -> error("Cannot split a part boundary")
        }
    }
}

private suspend fun StreamingDelta.measure(): MeasuredDelta {
    fun StreamingDelta.size() = encode().encodeToByteArray().size.toLong()
    return when (this) {
        is StreamingDelta.PartStarted, is StreamingDelta.PartEnded -> MeasuredDelta(this, "", size())
        is StreamingDelta.MessageDelta -> MeasuredDelta(this, text, copy(text = "").size())
        is StreamingDelta.ReasoningDelta -> MeasuredDelta(this, text, copy(text = "").size())
        is StreamingDelta.ToolCallDelta -> MeasuredDelta(
            this, argsDelta,
            copy(callId = "", toolName = "", argsDelta = "").size() + callId.prefix().bytes + toolName.prefix().bytes,
        )
    }
}

private class Slice(val source: MeasuredDelta, val start: Int, val end: Int)

/** Plan the entire append before copying any body or repeating any tool identity. */
internal suspend fun prepareStreamingBatch(cursor: StreamingCursor, deltas: List<StreamingDelta>): StreamingBatch {
    val context = currentCoroutineContext()
    context.ensureActive()
    require(deltas.isNotEmpty())
    val positions = ULong.MAX_VALUE - cursor.offset
    if (positions == 0uL) return StreamingBatch.Rejected("offset_overflow")
    try {
        val budget = cursor.zeroOffsetBudget()
        val slices = mutableListOf<Slice>()
        var payloadBytes = 0L
        for (delta in deltas) {
            context.ensureActive()
            if (slices.size.toULong() >= positions) return StreamingBatch.Rejected("offset_overflow")
            val item = delta.measure()
            val total = item.body.prefix().bytes
            var remaining = total
            val first = slices.size
            var start = 0
            do {
                context.ensureActive()
                val count = slices.size.toLong()
                if (count.toULong() >= positions) return StreamingBatch.Rejected("offset_overflow")
                val room = budget.atOffset(cursor.offset + count.toULong()) - item.fixed
                if (room < 0) return StreamingBatch.Rejected("frame_unrepresentable")
                val part = if (remaining <= room) {
                    BusinessStringPrefix(item.body.length, remaining)
                } else {
                    item.body.prefix(start, room)
                }
                if (remaining > 0 && part.endExclusive == start) {
                    return StreamingBatch.Rejected("frame_unrepresentable")
                }
                payloadBytes += item.fixed + part.bytes
                if ((count - first) * item.fixed > item.fixed + total ||
                    7L + 2L * (count + 1) > Int.MAX_VALUE || payloadBytes > Int.MAX_VALUE
                ) return StreamingBatch.Rejected("batch_expansion_limit")
                slices += Slice(item, start, part.endExclusive)
                start = part.endExclusive
                remaining -= part.bytes
            } while (start < item.body.length)
        }
        val payloads = slices.map {
            context.ensureActive()
            it.source.slice(it.start, it.end).encode()
        }
        context.ensureActive()
        return StreamingBatch.Ready(payloads)
    } catch (_: BusinessWireException) {
        context.ensureActive()
        return StreamingBatch.Rejected("frame_unrepresentable")
    }
}

/** A validated, nonempty page suffix. Null means its first numbered row cannot be sent. */
internal suspend fun nextStreamingFrame(
    cursor: StreamingCursor,
    deltas: List<StreamingDelta>,
): StreamingContentFrame.Deltas? {
    val context = currentCoroutineContext()
    context.ensureActive()
    require(deltas.isNotEmpty())
    var remaining = cursor.zeroOffsetBudget().atOffset(cursor.offset)
    var count = 0
    for (delta in deltas) {
        context.ensureActive()
        val item = delta.measure()
        remaining -= item.fixed + (if (count == 0) 0 else 1)
        if (remaining < 0) break
        val part = item.body.prefix(budget = remaining)
        if (part.endExclusive != item.body.length) break
        remaining -= part.bytes
        count++
    }
    context.ensureActive()
    return if (count == 0) null else StreamingContentFrame.Deltas(cursor, deltas.take(count))
}
