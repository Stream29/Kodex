package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HttpOutputTest {
    private val stream = TurnStream(RevertClock(5), TurnClock(9), "first", 7)

    @Test
    fun acceptsContiguousDeltasAndIgnoresStaleCursorsAndReplayOverlap() = runTest {
        val first = stream.streamingCursor().copy(offset = 2uL)
        val delta2 = StreamingDelta.PartStarted(0u)
        val delta3 = StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, "hello")
        val frames = checkedOutputAttempt(first) { requested ->
            flow {
                emit(StreamingContentFrame.Snapshot(requested, 4uL))
                // Replay overlap (< next.offset) and stale cursors are silently ignored.
                emit(first.deltaAt(1, StreamingDelta.PartStarted(0u)))
                emit(first.copy(epoch = RevertClock(4)).deltaAt(2, delta2))
                emit(first.copy(turnClock = TurnClock(8)).deltaAt(2, delta2))
                emit(first.copy(flowId = "stale").deltaAt(2, delta2))
                emit(first.deltaAt(2, delta2))
                emit(first.deltaAt(2, delta2)) // Duplicate replay after next advanced to 3.
                emit(first.deltaAt(3, delta3))
            }
        }.toList()

        assertEquals(
            listOf(
                StreamingContentFrame.Snapshot(first, 4uL),
                first.deltaAt(2, delta2),
                first.deltaAt(3, delta3),
            ),
            frames,
        )
    }

    @Test
    fun rejectsOffsetGapDeltaBeforeSnapshotAndUnexpectedSnapshot() = runTest {
        val first = stream.streamingCursor()

        val beforeSnapshot = assertFailsWith<Exception> {
            checkedOutputAttempt(first) {
                flow {
                    emit(first.deltaAt(0, StreamingDelta.PartStarted(0u)))
                }
            }.collect()
        }
        assertTrue("snapshot received=false" in beforeSnapshot.message.orEmpty())

        val gap = assertFailsWith<Exception> {
            checkedOutputAttempt(first) { requested ->
                flow {
                    emit(StreamingContentFrame.Snapshot(requested, 3uL))
                    emit(first.deltaAt(0, StreamingDelta.PartStarted(0u)))
                    emit(first.deltaAt(2, StreamingDelta.PartEnded(0u)))
                }
            }.collect()
        }
        assertTrue("offset 2; expected 1" in gap.message.orEmpty())

        val duplicateSnapshot = assertFailsWith<Exception> {
            checkedOutputAttempt(first) { requested ->
                flow {
                    emit(StreamingContentFrame.Snapshot(requested, 1uL))
                    emit(StreamingContentFrame.Snapshot(requested, 1uL))
                }
            }.collect()
        }
        assertTrue("Unexpected output snapshot" in duplicateSnapshot.message.orEmpty())

        val wrongSnapshotOffset = assertFailsWith<Exception> {
            checkedOutputAttempt(first.copy(offset = 1uL)) {
                flow {
                    emit(StreamingContentFrame.Snapshot(first.copy(offset = 0uL), 1uL))
                }
            }.collect()
        }
        assertTrue("requested 1" in wrongSnapshotOffset.message.orEmpty())
    }
}

private fun StreamingCursor.deltaAt(index: Int, delta: StreamingDelta): StreamingContentFrame.Delta =
    StreamingContentFrame.Delta(copy(offset = index.toULong()), delta)
