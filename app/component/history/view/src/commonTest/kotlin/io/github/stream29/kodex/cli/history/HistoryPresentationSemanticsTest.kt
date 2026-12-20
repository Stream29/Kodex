package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState as Note
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import kotlinx.coroutines.Job
import kotlin.test.assertEquals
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
}
