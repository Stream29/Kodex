package io.github.stream29.kodex.cli.history

import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Column
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.item.ContextCompactionHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ObservationHistoryItemViewModel
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

val mosaicHistoryMarkdownAndPolishTest by testSuite {
    test("markdownLines preserves leading multi-backtick inline code and intraword double underscores") {
        val sample = """
            ```inline``` followed by plain text
            next line stays normal
            keep foo__bar__baz intact and bold __standalone__
                ```four-space-indented-not-a-fence
            ```kotlin
            val code = 1
            ```
        """.trimIndent()
        val lines = markdownLines(sample)
        assertEquals(
            listOf(
                "inline followed by plain text",
                "next line stays normal",
                "keep foo__bar__baz intact and bold standalone",
                "    ```four-space-indented-not-a-fence",
                "val code = 1",
            ),
            lines.map { it.text },
        )
        assertEquals(listOf(MarkdownSpan(0, 6, code = true)), lines[0].spans)
        assertTrue(lines[1].spans.isEmpty())
        val boldStart = lines[2].text.indexOf("standalone")
        assertEquals(listOf(MarkdownSpan(boldStart, boldStart + "standalone".length, code = false)), lines[2].spans)
        assertTrue(lines[3].spans.isEmpty())
        assertEquals(listOf(MarkdownSpan(0, "val code = 1".length, code = true)), lines[4].spans)
    }

    test("retry observation renders without synthetic +0s elapsed suffix") {
        val retry = ObservationHistoryItemViewModel(index = 4, message = "transient timeout", retryAttempt = 2)
        runMosaicTest {
            val rendered = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(50)) {
                        HistoryItemContent(retry, MosaicHistoryItemRenderer(retry, 1L, null, null))
                    }
                }
            }
            assertTrue("Retry 2" in rendered, rendered)
            assertTrue("transient timeout" in rendered, rendered)
            assertFalse("+0s" in rendered, rendered)
        }
    }

    test("context compaction flips chevron on expand without literal collapse text") {
        val item = ContextCompactionHistoryItemViewModel(
            index = 5,
            elapsed = 2.seconds,
            summary = "Handoff summary line",
        )
        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(50)) {
                        HistoryItemContent(item, MosaicHistoryItemRenderer(item, 1L, null, null))
                    }
                }
            }
            assertTrue(collapsed.startsWith("> Context compacted"), collapsed)
            assertFalse("Handoff summary line" in collapsed, collapsed)
            assertFalse("(collapse)" in collapsed, collapsed)

            sendMouseEvent(MouseEvent(1, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(1, 0, MouseEvent.Type.Release, MouseEvent.Button.Left))
            val expanded = withTimeout(5_000) {
                var snapshot = awaitSnapshot()
                while ("Handoff summary line" !in snapshot) snapshot = awaitSnapshot()
                snapshot
            }
            assertTrue(expanded.startsWith("v Context compacted"), expanded)
            assertFalse("(collapse)" in expanded, expanded)
        }
    }

    test("empty user message still emits its User heading") {
        val item = object : MessageHistoryItemViewModel {
            override val index: Int = 1
            override val state = MutableStateFlow<MessageHistoryItemState>(
                MessageHistoryItemState.Ready(StableUserMessage(emptyList()), Duration.ZERO),
            )
            override suspend fun readTimestamp(): kotlin.time.Instant? = null
        }
        runMosaicTest {
            val rendered = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(50)) {
                        HistoryItemContent(item, MosaicHistoryItemRenderer(item, 1L, null, null))
                    }
                }
            }
            assertEquals(listOf("User +0s", EmptyUserHistoryMessage), rendered.lines().filter(String::isNotBlank))
        }
    }
}
