package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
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

private class InvalidOutputFrame(message: String = "Invalid output delta for the current stream part.") : Exception(message)
