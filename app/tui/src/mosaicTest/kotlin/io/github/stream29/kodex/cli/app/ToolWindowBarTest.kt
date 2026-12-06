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
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val toolWindowBarTest by testSuite {
    test("shows Schedules at each width tier and never exceeds terminal width") {
        val tiers = mapOf(
            54 to listOf("[Sessions]", "[ACP Sessions]", "[Schedules]", "[History]", "[Terminal]"),
            53 to listOf("[Sessions]", "[ACP]", "[Sched]", "[History]", "[Terminal]"),
            40 to listOf("[Sess]", "[ACP]", "[Sch]", "[Idx]", "[Term]"),
            26 to listOf("[S]", "[A]", "[C]", "[H]", "[T]"),
            14 to listOf("S", "A", "C", "H", "T"),
        )
        for ((columns, labels) in tiers) {
            assertEquals(labels, toolWindowBarButtons(columns, null, null).map { it.label })
        }
        for (columns in 0..55) {
            val buttons = toolWindowBarButtons(columns, ToolWindowId.Schedules, ToolWindowId.TerminalSessions)
            assertTrue(buttons.sumOf { it.label.length } <= columns, "columns=$columns, buttons=$buttons")
            if (columns >= 1) assertTrue(buttons.any { it.id == ToolWindowId.Schedules }, "columns=$columns")
            if (columns >= 5) assertEquals(ToolWindowId.entries.toSet(), buttons.map { it.id }.toSet())
        }
        assertEquals(
            ToolWindowId.AcpSessions, toolWindowBarButtons(1, ToolWindowId.AcpSessions, null).single().id,
        )
        assertEquals(
            listOf(ToolWindowId.Sessions, ToolWindowId.TerminalSessions),
            toolWindowBarButtons(2, ToolWindowId.Sessions, ToolWindowId.TerminalSessions).map { it.id },
        )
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
            assertTrue(bar.endsWith("[Idx] [Term]"), screen)

            sendMouseEvent(MouseEvent(1, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(1, 0, MouseEvent.Type.Release))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(7, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(7, 0, MouseEvent.Type.Release))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(12, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(12, 0, MouseEvent.Type.Release))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(38, 0, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(38, 0, MouseEvent.Type.Release))
            awaitSnapshot()
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSnapshot()
            assertEquals(
                listOf(
                    ToolWindowId.Sessions, ToolWindowId.AcpSessions, ToolWindowId.Schedules,
                    ToolWindowId.TerminalSessions, ToolWindowId.TerminalSessions,
                ),
                toggles,
            )
        }
    }
}
