package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.settings.ToolWindowId
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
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
        val tuiTools = ToolWindowId.entries.filterNot { it == ToolWindowId.SessionConfig }.toSet()
        for (columns in 0..65) {
            val buttons = toolWindowBarButtons(columns, ToolWindowId.Schedules, ToolWindowId.TerminalSessions)
            assertTrue(buttons.sumOf { it.label.length } <= columns, "columns=$columns, buttons=$buttons")
            if (columns >= 1) assertTrue(buttons.any { it.id == ToolWindowId.Schedules }, "columns=$columns")
            if (columns >= 6) assertEquals(tuiTools, buttons.map { it.id }.toSet())
            val sessionConfigFallback = toolWindowBarButtons(columns, null, ToolWindowId.SessionConfig)
            assertTrue(sessionConfigFallback.sumOf { it.label.length } <= columns, "columns=$columns")
            assertTrue(sessionConfigFallback.none { it.id == ToolWindowId.SessionConfig })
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
}
