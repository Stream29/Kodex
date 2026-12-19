package io.github.stream29.kodex.cli.history

import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState as Note
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

val mosaicMessageTodoTest by testSuite {
    val steps = listOf(PlanItemArg("Review", StepStatus.Completed), PlanItemArg("Ship", StepStatus.InProgress))
    test("leaf and expanded notes render steps before actions without a plan heading") {
        val expanded = Note.Expanded(listOf(ReasoningHistoryItemViewModel(2, Duration.ZERO, "Action")))
        for (state in listOf(Note.Leaf, expanded)) {
            val text = renderNote(state, steps + PlanItemArg("Verify", StepStatus.Pending))
            assertContains(text, "[x] Review")
            assertContains(text, "[>] Ship")
            assertContains(text, "[ ] Verify")
            assertTrue(text.indexOf("Progress") in 0 until text.indexOf("[x]"))
            if (state == expanded) assertTrue(text.indexOf("Action") > text.indexOf("Verify"))
            assertFalse("Update Plan" in text || "1/3" in text)
        }
    }
    test("compact notes show progress and a clear never renders a zero total") {
        for (state in listOf(Note.Collapsed, Note.Open(expanded = false, committedWorkCount = 1))) {
            val text = renderNote(state, steps)
            assertContains(text, "1/2 1 action")
            assertFalse("Review" in text || "Ship" in text)
        }
        for (state in listOf(Note.Leaf, Note.Collapsed)) {
            val text = renderNote(state, emptyList())
            assertContains(text, "Todo cleared")
            assertFalse("0/0" in text || "no steps provided" in text)
        }
    }
}

private suspend fun renderNote(initial: Note, steps: List<PlanItemArg>): String {
    val item = object : MessageCommitHistoryItemViewModel {
        override val commitIndex = 1
        override val message = "Progress"
        override val todo = steps
        override val workItemCount = if (initial == Note.Leaf) 0 else 1
        override val elapsed = Duration.ZERO
        override val state = MutableStateFlow(initial)
        override fun toggle() = Unit
    }
    lateinit var text: String
    runMosaicTest {
        text = setContentAndSnapshot {
            Box(Modifier.width(80)) {
                HistoryItemContent(item, MosaicHistoryItemRenderer(item, 0L, null, null))
            }
        }
    }
    return text
}
