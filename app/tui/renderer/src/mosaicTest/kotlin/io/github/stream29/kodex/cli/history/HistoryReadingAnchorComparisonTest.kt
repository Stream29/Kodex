package io.github.stream29.kodex.cli.history

import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Column
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val historyReadingAnchorComparisonTest by testSuite {
    test("Native keeps the same visible text line when a scrolled-away streaming row grows") {
        coroutineScope {
            val owner = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            val storage = InMemoryKodexAgentStorage.empty()
            val head = storage.currentHead()
            val stream = TurnStream(head.revertClock, TurnClock(1), "reading-anchor", head.headIndex)
            val turn = MutableStateFlow<TurnState>(
                TurnState.Active(TurnLeaseId("reading-anchor"), stream.turnClock, TurnPhase.RequestLlm(stream)),
            )
            val events = MutableSharedFlow<StreamingContentFrame.Delta>(replay = 3)
            val text = (0 until 80).joinToString("\n", postfix = "\n") { "READING_${it.toString().padStart(3, '0')}" }
            val model = createAgentHistoryViewModel(
                storage.mosaicHistorySource().copy(streaming = HistoryStreamingSource(turn) { cursor ->
                    flow {
                        emit(StreamingContentFrame.Snapshot(cursor, 2uL))
                        emit(StreamingContentFrame.Delta(cursor.copy(offset = 0uL), StreamingDelta.PartStarted(0u)))
                        emit(StreamingContentFrame.Delta(
                            cursor.copy(offset = 1uL), StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, text),
                        ))
                        emitAll(events)
                    }
                }),
                owner, MutableStateFlow(false),
            )
            val tail = (80 until 88).joinToString("\n", postfix = "\n") { "READING_$it" }
            val state = AgentHistoryViewState()
            try {
                runMosaicTest {
                    var output = setContentAndSnapshot {
                        io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                            Column(Modifier.width(40).height(12)) {
                                AgentHistoryContent(model, MosaicHistoryListRenderer(state, null))
                            }
                        }
                    }
                    withTimeout(5.seconds) {
                        while ("READING_079" !in output) output = awaitSnapshot()
                    }
                    repeat(3) {
                        sendMouseEvent(MouseEvent(1, 1, MouseEvent.Type.Press, MouseEvent.Button.WheelUp))
                        output = awaitSnapshot()
                    }
                    assertFalse(model.followsLatest.value)
                    val before = output.lines()
                    val anchorY = before.indices.first { it >= 2 && "READING_" in before[it] }
                    val marker = assertNotNull(Regex("READING_\\d+").find(before[anchorY])).value
                    val oldSize = state.listState.layoutInfo.visibleItemsInfo.single().size
                    events.emit(StreamingContentFrame.Delta(
                        stream.streamingCursor(2uL),
                        StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, tail),
                    ))
                    withTimeout(5.seconds) {
                        // Pump the throttled shared streaming snapshot and its subsequent measure.
                        repeat(4) {
                            try { output = awaitSnapshot(200.milliseconds) }
                            catch (_: TimeoutCancellationException) { }
                        }
                    }
                    assertEquals(anchorY, output.lines().indexOfFirst { marker in it },
                        "The same actual terminal text must stay on the same visible row")
                    assertEquals(oldSize + 8, state.listState.layoutInfo.visibleItemsInfo.single().size,
                        "The compared Native frame must include the appended text")
                    assertFalse(model.followsLatest.value)
                }
            } finally {
                model.close()
                owner.coroutineContext.job.cancelAndJoin()
            }
        }
    }
}
