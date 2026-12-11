package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.session.contract.AgentSessionSubscriptions
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HttpOutputTest {
    private val stream = TurnStream(RevertClock(5), TurnClock(9), "first", 7)

    @Test
    fun resumesAtFirstUnappliedDeltaAfterAGapAndDisconnect() = runTest {
        val requests = mutableListOf<StreamingCursor>()
        val output = mutableListOf<HistoryStreamingOutput>()
        val first = stream.streamingCursor()
        val frames = listOf(
            StreamingDelta.PartStarted(0u),
            StreamingDelta.ReasoningDelta(0u, "Think"),
            StreamingDelta.PartStarted(1u),
            StreamingDelta.MessageDelta(1u, MessagePhase.Commentary, "Working"),
            StreamingDelta.ReasoningDelta(0u, " carefully"),
            StreamingDelta.PartEnded(0u),
            StreamingDelta.PartEnded(1u),
            StreamingDelta.PartStarted(2u),
            StreamingDelta.ToolCallDelta(2u, "call", "lookup", "{\"q\":"),
            StreamingDelta.ToolCallDelta(2u, "call", "lookup", "\"x\"}"),
            StreamingDelta.PartEnded(2u),
            StreamingDelta.PartStarted(3u),
            StreamingDelta.MessageDelta(3u, MessagePhase.FinalAnswer, "Done"),
            StreamingDelta.PartEnded(3u),
        )
        backgroundScope.launch {
            stream.collectHttpOutput(
                observe = { requested ->
                    flow {
                        requests += requested
                        emit(StreamingContentFrame.Snapshot(requested, frames.size.toULong()))
                        when (requests.size) {
                            1 -> {
                                for (index in 0..3) emit(first.deltaAt(index, frames[index]))
                                emit(first.deltaAt(5, frames[5])) // Gap; neither offset nor part state advances.
                            }
                            2 -> {
                                emit(first.deltaAt(3, frames[3])) // Replay overlap.
                                emit(first.copy(epoch = RevertClock(4)).deltaAt(4, frames[4]))
                                emit(first.copy(turnClock = TurnClock(8)).deltaAt(4, frames[4]))
                                emit(first.copy(flowId = "stale").deltaAt(4, frames[4]))
                                for (index in 4..8) emit(first.deltaAt(index, frames[index]))
                                throw BusinessCallException(BusinessCallFailure.Transient)
                            }
                            else -> {
                                for (index in 9..frames.lastIndex) emit(first.deltaAt(index, frames[index]))
                                awaitCancellation()
                            }
                        }
                    }
                },
                publish = { output += it },
            )
        }
        runCurrent()
        repeat(2) {
            advanceTimeBy(OutputRetryDelayMillis)
            runCurrent()
        }
        assertEquals(listOf(0uL, 4uL, 9uL), requests.map { it.offset })
        assertTrue(requests.all { it.copy(offset = 0uL) == first })
        assertEquals(6, output.size)
        assertEquals(
            HistoryStreamingOutput(
                stream,
                listOf(
                    HistoryStreamingPart.Reasoning(0u, "Think carefully"),
                    HistoryStreamingPart.Message(1u, MessagePhase.Commentary, "Working"),
                    HistoryStreamingPart.ToolCall(2u, "call", "lookup", "{\"q\":\"x\"}"),
                    HistoryStreamingPart.Message(3u, MessagePhase.FinalAnswer, "Done"),
                ),
            ),
            output.last(),
        )
    }

    @Test
    fun rejectsMissingSnapshotAndMetadataChangesWithoutConsumingTheirOffsets() = runTest {
        val attempts = mutableListOf<ULong>()
        val parts = mutableListOf<List<HistoryStreamingPart>>()
        val first = stream.streamingCursor()
        backgroundScope.launch {
            stream.collectHttpOutput(
                observe = { requested ->
                    flow {
                        attempts += requested.offset
                        if (attempts.size != 1) emit(StreamingContentFrame.Snapshot(requested, requested.offset))
                        when (attempts.size) {
                            1 -> emit(first.deltaAt(0, StreamingDelta.PartStarted(0u)))
                            2 -> {
                                emit(first.deltaAt(0, StreamingDelta.PartStarted(0u)))
                                emit(first.deltaAt(1, StreamingDelta.MessageDelta(0u, MessagePhase.Commentary, "partial")))
                                emit(first.deltaAt(2, StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, "wrong")))
                            }
                            3 -> emit(first.deltaAt(2, StreamingDelta.ReasoningDelta(0u, "wrong kind")))
                            else -> {
                                emit(first.deltaAt(2, StreamingDelta.MessageDelta(0u, MessagePhase.Commentary, " answer")))
                                emit(first.deltaAt(3, StreamingDelta.PartEnded(0u)))
                                awaitCancellation()
                            }
                        }
                    }
                },
                publish = { parts += it.parts },
            )
        }
        runCurrent()
        repeat(3) {
            advanceTimeBy(OutputRetryDelayMillis)
            runCurrent()
        }
        assertEquals(listOf(0uL, 0uL, 2uL, 2uL), attempts)
        assertEquals(
            listOf<List<HistoryStreamingPart>>(
                listOf(HistoryStreamingPart.Message(0u, MessagePhase.Commentary, "partial")),
                listOf(HistoryStreamingPart.Message(0u, MessagePhase.Commentary, "partial answer")),
            ),
            parts,
        )
    }

    @Test
    fun preservesTheSubscriptionAcrossParallelWritesAndRetiresItAtHandoff() = runTest {
        val source = ProjectionFixture(stream)
        val owner = Job(backgroundScope.coroutineContext.job)
        val output = CoroutineScope(backgroundScope.coroutineContext + owner)
            .projectOutput(source, source, source.head, source.turnState)
        runCurrent()
        val initial = assertNotNull(output.value)
        assertEquals(stream, initial.stream)

        val parallel = AgentCommitType.All.groupBy { it.track }
            .filterKeys { !it.invalidatesDisplayStream }.values.map { it.first() }
        parallel.forEachIndexed { i, type ->
            source.append(8 + i, type)
            runCurrent()
        }
        assertSame(initial, output.value)
        assertEquals(listOf(stream.streamingCursor()), source.opened)
        assertTrue(source.closed.isEmpty())

        source.append(10, AgentCommitType.AssistantMessageFinal)
        runCurrent()
        assertNull(output.value)
        assertEquals(listOf(stream.flowId), source.closed)
        assertEquals(listOf(8..8, 9..9, 10..10), source.checked)

        // TurnState arrives after Head, then starts a new flow at the committed frontier.
        val replacement = stream.copy(flowId = "second", mainTrackIndex = 10)
        source.turnState.value = replacement.active()
        runCurrent()
        assertEquals(replacement, assertNotNull(output.value).stream)
        assertEquals(replacement.streamingCursor(), source.opened.last())
        source.turnState.value = TurnState.NotActive
        runCurrent()
        assertNull(output.value)
        assertEquals(listOf(stream.flowId, replacement.flowId), source.closed)

        owner.cancel()
        runCurrent()
        assertNull(output.value)
    }

    @Test
    fun doesNotOpenAnEpochUntilHeadAgreesAndCancelsWithTheOwner() = runTest {
        val source = ProjectionFixture(stream)
        val owner = Job(backgroundScope.coroutineContext.job)
        val output = CoroutineScope(backgroundScope.coroutineContext + owner)
            .projectOutput(source, source, source.head, source.turnState)
        runCurrent()
        val reverted = stream.copy(revertClock = RevertClock(6), turnClock = TurnClock(10), mainTrackIndex = 2)
        source.turnState.value = reverted.active()
        runCurrent()
        assertNull(output.value)
        assertEquals(listOf(stream.streamingCursor()), source.opened)

        source.head.value = TimelineHead(reverted.revertClock, 2)
        runCurrent()
        assertEquals(reverted, assertNotNull(output.value).stream)
        source.head.value = TimelineHead(RevertClock(7), 2)
        runCurrent()
        assertNull(output.value)
        assertEquals(listOf(stream.streamingCursor(), reverted.streamingCursor()), source.opened)
        assertEquals(2, source.closed.size)

        source.turnState.value = reverted.copy(revertClock = RevertClock(7)).active()
        runCurrent()
        assertNotNull(output.value)
        owner.cancel()
        runCurrent()
        assertEquals(3, source.closed.size)
        assertNull(output.value)
    }
}

private fun StreamingCursor.deltaAt(index: Int, delta: StreamingDelta): StreamingContentFrame.Delta =
    StreamingContentFrame.Delta(copy(offset = index.toULong()), delta)

private fun TurnStream.active(): TurnState =
    TurnState.Active(TurnLeaseId("lease"), turnClock, TurnPhase.RequestLlm(this))

private class ProjectionFixture(stream: TurnStream) : AgentSessionSubscriptions, ObservableKodexAgentStorage {
    override val head = MutableStateFlow(TimelineHead(stream.revertClock, stream.mainTrackIndex))
    override val turnState = MutableStateFlow(stream.active())
    override val controls = MutableStateFlow(ControlsSnapshot(0L, emptyList()))
    override val turnErrors = MutableSharedFlow<TurnError>()
    override val cacheNonce = MutableStateFlow(stream.revertClock.value)
    override val latestIndexFlow = MutableStateFlow(stream.mainTrackIndex)
    val opened = mutableListOf<StreamingCursor>()
    val closed = mutableListOf<String>()
    val checked = mutableListOf<IntRange>()
    private val commits = mutableMapOf<Int, AgentCommitType>()

    fun append(index: Int, type: AgentCommitType) {
        commits[index] = type
        head.value = head.value.copy(headIndex = index)
    }

    override fun observeStreamingContent(cursor: StreamingCursor): Flow<StreamingContentFrame> = flow {
        opened += cursor
        try {
            assertEquals(0uL, cursor.offset)
            emit(StreamingContentFrame.Snapshot(cursor, 2uL))
            emit(cursor.deltaAt(0, StreamingDelta.PartStarted(0u)))
            emit(cursor.deltaAt(1, StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, cursor.flowId)))
            awaitCancellation()
        } finally {
            closed += cursor.flowId
        }
    }

    override suspend fun currentHead(): TimelineHead = head.value
    override suspend fun currentMainTrackFrontier(): MainTrackFrontier = error("No frontier read expected")

    override suspend fun countCommitsIn(
        range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?,
    ): Int {
        assertEquals(head.value.revertClock, expectedRevertClock)
        checked += range
        return commits.count { (index, type) -> index in range && type in types }
    }

    override suspend fun getFirstCommitsIn(
        range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = error("No payload read expected")

    override suspend fun getLastCommitsIn(
        range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = error("No payload read expected")
}
