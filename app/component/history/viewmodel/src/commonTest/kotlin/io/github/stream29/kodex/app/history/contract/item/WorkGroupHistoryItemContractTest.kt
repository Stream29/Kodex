package io.github.stream29.kodex.app.history.contract.item

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.HistoryLiveTailState
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryRowKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.HistoryStreamingSegment
import io.github.stream29.kodex.app.history.contract.HistoryStreamingWorkGroupKey
import io.github.stream29.kodex.app.history.contract.hasLeadingOpenWork
import io.github.stream29.kodex.app.history.contract.projectSegments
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
        assertFailsWith<IllegalArgumentException> {
            WorkGroupHistoryItemState.Expanded(
                children,
                Duration.ZERO,
                listOf(HistoryRowKey.sealedWorkGroup(HistoryPosition(index, 1)), HistoryRowKey(index, 0)),
            )
        }
        assertFailsWith<IllegalArgumentException> { WorkGroupHistoryItemState.Expanded(children, Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { ReasoningHistoryItemViewModel(0L, Duration.ZERO) }

        val posA = HistoryPosition(238L, 0)
        val posB = HistoryPosition(238L, 2)
        val committedB = HistoryRowKey(238L, 2)
        val sealedA = HistoryRowKey.sealedWorkGroup(posA)
        val sealedB = HistoryRowKey.sealedWorkGroup(posB)
        val openNull = HistoryRowKey.openWorkGroup(null)
        val openAfterB = HistoryRowKey.openWorkGroup(posB)
        assertEquals(HistoryRowKind.Committed, committedB.kind)
        assertEquals(HistoryRowKind.SealedWorkGroup, sealedB.kind)
        assertEquals(HistoryRowKind.OpenWorkGroup, openAfterB.kind)
        assertEquals(5, setOf(committedB, sealedA, sealedB, openNull, openAfterB).size)

        val stubGroup = object : WorkGroupHistoryItemViewModel {
            override val indexRange = 5L..8L
            override val itemCount = 1
            override val state = MutableStateFlow<WorkGroupHistoryItemState>(WorkGroupHistoryItemState.Collapsed(Duration.ZERO))
            override fun expand() = Unit
            override fun collapse() = Unit
        }
        assertEquals(PositionSpan.ofCommits(5L, 8L), stubGroup.positionRange)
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

    test("live tail state and segmented streaming projection separate leading work, top-level messages, and post-message work") {
        assertEquals(HistoryLiveTailState(visible = true, depth = 0), HistoryLiveTailState.Unowned)
        assertEquals(1, HistoryLiveTailState(visible = false, depth = 1).depth)
        assertEquals(2, HistoryLiveTailState(visible = false, depth = 2).depth)
        assertFailsWith<IllegalArgumentException> { HistoryLiveTailState(visible = false, depth = 0) }
        assertFailsWith<IllegalArgumentException> { HistoryLiveTailState(visible = true, depth = 3) }
        assertFailsWith<IllegalArgumentException> { HistoryLiveTailState(visible = true, depth = -1) }

        val events = MutableSharedFlow<AgentStreamEvent>()
        val stream = TurnStream(RevertClock(0), TurnClock(1), "flow-1", 0L)
        fun typed(kind: HistoryStreamingKind, vararg parts: HistoryStreamingPart) =
            HistoryStreamingItem.Output(kind, events, HistoryStreamingOutput(stream, parts.toList()))

        // Segment invariants reject invalid constructions.
        assertFailsWith<IllegalArgumentException> {
            HistoryStreamingSegment.LeadingStatus(typed(HistoryStreamingKind.Reasoning))
        }
        assertFailsWith<IllegalArgumentException> {
            HistoryStreamingSegment.Work(
                listOf(HistoryStreamingPart.Message(0u, MessagePhase.Commentary, "msg")),
                afterMessagePartIndex = null,
            )
        }

        // Started and Compacting are LeadingStatus with hasLeadingOpenWork = true.
        assertEquals(listOf(HistoryStreamingSegment.LeadingStatus(HistoryStreamingItem.Started)), HistoryStreamingItem.Started.projectSegments())
        assertTrue(HistoryStreamingItem.Started.hasLeadingOpenWork())
        assertEquals(listOf(HistoryStreamingSegment.LeadingStatus(HistoryStreamingItem.Compacting)), HistoryStreamingItem.Compacting.projectSegments())
        assertTrue(HistoryStreamingItem.Compacting.hasLeadingOpenWork())

        // Empty typed output projects to no segments.
        val emptyTyped = typed(HistoryStreamingKind.Unknown)
        assertEquals(emptyList(), emptyTyped.projectSegments())
        assertFalse(emptyTyped.hasLeadingOpenWork())

        // Pure Commentary, pure FinalAnswer, and Commentary -> FinalAnswer are top-level messages with hasLeadingOpenWork = false.
        val commentary = HistoryStreamingPart.Message(0u, MessagePhase.Commentary, "step")
        val finalAnswer = HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "done")
        val pureCommentary = typed(HistoryStreamingKind.Message, commentary)
        assertEquals(listOf(HistoryStreamingSegment.Message(commentary, showHeading = true)), pureCommentary.projectSegments())
        assertFalse(pureCommentary.hasLeadingOpenWork())

        val pureFinal = typed(HistoryStreamingKind.Message, finalAnswer)
        assertEquals(listOf(HistoryStreamingSegment.Message(finalAnswer, showHeading = true)), pureFinal.projectSegments())
        assertFalse(pureFinal.hasLeadingOpenWork())

        val secondFinal = HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, "done")
        val consecutiveMessages = typed(HistoryStreamingKind.Message, commentary, secondFinal)
        assertEquals(
            listOf(
                HistoryStreamingSegment.Message(commentary, showHeading = true),
                HistoryStreamingSegment.Message(secondFinal, showHeading = false),
            ),
            consecutiveMessages.projectSegments(),
        )
        assertFalse(consecutiveMessages.hasLeadingOpenWork())

        // Commentary -> Reasoning has no leading open work; trailing reasoning starts after part 0.
        val trailingReason = HistoryStreamingPart.Reasoning(1u, "after commentary")
        val commentaryThenWork = typed(HistoryStreamingKind.Reasoning, commentary, trailingReason)
        assertEquals(
            listOf(
                HistoryStreamingSegment.Message(commentary, showHeading = true),
                HistoryStreamingSegment.Work(listOf(trailingReason), afterMessagePartIndex = 0u),
            ),
            commentaryThenWork.projectSegments(),
        )
        assertFalse(commentaryThenWork.hasLeadingOpenWork())

        // Contiguous leading work + Commentary + post-message work + Final (even if input parts are unsorted).
        val r1 = HistoryStreamingPart.Reasoning(0u, "think-1")
        val t1 = HistoryStreamingPart.ToolCall(1u, "c1", "run", "{}")
        val c1 = HistoryStreamingPart.Message(2u, MessagePhase.Commentary, "progress")
        val r2 = HistoryStreamingPart.Reasoning(3u, "think-2")
        val f1 = HistoryStreamingPart.Message(4u, MessagePhase.FinalAnswer, "final")
        val multiSegment = typed(HistoryStreamingKind.Message, f1, r1, r2, t1, c1)
        assertEquals(
            listOf(
                HistoryStreamingSegment.Work(listOf(r1, t1), afterMessagePartIndex = null),
                HistoryStreamingSegment.Message(c1, showHeading = true),
                HistoryStreamingSegment.Work(listOf(r2), afterMessagePartIndex = 2u),
                HistoryStreamingSegment.Message(f1, showHeading = true),
            ),
            multiSegment.projectSegments(),
        )
        assertTrue(multiSegment.hasLeadingOpenWork())

        // Reverse case: Reasoning -> Final still has leading open work before the top-level Final message.
        val rOnly = HistoryStreamingPart.Reasoning(0u, "think")
        val fOnly = HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, "done")
        val reasoningThenFinal = typed(HistoryStreamingKind.Message, rOnly, fOnly)
        assertEquals(
            listOf(
                HistoryStreamingSegment.Work(listOf(rOnly), afterMessagePartIndex = null),
                HistoryStreamingSegment.Message(fOnly, showHeading = true),
            ),
            reasoningThenFinal.projectSegments(),
        )
        assertTrue(reasoningThenFinal.hasLeadingOpenWork())

        // Legacy untyped outputs map non-message streams to leading work and message streams to top-level messages.
        val legacyWork = HistoryStreamingItem.Output(HistoryStreamingKind.Reasoning, events, typed = null)
        assertEquals(listOf(HistoryStreamingSegment.Work(emptyList(), afterMessagePartIndex = null)), legacyWork.projectSegments())
        assertTrue(legacyWork.hasLeadingOpenWork())

        val legacyMessage = HistoryStreamingItem.Output(HistoryStreamingKind.Message, events, typed = null)
        assertEquals(listOf(HistoryStreamingSegment.Message(part = null, showHeading = true)), legacyMessage.projectSegments())
        assertFalse(legacyMessage.hasLeadingOpenWork())

        // HistoryStreamingWorkGroupKey distinguishes generation, stream identity, and message boundary.
        val stream2 = TurnStream(RevertClock(0), TurnClock(1), "flow-2", 0L)
        val keys = setOf(
            HistoryStreamingWorkGroupKey(0L, stream, null),
            HistoryStreamingWorkGroupKey(0L, stream, 2u),
            HistoryStreamingWorkGroupKey(1L, stream, null),
            HistoryStreamingWorkGroupKey(0L, stream2, null),
        )
        assertEquals(4, keys.size)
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
