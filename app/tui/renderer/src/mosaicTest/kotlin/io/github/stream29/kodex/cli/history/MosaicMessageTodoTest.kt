package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.app.history.contract.item.NoticeHistoryItemViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

val mosaicMessageTodoTest by testSuite {
    val steps = listOf(PlanItemArg("Review", StepStatus.Completed), PlanItemArg("Ship", StepStatus.InProgress))
    test("top-level progress notes render steps without a plan heading") {
        val text = renderNote(steps + PlanItemArg("Verify", StepStatus.Pending))
        assertContains(text, "[x] Review")
        assertContains(text, "[>] Ship")
        assertContains(text, "[ ] Verify")
        assertTrue(text.indexOf("Progress") in 0 until text.indexOf("[x]"))
        assertFalse("Update Plan" in text || "1/3" in text)
    }
    test("a clear never renders a zero total") {
        val text = renderNote(emptyList())
        assertContains(text, "Todo cleared")
        assertFalse("0/0" in text || "no steps provided" in text)
    }
}

private suspend fun renderNote(steps: List<PlanItemArg>): String {
    val item = NoticeHistoryItemViewModel(1L, IndexEvent.NoSteer.ProgressNote("Progress", steps), Duration.ZERO)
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
