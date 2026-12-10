package io.github.stream29.kodex.cli.history

import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Column
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import kotlin.test.*
import kotlin.time.Duration

val mosaicReasoningHistoryTest by testSuite {
    test("built-in history focus opens a readable Think summary, but empty summaries stay one line") {
        val readable = ReasoningHistoryItemViewModel(0, Duration.ZERO, "Readable reasoning summary")
        val blank = ReasoningHistoryItemViewModel(1, Duration.ZERO)
        val focus = FocusRequester()
        runMosaicTest {
            val initial = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(40)) {
                        HistoryItemContent(readable, MosaicHistoryItemRenderer(readable, 0, focus, null), null)
                        HistoryItemContent(blank, MosaicHistoryItemRenderer(blank, 0, null, null), null)
                    }
                }
            }
            assertEquals(2, initial.lines().size, initial)
            assertTrue(initial.lines().first().startsWith("> Think"), initial)
            assertTrue(initial.lines().last().startsWith("Think"), initial)
            assertTrue("Think: Readable reasoning summary" in initial, initial)
            assertFalse('\u00B7' in initial, initial)

            assertTrue(focus.requestFocus())
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            var opened = awaitSnapshot()
            repeat(3) { if (opened.lines().size < 3) opened = awaitSnapshot() }
            assertTrue("v Think" in opened && "Readable reasoning summary" in opened, opened)
            assertTrue(readable.expanded.value)
            assertFalse(blank.expanded.value)
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            var closed = awaitSnapshot()
            repeat(3) { if (closed.lines().size > 2) closed = awaitSnapshot() }
            assertFalse(readable.expanded.value)
            assertTrue("Think: Readable reasoning summary" in closed, closed)
            assertFalse('\u00B7' in opened || '\u00B7' in closed)
        }
    }
}
