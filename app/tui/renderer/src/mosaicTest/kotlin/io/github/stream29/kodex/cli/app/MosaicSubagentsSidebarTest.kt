package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.SnapshotStrategy
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val mosaicSubagentsSidebarTest by testSuite {
    test("opens a child by pointer, then returns to the parent and collapses by keyboard") {
        val root = AgentId(1)
        val child = AgentId(2)
        val row = SubagentSidebarRow(child, "Work #2", "/repo", null, false, true)
        val initial = SubagentsSidebarState.Ready(root, null, listOf(SubagentSidebarGroup(SubagentGroupKind.Running, listOf(row))))
        val destinations = mutableListOf<AgentId>()
        var collapsed by mutableStateOf(false)
        val vm = object : SubagentsSidebarViewModel {
            override val state = MutableStateFlow<SubagentsSidebarState>(initial)
            override fun setVisible(visible: Boolean) = Unit
            override fun retry() = error("Unexpected retry")
            override suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean {
                assertEquals(from, state.value)
                destinations += target
                state.value = if (target == child) {
                    SubagentsSidebarState.Ready(child, row.copy(agentId = root, title = "Main"), emptyList())
                } else initial
                return true
            }
        }
        runMosaicTest {
            val screen = setContentAndSnapshot {
                if (collapsed) Text("Panel closed")
                else MosaicSubagentsSidebar(vm, 30, 10, { collapsed = true }, { throw it })
            }
            assertTrue(screen.contains("Running (1)"), screen)
            assertTrue(screen.contains("Completed"), screen)
            assertTrue(screen.contains("/repo"), screen)
            val childRow = screen.lineSequence().indexOfFirst { "Work #2" in it }
            assertTrue(childRow >= 0)
            sendMouseEvent(MouseEvent(2, childRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(2, childRow, MouseEvent.Type.Release))
            val childScreen = awaitSubagentsSnapshot("← Main")
            assertTrue(childScreen.contains("No subagents yet"), childScreen)
            withTimeoutOrNull(50) { awaitSnapshot() }
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitSubagentsSnapshot("Work #2")
            assertEquals(listOf(child, root), destinations)
            withTimeoutOrNull(50) { awaitSnapshot() }
            sendKeyEvent(KeyboardEvent(codepoint = 27))
            awaitSubagentsSnapshot("Panel closed")
        }
    }

    test("keyboard ArrowDown and ArrowUp move monotonically across rows without jumping backwards") {
        val root = AgentId(1)
        val rows = listOf(
            SubagentSidebarRow(AgentId(2), "Work #2", "/repo", null, false, false),
            SubagentSidebarRow(AgentId(3), "Work #3", "/repo", null, false, false),
            SubagentSidebarRow(AgentId(4), "Work #4", "/repo", null, false, false),
        )
        val initial = SubagentsSidebarState.Ready(
            root, null, listOf(SubagentSidebarGroup(SubagentGroupKind.Running, rows)),
        )
        var activated by mutableStateOf<List<AgentId>>(emptyList())
        val vm = object : SubagentsSidebarViewModel {
            override val state = MutableStateFlow<SubagentsSidebarState>(initial)
            override fun setVisible(visible: Boolean) = Unit
            override fun retry() = error("Unexpected retry")
            override suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean {
                activated = activated + target
                return false
            }
        }
        val ansiSnapshots = SnapshotStrategy { mosaic ->
            mosaic.draw().render(AnsiLevel.TRUECOLOR, supportsKittyUnderlines = false)
        }
        fun focusedRow(label: String) = Regex("\u001B\\[(?:[0-9]+;)*7(?:;[0-9]+)*m${Regex.escape(label)}")
        runMosaicTest(snapshotStrategy = ansiSnapshots) {
            val screen = setContentAndSnapshot {
                com.jakewharton.mosaic.ui.Column {
                    MosaicSubagentsSidebar(vm, 30, 12, {}, { throw it })
                    Text("activated=${activated.map(AgentId::value).joinToString(",")}")
                }
            }
            assertTrue("Work #2" in screen && "Work #3" in screen && "Work #4" in screen, screen)
            suspend fun awaitScreen(stage: String, match: (String) -> Boolean): String = withTimeout(2_000) {
                var current = draw().render(AnsiLevel.TRUECOLOR, false)
                while (!match(current)) {
                    current = try {
                        awaitSnapshot()
                    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                        throw AssertionError("Timed out at $stage. Screen:\n$current", e)
                    }
                }
                current
            }
            awaitScreen("initial [—]") { focusedRow("[—]").containsMatchIn(it) }
            sendKeyEvent(KeyboardEvent(codepoint = 9))
            awaitScreen("Tab 1 -> Work #2") { focusedRow("Work #2").containsMatchIn(it) }
            sendKeyEvent(KeyboardEvent(codepoint = 9))
            awaitScreen("Tab 2 -> Work #3") { focusedRow("Work #3").containsMatchIn(it) }
            // Now focused on Work #3; ArrowDown must advance to Work #4 (never jump back to Work #2).
            sendKeyEvent(KeyboardEvent(KeyboardEvent.Down))
            awaitScreen("Down -> Work #4") { focusedRow("Work #4").containsMatchIn(it) }
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitScreen("Enter on Work #4") { "activated=4" in it }
            assertEquals(listOf(AgentId(4)), activated)

            sendKeyEvent(KeyboardEvent(KeyboardEvent.Up))
            awaitScreen("Up -> Work #3") { focusedRow("Work #3").containsMatchIn(it) }
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitScreen("Enter on Work #3") { "activated=4,3" in it }
            assertEquals(listOf(AgentId(4), AgentId(3)), activated)
        }
    }
}

private suspend fun TestMosaic<String>.awaitSubagentsSnapshot(text: String): String = withTimeout(1_000) {
    var screen = awaitSnapshot()
    while (text !in screen) screen = awaitSnapshot()
    screen
}
