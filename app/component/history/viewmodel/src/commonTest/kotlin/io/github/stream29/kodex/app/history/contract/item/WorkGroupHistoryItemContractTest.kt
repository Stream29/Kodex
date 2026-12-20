package io.github.stream29.kodex.app.history.contract.item

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.HistoryLiveTailState
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.belongsToOpenWorkGroup
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

val workGroupHistoryItemContractTest by testSuite {
    test("work group children use both coordinates of a one-based commit") {
        val index = Int.MAX_VALUE + 1L
        val children = List(2) { ReasoningHistoryItemViewModel(index, Duration.ZERO) }
        val keys = listOf(HistoryRowKey(index, 1), HistoryRowKey(index, 0))
        assertEquals(keys, WorkGroupHistoryItemState.Expanded(children, Duration.ZERO, keys).childKeys)
        assertFailsWith<IllegalArgumentException> { WorkGroupHistoryItemState.Expanded(children, Duration.ZERO, keys.reversed()) }
        assertFailsWith<IllegalArgumentException> { WorkGroupHistoryItemState.Expanded(children, Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { ReasoningHistoryItemViewModel(0L, Duration.ZERO) }
    }

    test("expandedStateAcceptsAnyNonEmptyNewestFirstChildren") {
        val children = listOf<WorkGroupChildHistoryItemViewModel>(
            ReasoningHistoryItemViewModel(index = 10, elapsed = Duration.ZERO),
            TestToolHistoryItemViewModel(index = 7),
            TestPatchHistoryItemViewModel(index = 4),
        )

        val expanded = WorkGroupHistoryItemState.Expanded(
            children = children,
            elapsed = 5.milliseconds,
        )

        assertEquals(children, expanded.children)
        assertEquals(
            children.take(1),
            WorkGroupHistoryItemState.Expanded(
                children = children.take(1),
                elapsed = Duration.ZERO,
            ).children,
        )
        assertFailsWith<IllegalArgumentException> {
            WorkGroupHistoryItemState.Expanded(
                children = emptyList(),
                elapsed = Duration.ZERO,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            WorkGroupHistoryItemState.Expanded(
                children = children.reversed(),
                elapsed = Duration.ZERO,
            )
        }
    }

    test("open work group state validates counts and elapsed") {
        val open = WorkGroupHistoryItemState.Open(
            expanded = true,
            committedWorkCount = 2,
            pendingWorkCount = 1,
            progressNoteCount = 1,
            elapsed = 5.milliseconds,
        )
        assertTrue(open.expanded)
        assertEquals(2, open.committedWorkCount)
        assertEquals(1, open.pendingWorkCount)
        assertEquals(1, open.progressNoteCount)
        assertEquals(1, WorkGroupHistoryItemState.Open(progressNoteCount = 1).progressNoteCount)
        assertEquals(1, WorkGroupHistoryItemState.Open(pendingWorkCount = 1).pendingWorkCount)

        assertFailsWith<IllegalArgumentException> { WorkGroupHistoryItemState.Open() }
        assertFailsWith<IllegalArgumentException> {
            WorkGroupHistoryItemState.Open(committedWorkCount = -1, progressNoteCount = 1)
        }
        assertFailsWith<IllegalArgumentException> {
            WorkGroupHistoryItemState.Open(committedWorkCount = 1, pendingWorkCount = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            WorkGroupHistoryItemState.Open(committedWorkCount = 1, progressNoteCount = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            WorkGroupHistoryItemState.Open(committedWorkCount = 1, elapsed = Duration.INFINITE)
        }
    }

    test("progress note states enforce non-nested children, composite keys, and open invariants") {
        val note = TestProgressNoteHistoryItemViewModel(commitIndex = 9, partIndex = 1)
        assertEquals(HistoryRowKey(9, 1), note.rowKey)
        assertEquals(9L, note.index)

        val openLive = ProgressNoteHistoryItemState.Open(expanded = false, hasLiveTail = true)
        assertFalse(openLive.expanded)
        assertTrue(openLive.hasLiveTail)
        assertEquals(2, ProgressNoteHistoryItemState.Open(committedWorkCount = 2, pendingWorkCount = 1).committedWorkCount)

        assertFailsWith<IllegalArgumentException> { ProgressNoteHistoryItemState.Open() }
        assertFailsWith<IllegalArgumentException> {
            ProgressNoteHistoryItemState.Open(committedWorkCount = -1, hasLiveTail = true)
        }
        assertFailsWith<IllegalArgumentException> {
            ProgressNoteHistoryItemState.Open(committedWorkCount = 1, elapsed = (-1).milliseconds)
        }

        val multiPart = List(2) { ReasoningHistoryItemViewModel(12L, Duration.ZERO) }
        val keys = listOf(HistoryRowKey(12L, 1), HistoryRowKey(12L, 0))
        assertEquals(keys, ProgressNoteHistoryItemState.Expanded(multiPart, keys).childKeys)
        assertFailsWith<IllegalArgumentException> { ProgressNoteHistoryItemState.Expanded(multiPart, keys.reversed()) }
        assertFailsWith<IllegalArgumentException> { ProgressNoteHistoryItemState.Expanded(emptyList()) }
        assertFailsWith<IllegalArgumentException> { ProgressNoteHistoryItemState.Expanded(listOf(note)) }
    }

    test("live tail state and open work group streaming ownership enforce three-level bounds") {
        assertEquals(HistoryLiveTailState(visible = true, depth = 0), HistoryLiveTailState.Unowned)
        assertEquals(1, HistoryLiveTailState(visible = false, depth = 1).depth)
        assertEquals(2, HistoryLiveTailState(visible = false, depth = 2).depth)
        assertFailsWith<IllegalArgumentException> { HistoryLiveTailState(visible = false, depth = 0) }
        assertFailsWith<IllegalArgumentException> { HistoryLiveTailState(visible = true, depth = 3) }
        assertFailsWith<IllegalArgumentException> { HistoryLiveTailState(visible = true, depth = -1) }

        val events = MutableSharedFlow<AgentStreamEvent>()
        val stream = TurnStream(RevertClock(0), TurnClock(1), "flow-1", 0L)
        assertTrue(HistoryStreamingItem.Started.belongsToOpenWorkGroup())
        assertTrue(HistoryStreamingItem.Compacting.belongsToOpenWorkGroup())
        assertTrue(
            HistoryStreamingItem.Output(
                HistoryStreamingKind.Reasoning,
                events,
                HistoryStreamingOutput(stream, listOf(HistoryStreamingPart.Reasoning(0u, "think"))),
            ).belongsToOpenWorkGroup(),
        )
        assertTrue(
            HistoryStreamingItem.Output(
                HistoryStreamingKind.ToolCall,
                events,
                HistoryStreamingOutput(stream, listOf(HistoryStreamingPart.ToolCall(0u, "c1", "run", "{}"))),
            ).belongsToOpenWorkGroup(),
        )
        assertTrue(
            HistoryStreamingItem.Output(
                HistoryStreamingKind.Message,
                events,
                HistoryStreamingOutput(stream, listOf(HistoryStreamingPart.Message(0u, MessagePhase.Commentary, "step"))),
            ).belongsToOpenWorkGroup(),
        )
        assertFalse(
            HistoryStreamingItem.Output(
                HistoryStreamingKind.Message,
                events,
                HistoryStreamingOutput(stream, listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "done"))),
            ).belongsToOpenWorkGroup(),
        )
        assertFalse(
            HistoryStreamingItem.Output(
                HistoryStreamingKind.Message,
                events,
                HistoryStreamingOutput(
                    stream,
                    listOf(
                        HistoryStreamingPart.Reasoning(0u, "think"),
                        HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, "done"),
                    ),
                ),
            ).belongsToOpenWorkGroup(),
        )
    }
}

private class TestToolHistoryItemViewModel(
    override val index: Long,
) : ToolHistoryItemViewModel {
    override val state: StateFlow<ToolHistoryItemState> =
        MutableStateFlow(
            ToolHistoryItemState.Failed(
                io.github.stream29.kodex.app.history.contract.HistoryReadFailure(IllegalStateException("Tool unavailable")),
            ),
        )

    override fun expand() = Unit

    override fun collapse() = Unit
}

private class TestPatchHistoryItemViewModel(
    override val index: Long,
) : PatchHistoryItemViewModel {
    override val state: StateFlow<PatchHistoryItemState> =
        MutableStateFlow(
            PatchHistoryItemState.Failed(
                io.github.stream29.kodex.app.history.contract.HistoryReadFailure(IllegalStateException("Patch unavailable")),
            ),
        )

    override fun expand() = Unit

    override fun collapse() = Unit
}

private class TestProgressNoteHistoryItemViewModel(
    override val commitIndex: Long,
    override val partIndex: Int = 0,
) : ProgressNoteHistoryItemViewModel {
    override val message: String = "progress"
    override val workItemCount: Int = 0
    override val elapsed: Duration = Duration.ZERO
    override val state: StateFlow<ProgressNoteHistoryItemState> =
        MutableStateFlow(ProgressNoteHistoryItemState.Leaf)

    override fun toggle() = Unit
}
