package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.app.test.InMemorySettingsPersistence
import kotlinx.coroutines.flow.first
import kotlin.test.*

val sidebarSettingsViewModelTest by testSuite {
    test("selecting an active tool does not toggle it closed or change the opposite side") {
        applicationFixture { app, _ ->
            val vm = app.sidebarSettings
            vm.select(ToolWindowId.Files)
            vm.state.first { it.activeLeft == ToolWindowId.Files }
            vm.select(ToolWindowId.Preview)
            vm.state.first { it.activeRight == ToolWindowId.Preview }
            vm.select(ToolWindowId.Preview)

            val settings = vm.state.value
            assertEquals(ToolWindowId.Files, settings.activeLeft)
            assertEquals(ToolWindowId.Preview, settings.activeRight)
        }
    }

    test("active tools and widths remain invocation-local") {
        val persistence = InMemorySettingsPersistence()
        applicationFixture(settingsPersistence = persistence) { app, _ ->
            val before = assertNotNull(persistence.current)
            val vm = app.sidebarSettings
            assertEquals(30, vm.state.value.leftWidth)
            vm.toggle(ToolWindowId.HistoryIndex)
            vm.state.first { it.activeRight == ToolWindowId.HistoryIndex }
            vm.toggle(ToolWindowId.TerminalSessions)
            vm.state.first { it.activeRight == ToolWindowId.TerminalSessions }
            vm.toggle(ToolWindowId.Sessions)
            vm.state.first { it.activeLeft == ToolWindowId.Sessions }
            vm.toggle(ToolWindowId.Schedules)
            vm.state.first { it.activeLeft == ToolWindowId.Schedules && it.activeRight == ToolWindowId.TerminalSessions }
            assertEquals(before, persistence.current)
            vm.collapse(ToolWindowSide.Left)
            vm.resizeLeft(19)
            vm.resizeRight(17)
            val result = vm.state.first {
                it.activeLeft == null && it.activeRight == ToolWindowId.TerminalSessions &&
                    it.leftWidth == 19 && it.rightWidth == 17
            }
            vm.initializeViewport(200) // Later resizes must not reset the user's widths.
            assertEquals(result, vm.state.value)
            assertEquals(before, persistence.current)
        }
    }
}
