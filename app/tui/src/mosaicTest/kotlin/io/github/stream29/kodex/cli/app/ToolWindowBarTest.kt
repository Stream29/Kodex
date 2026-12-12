package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.SnapshotStrategy
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import kotlinx.coroutines.TimeoutCancellationException
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.settings.ToolWindowId
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

val toolWindowBarTest by testSuite {
    test("shows Sessions, Tasks and Schedules in order without exceeding terminal width") {
        val tiers = mapOf(
            58 to listOf("[Sessions]", "[Tasks]", "[Schedules]", "[History]", "[Subagents]", "[Terminal]"),
            54 to listOf("[Sessions]", "[Tasks]", "[Sched]", "[History]", "[Subagents]", "[Terminal]"),
            33 to listOf("[Sess]", "[Task]", "[Sch]", "[Idx]", "[Sub]", "[Term]"),
            18 to listOf("[S]", "[T]", "[C]", "[H]", "[A]", "[X]"),
            14 to listOf("S", "T", "C", "H", "A", "X"),
        )
        for ((columns, labels) in tiers) {
            assertEquals(labels, toolWindowBarButtons(columns, null, null).map { it.label })
        }
        val tuiTools = setOf(
            ToolWindowId.Sessions, ToolWindowId.Tasks, ToolWindowId.Schedules,
            ToolWindowId.HistoryIndex, ToolWindowId.Subagents, ToolWindowId.TerminalSessions,
        )
        for (columns in 0..65) {
            val buttons = toolWindowBarButtons(columns, ToolWindowId.Schedules, ToolWindowId.TerminalSessions)
            assertTrue(buttons.sumOf { it.label.length } <= columns, "columns=$columns, buttons=$buttons")
            if (columns >= 1) assertTrue(buttons.any { it.id == ToolWindowId.Schedules }, "columns=$columns")
            if (columns >= 6) assertEquals(tuiTools, buttons.map { it.id }.toSet())
            for (right in listOf(ToolWindowId.Preview, ToolWindowId.SessionConfig)) {
                assertEquals(
                    toolWindowBarButtons(columns, null, null),
                    toolWindowBarButtons(columns, ToolWindowId.Files, right),
                    "columns=$columns, right=$right",
                )
            }
        }
        assertEquals(
            ToolWindowId.Tasks, toolWindowBarButtons(1, ToolWindowId.Tasks, null).single().id,
        )
        assertEquals(
            listOf(ToolWindowId.Sessions, ToolWindowId.TerminalSessions),
            toolWindowBarButtons(2, ToolWindowId.Sessions, ToolWindowId.TerminalSessions).map { it.id },
        )
    }

    test("legacy left window preference falls back to Sessions") {
        val restored = Json.decodeFromString<ToolWindowId>("\"acp_sessions\"")
        assertEquals(ToolWindowId.Sessions, restored)
        assertEquals("[Sessions]", toolWindowBarButtons(80, restored, null).first().label)
    }

    test("mouse and keyboard target the visible toggles at opposite edges") {
        var toggles by mutableStateOf(emptyList<ToolWindowId>())
        runMosaicTest {
            val screen = setContentAndSnapshot {
                Column {
                    ToolWindowBar(
                        columns = 39,
                        activeLeft = ToolWindowId.Sessions,
                        activeRight = ToolWindowId.TerminalSessions,
                        onToggle = { toggles += it },
                    )
                    Text("Toggles: ${toggles.size}")
                }
            }
            val bar = screen.lineSequence().first().trimEnd()
            assertTrue(bar.startsWith("[Sess]"), screen)
            assertTrue(bar.endsWith("[Idx] [Sub] [Term]"), screen)

            sendMouseEvent(MouseEvent(1, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(1, 0, MouseEvent.Type.Release))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(7, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(7, 0, MouseEvent.Type.Release))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(12, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(12, 0, MouseEvent.Type.Release))
            awaitSnapshot()
            for (label in listOf("[Idx]", "[Sub]")) {
                val column = bar.indexOf(label) + 1
                sendMouseEvent(MouseEvent(column, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
                sendMouseEvent(MouseEvent(column, 0, MouseEvent.Type.Release))
                awaitSnapshot()
            }
            sendMouseEvent(MouseEvent(38, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(38, 0, MouseEvent.Type.Release))
            awaitSnapshot()
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshot()
            assertEquals(
                listOf(
                    ToolWindowId.Sessions, ToolWindowId.Tasks, ToolWindowId.Schedules,
                    ToolWindowId.HistoryIndex, ToolWindowId.Subagents,
                    ToolWindowId.TerminalSessions, ToolWindowId.TerminalSessions,
                ),
                toggles,
            )
        }
    }

    test("focused tool window toggle produces a visible ANSI highlight difference and moves with Tab") {
        val ansiSnapshots = SnapshotStrategy { mosaic ->
            mosaic.draw().render(AnsiLevel.TRUECOLOR, supportsKittyUnderlines = false)
        }
        fun focusedToggle(label: String) = Regex("\u001B\\[(?:[0-9]+;)*4(?:;[0-9]+)*m${Regex.escape(label)}")
        runMosaicTest(snapshotStrategy = ansiSnapshots) {
            setContentAndSnapshot {
                ToolWindowBar(
                    columns = 58,
                    activeLeft = null,
                    activeRight = null,
                    onToggle = {},
                )
            }
            val initial = awaitToolBarAnsiUntil { focusedToggle("[Sessions]").containsMatchIn(it) }
            assertTrue(focusedToggle("[Sessions]").containsMatchIn(initial), initial)
            assertFalse(focusedToggle("[Tasks]").containsMatchIn(initial), initial)

            sendKeyEvent(KeyboardEvent(codepoint = 9))
            val afterTab = awaitToolBarAnsiUntil { it != initial }
            assertNotEquals(initial, afterTab)
            assertFalse(focusedToggle("[Sessions]").containsMatchIn(afterTab), afterTab)
            assertTrue(focusedToggle("[Tasks]").containsMatchIn(afterTab), afterTab)
        }
    }
}

private suspend fun TestMosaic<String>.awaitToolBarAnsiUntil(predicate: (String) -> Boolean): String {
    var latest = ""
    repeat(5) {
        latest = try {
            awaitSnapshot()
        } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.TRUECOLOR, supportsKittyUnderlines = false)
        }
        if (predicate(latest)) return latest
    }
    return latest
}
