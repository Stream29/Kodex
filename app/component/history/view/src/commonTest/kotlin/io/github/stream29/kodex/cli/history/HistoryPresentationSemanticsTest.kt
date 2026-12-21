package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.HistoryLiveTailState
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.HistoryStreamingSegment
import io.github.stream29.kodex.app.history.contract.HistoryStreamingWorkGroupKey
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState as Note
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val historyPresentationSemanticsTest by testSuite {
    test("workGroupTitle uses tool/tools without Take prefix and falls back to commits when work count is zero") {
        assertEquals("1 tool", workGroupTitle(1, 0))
        assertEquals("4 tools", workGroupTitle(4, 3))
        assertEquals("1 commit", workGroupTitle(0, 1))
        assertEquals("3 commits", workGroupTitle(0, 3))
    }

    test("progressNoteMetadata formats tool count and committed elapsed without todo progress or zero tools") {
        assertEquals("", progressNoteMetadata(Note.Leaf, workItemCount = 0, elapsed = Duration.ZERO))
        assertEquals(
            "1 tool +1.5s",
            progressNoteMetadata(Note.Collapsed, workItemCount = 1, elapsed = 1_500.milliseconds),
        )
        assertEquals(
            "2 tools +6.4s",
            progressNoteMetadata(
                Note.Expanded(listOf(ReasoningHistoryItemViewModel(2L, Duration.ZERO, "A"))),
                workItemCount = 2,
                elapsed = 6_400.milliseconds,
            ),
        )
        assertEquals(
            "1 tool +2s",
            progressNoteMetadata(
                Note.Expanding(Job().apply { complete() }),
                workItemCount = 1,
                elapsed = 2.seconds,
            ),
        )
        assertEquals(
            "1 tool +2s",
            progressNoteMetadata(
                Note.Failed(HistoryReadFailure(IllegalStateException("offline"))),
                workItemCount = 1,
                elapsed = 2.seconds,
            ),
        )
        assertEquals(
            "3 tools +2.4s",
            progressNoteMetadata(
                Note.Open(
                    expanded = true,
                    committedWorkCount = 2,
                    pendingWorkCount = 1,
                    hasLiveTail = true,
                    elapsed = 2_400.milliseconds,
                ),
                workItemCount = 0,
                elapsed = Duration.ZERO,
            ),
        )
        // Pending-only open note must not fabricate committed elapsed time.
        assertEquals(
            "1 tool",
            progressNoteMetadata(
                Note.Open(
                    expanded = false,
                    committedWorkCount = 0,
                    pendingWorkCount = 1,
                    hasLiveTail = true,
                    elapsed = Duration.ZERO,
                ),
                workItemCount = 0,
                elapsed = Duration.ZERO,
            ),
        )
        // Streaming text alone does not count as a tool and never produces "0 tools".
        assertEquals(
            "",
            progressNoteMetadata(
                Note.Open(
                    expanded = false,
                    committedWorkCount = 0,
                    pendingWorkCount = 0,
                    hasLiveTail = true,
                    elapsed = Duration.ZERO,
                ),
                workItemCount = 0,
                elapsed = Duration.ZERO,
            ),
        )
    }

    test("historyToolDisplayStatus omits redundant completed and succeeded labels while preserving other statuses") {
        assertEquals("", "".historyToolDisplayStatus())
        assertEquals("", "   ".historyToolDisplayStatus())
        assertEquals("", "completed".historyToolDisplayStatus())
        assertEquals("", "Completed".historyToolDisplayStatus())
        assertEquals("", "succeeded".historyToolDisplayStatus())
        assertEquals("", "SUCCEEDED".historyToolDisplayStatus())
        assertEquals("running", "running".historyToolDisplayStatus())
        assertEquals("streaming", "streaming".historyToolDisplayStatus())
        assertEquals("failed", "failed".historyToolDisplayStatus())
        assertEquals("in_progress", "in_progress".historyToolDisplayStatus())
        assertEquals("incomplete", "incomplete".historyToolDisplayStatus())
        assertEquals("cancelled", "cancelled".historyToolDisplayStatus())
    }

    test("projectVisibleStreamingRows orders segmented rows newest-first with exact depth, collapse isolation, and segment payloads") {
        val events = MutableSharedFlow<AgentStreamEvent>()
        val stream = TurnStream(RevertClock(0), TurnClock(1), "flow-view", 5L)
        val r1 = HistoryStreamingPart.Reasoning(0u, "R1")
        val c1 = HistoryStreamingPart.Message(1u, MessagePhase.Commentary, "C1")
        val r2 = HistoryStreamingPart.Reasoning(2u, "R2")
        val t2 = HistoryStreamingPart.ToolCall(3u, "call-2", "run", "{}")
        val f1 = HistoryStreamingPart.Message(4u, MessagePhase.FinalAnswer, "F1")
        val fullStream = HistoryStreamingItem.Output(
            HistoryStreamingKind.Message,
            events,
            HistoryStreamingOutput(stream, listOf(r1, c1, r2, t2, f1)),
        )

        // 1. Detached window (showLiveTail = false) never mounts streaming rows or transient headings.
        assertEquals(
            emptyList(),
            projectVisibleStreamingRows(
                generation = 1L,
                streaming = fullStream,
                showLiveTail = false,
                tailState = HistoryLiveTailState(visible = true, depth = 2),
                collapsedWorkGroups = emptySet(),
            ),
        )

        // 2. Started / Compacting without committed open group render at depth 0 with no synthetic group heading.
        for (status in listOf(HistoryStreamingItem.Started, HistoryStreamingItem.Compacting)) {
            val unowned = projectVisibleStreamingRows(1L, status, true, HistoryLiveTailState.Unowned, emptySet())
            assertEquals(1, unowned.size)
            val seg = assertIs<ProjectedStreamingRow.Segment>(unowned.single())
            assertEquals(0, seg.depth)
            assertEquals(HistoryStreamingSegment.LeadingStatus(status), seg.segment)

            val attached = projectVisibleStreamingRows(1L, status, true, HistoryLiveTailState(visible = true, depth = 2), emptySet())
            assertEquals(2, assertIs<ProjectedStreamingRow.Segment>(attached.single()).depth)

            val hidden = projectVisibleStreamingRows(1L, status, true, HistoryLiveTailState(visible = false, depth = 2), emptySet())
            assertEquals(emptyList(), hidden)
        }

        // 3. Committed open group + open ProgressNote (depth 2): leading R1 continues open note; R2+T2 form standalone group.
        val expandedRows = projectVisibleStreamingRows(
            generation = 1L,
            streaming = fullStream,
            showLiveTail = true,
            tailState = HistoryLiveTailState(visible = true, depth = 2),
            collapsedWorkGroups = emptySet(),
        )
        assertEquals(5, expandedRows.size)
        // Newest-first: F1 (depth 0), Work(R2,T2) (depth 1), Heading("2 tools", depth 0), C1 (depth 0), Work(R1) (depth 2).
        val fRow = assertIs<ProjectedStreamingRow.Segment>(expandedRows[0])
        assertEquals(0, fRow.depth)
        assertEquals(listOf(f1), assertIs<HistoryStreamingItem.Output>(fRow.item).typed?.parts)
        assertEquals(stream, assertIs<HistoryStreamingItem.Output>(fRow.item).typed?.stream)

        val work2Row = assertIs<ProjectedStreamingRow.Segment>(expandedRows[1])
        assertEquals(1, work2Row.depth)
        val work2Out = assertIs<HistoryStreamingItem.Output>(work2Row.item)
        assertEquals(listOf(r2, t2), work2Out.typed?.parts)
        assertTrue(work2Out.typed!!.parts.none { it is HistoryStreamingPart.Message })

        val work2Heading = assertIs<ProjectedStreamingRow.WorkGroupHeading>(expandedRows[2])
        assertEquals(0, work2Heading.depth)
        assertEquals("2 tools", work2Heading.title)
        assertTrue(work2Heading.expanded)
        assertEquals(HistoryStreamingWorkGroupKey(1L, stream, afterMessagePartIndex = 1u), work2Heading.groupKey)

        val cRow = assertIs<ProjectedStreamingRow.Segment>(expandedRows[3])
        assertEquals(0, cRow.depth)
        assertEquals(listOf(c1), assertIs<HistoryStreamingItem.Output>(cRow.item).typed?.parts)

        val work1Row = assertIs<ProjectedStreamingRow.Segment>(expandedRows[4])
        assertEquals(2, work1Row.depth)
        assertEquals(listOf(r1), assertIs<HistoryStreamingItem.Output>(work1Row.item).typed?.parts)

        // 4. Collapsing open note/group hides ONLY leading R1; Commentary, standalone group (R2+T2), and Final stay visible.
        val openCollapsedRows = projectVisibleStreamingRows(
            generation = 1L,
            streaming = fullStream,
            showLiveTail = true,
            tailState = HistoryLiveTailState(visible = false, depth = 2),
            collapsedWorkGroups = emptySet(),
        )
        assertEquals(4, openCollapsedRows.size)
        assertEquals(listOf(0, 1, 0, 0), openCollapsedRows.map { it.depth })
        assertTrue(openCollapsedRows.none { (it as? ProjectedStreamingRow.Segment)?.segment is HistoryStreamingSegment.Work && (it.segment as HistoryStreamingSegment.Work).afterMessagePartIndex == null })

        // 5. Manually collapsing standalone group (after part 1) hides ONLY Work(R2,T2), keeps its collapsed heading + both messages.
        val keyAfterC1 = HistoryStreamingWorkGroupKey(1L, stream, afterMessagePartIndex = 1u)
        val manualCollapsedRows = projectVisibleStreamingRows(
            generation = 1L,
            streaming = fullStream,
            showLiveTail = true,
            tailState = HistoryLiveTailState(visible = false, depth = 2),
            collapsedWorkGroups = setOf(keyAfterC1),
        )
        assertEquals(3, manualCollapsedRows.size)
        assertIs<HistoryStreamingSegment.Message>(assertIs<ProjectedStreamingRow.Segment>(manualCollapsedRows[0]).segment)
        val collapsedHeading = assertIs<ProjectedStreamingRow.WorkGroupHeading>(manualCollapsedRows[1])
        assertFalse(collapsedHeading.expanded)
        assertEquals("2 tools", collapsedHeading.title)
        assertIs<HistoryStreamingSegment.Message>(assertIs<ProjectedStreamingRow.Segment>(manualCollapsedRows[2]).segment)

        // 6. Reverse case: collapsed open group + Reasoning -> Final keeps Reasoning hidden and shows ONLY Final at depth 0.
        val reverseStream = HistoryStreamingItem.Output(
            HistoryStreamingKind.Message,
            events,
            HistoryStreamingOutput(stream, listOf(r1, f1)),
        )
        val reverseRows = projectVisibleStreamingRows(
            generation = 1L,
            streaming = reverseStream,
            showLiveTail = true,
            tailState = HistoryLiveTailState(visible = false, depth = 1),
            collapsedWorkGroups = emptySet(),
        )
        assertEquals(1, reverseRows.size)
        val reverseFinal = assertIs<ProjectedStreamingRow.Segment>(reverseRows.single())
        assertEquals(0, reverseFinal.depth)
        assertEquals(HistoryStreamingSegment.Message(f1, showHeading = true), reverseFinal.segment)

        // 7. No committed open group (Unowned): both leading and post-message work form independent standalone groups.
        val keyLeading = HistoryStreamingWorkGroupKey(1L, stream, afterMessagePartIndex = null)
        val unownedRows = projectVisibleStreamingRows(
            generation = 1L,
            streaming = fullStream,
            showLiveTail = true,
            tailState = HistoryLiveTailState.Unowned,
            collapsedWorkGroups = setOf(keyLeading),
        )
        // Newest-first: F1, Work(R2,T2), Heading(2 tools, expanded), C1, Heading(1 tool, collapsed) — R1 hidden only.
        assertEquals(5, unownedRows.size)
        assertEquals(listOf(0, 1, 0, 0, 0), unownedRows.map { it.depth })
        val postHeading = assertIs<ProjectedStreamingRow.WorkGroupHeading>(unownedRows[2])
        assertTrue(postHeading.expanded)
        val leadHeading = assertIs<ProjectedStreamingRow.WorkGroupHeading>(unownedRows[4])
        assertFalse(leadHeading.expanded)
        assertEquals("1 tool", leadHeading.title)
        assertEquals(keyLeading, leadHeading.groupKey)
    }
}
