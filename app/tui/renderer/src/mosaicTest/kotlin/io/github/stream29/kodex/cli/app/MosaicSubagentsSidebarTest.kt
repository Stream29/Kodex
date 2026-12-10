package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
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
}

private suspend fun TestMosaic<String>.awaitSubagentsSnapshot(text: String): String = withTimeout(1_000) {
    var screen = awaitSnapshot()
    while (text !in screen) screen = awaitSnapshot()
    screen
}
