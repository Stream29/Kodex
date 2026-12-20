package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.SidebarLocalSeed
import io.github.stream29.kodex.app.application.contract.SidebarWidthRequests
import io.github.stream29.kodex.cli.settings.MinimumSidebarWidthColumns
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent

@OptIn(ExperimentalCoroutinesApi::class)
val sidebarSettingsViewModelTest by testSuite {
    test("TUI default starts collapsed and captures viewport quarter width once") {
        val vm = createLocalSidebarSettingsViewModel(testScope.backgroundScope)
        assertNull(vm.state.value.activeLeft)
        assertNull(vm.state.value.activeRight)
        assertFailsWith<IllegalArgumentException> { vm.initializeViewport(-1) }

        vm.initializeViewport(120)
        testScope.runCurrent()
        assertEquals(30, vm.state.value.leftWidth)
        assertEquals(30, vm.state.value.rightWidth)
        assertEquals(SidebarWidthRequests(30.0, 30.0), vm.requestedWidths.value)

        // Later viewport changes must not reset widths.
        vm.initializeViewport(200)
        testScope.runCurrent()
        assertEquals(30, vm.state.value.leftWidth)
        assertEquals(30, vm.state.value.rightWidth)
    }

    test("initial local seed sets panels and widths and prevents initializeViewport from overwriting them") {
        val seed = SidebarLocalSeed(
            activeLeft = ToolWindowId.Sessions,
            activeRight = ToolWindowId.HistoryIndex,
            leftColumns = 34.5,
            rightColumns = 42.0,
        )
        assertTrue(seed.hasBothWidths)
        val vm = createLocalSidebarSettingsViewModel(testScope.backgroundScope, initialSeed = seed)
        assertEquals(ToolWindowId.Sessions, vm.state.value.activeLeft)
        assertEquals(ToolWindowId.HistoryIndex, vm.state.value.activeRight)
        assertEquals(35, vm.state.value.leftWidth)
        assertEquals(42, vm.state.value.rightWidth)
        assertEquals(SidebarWidthRequests(34.5, 42.0), vm.requestedWidths.value)

        vm.initializeViewport(120)
        testScope.runCurrent()
        assertEquals(SidebarWidthRequests(34.5, 42.0), vm.requestedWidths.value)
        assertEquals(35, vm.state.value.leftWidth)
        assertEquals(42, vm.state.value.rightWidth)
    }

    test("partial seed preserves provided side and lets initializeViewport fill only missing width") {
        val seed = SidebarLocalSeed(
            activeLeft = ToolWindowId.Files,
            activeRight = null,
            leftColumns = 36.0,
            rightColumns = null,
        )
        assertFalse(seed.hasBothWidths)
        val vm = createLocalSidebarSettingsViewModel(testScope.backgroundScope, initialSeed = seed)
        vm.initializeViewport(120)
        testScope.runCurrent()
        assertEquals(ToolWindowId.Files, vm.state.value.activeLeft)
        assertNull(vm.state.value.activeRight)
        assertEquals(SidebarWidthRequests(36.0, 30.0), vm.requestedWidths.value)
    }

    test("restoreLocalState before initializeViewport prevents columns/4 overwrite") {
        val vm = createLocalSidebarSettingsViewModel(testScope.backgroundScope)
        vm.restoreLocalState(
            SidebarLocalSeed(
                activeLeft = ToolWindowId.Tasks,
                activeRight = ToolWindowId.Preview,
                leftColumns = 24.0,
                rightColumns = 48.0,
            ),
        )
        vm.initializeViewport(120)
        testScope.runCurrent()
        assertEquals(ToolWindowId.Tasks, vm.state.value.activeLeft)
        assertEquals(ToolWindowId.Preview, vm.state.value.activeRight)
        assertEquals(SidebarWidthRequests(24.0, 48.0), vm.requestedWidths.value)
        assertEquals(24, vm.state.value.leftWidth)
        assertEquals(48, vm.state.value.rightWidth)
    }

    test("restoreLocalState with onlyIfUntouched overrides auto viewport widths but respects user edits") {
        val vm = createLocalSidebarSettingsViewModel(testScope.backgroundScope)
        vm.initializeViewport(120)
        testScope.runCurrent()
        assertEquals(SidebarWidthRequests(30.0, 30.0), vm.requestedWidths.value)

        // User has not interacted yet, so async local restore still replaces auto columns/4.
        vm.restoreLocalState(
            SidebarLocalSeed(
                activeLeft = ToolWindowId.Sessions,
                activeRight = ToolWindowId.Subagents,
                leftColumns = 26.0,
                rightColumns = 40.0,
            ),
            onlyIfUntouched = true,
        )
        testScope.runCurrent()
        assertEquals(ToolWindowId.Sessions, vm.state.value.activeLeft)
        assertEquals(ToolWindowId.Subagents, vm.state.value.activeRight)
        assertEquals(SidebarWidthRequests(26.0, 40.0), vm.requestedWidths.value)

        // Once user toggles and resizes manually, late onlyIfUntouched restore does not clobber.
        vm.toggle(ToolWindowId.Files)
        vm.resizeRequestedWidth(ToolWindowSide.Left, 50.0)
        testScope.runCurrent()
        vm.restoreLocalState(
            SidebarLocalSeed(
                activeLeft = ToolWindowId.Tasks,
                activeRight = null,
                leftColumns = 18.0,
                rightColumns = 18.0,
            ),
            onlyIfUntouched = true,
        )
        testScope.runCurrent()
        assertEquals(ToolWindowId.Files, vm.state.value.activeLeft)
        assertEquals(ToolWindowId.Subagents, vm.state.value.activeRight)
        assertEquals(SidebarWidthRequests(50.0, 40.0), vm.requestedWidths.value)
    }

    test("seed validation and minimum width clamping enforce side and non-negative constraints") {
        assertFailsWith<IllegalArgumentException> {
            SidebarLocalSeed(activeLeft = ToolWindowId.HistoryIndex)
        }
        assertFailsWith<IllegalArgumentException> {
            SidebarLocalSeed(activeRight = ToolWindowId.Sessions)
        }
        assertFailsWith<IllegalArgumentException> {
            SidebarLocalSeed(leftColumns = -1.0)
        }
        assertFailsWith<IllegalArgumentException> {
            SidebarLocalSeed(rightColumns = Double.NaN)
        }

        val vm = createLocalSidebarSettingsViewModel(
            testScope.backgroundScope,
            initialSeed = SidebarLocalSeed(leftColumns = 1.0, rightColumns = 2.0),
        )
        assertEquals(
            SidebarWidthRequests(
                MinimumSidebarWidthColumns.toDouble(),
                MinimumSidebarWidthColumns.toDouble(),
            ),
            vm.requestedWidths.value,
        )
        vm.select(ToolWindowId.Schedules)
        vm.collapse(ToolWindowSide.Left)
        vm.resizeLeft(22)
        vm.resizeRight(2)
        testScope.runCurrent()
        assertNull(vm.state.value.activeLeft)
        assertEquals(22, vm.state.value.leftWidth)
        assertEquals(MinimumSidebarWidthColumns, vm.state.value.rightWidth)
    }

    test("localPersistenceState stays null for initializeViewport and restoreLocalState, emitting only on explicit user edits") {
        val vm = createLocalSidebarSettingsViewModel(testScope.backgroundScope)
        assertNull(vm.localPersistenceState.value)

        vm.initializeViewport(120)
        testScope.runCurrent()
        assertNull(vm.localPersistenceState.value)

        vm.restoreLocalState(
            SidebarLocalSeed(
                activeLeft = ToolWindowId.Sessions,
                activeRight = null,
                leftColumns = 34.5,
                rightColumns = null,
            ),
            onlyIfUntouched = true,
        )
        testScope.runCurrent()
        assertNull(vm.localPersistenceState.value)

        // Toggling right panel emits restored left width while keeping untouched right width null.
        vm.toggle(ToolWindowId.Preview)
        testScope.runCurrent()
        assertEquals(
            SidebarLocalSeed(
                activeLeft = ToolWindowId.Sessions,
                activeRight = ToolWindowId.Preview,
                leftColumns = 34.5,
                rightColumns = null,
            ),
            vm.localPersistenceState.value,
        )

        // Explicit drag-end width commit records logical requested width on that side.
        vm.resizeRequestedWidth(ToolWindowSide.Right, 41.25)
        testScope.runCurrent()
        assertEquals(
            SidebarLocalSeed(
                activeLeft = ToolWindowId.Sessions,
                activeRight = ToolWindowId.Preview,
                leftColumns = 34.5,
                rightColumns = 41.25,
            ),
            vm.localPersistenceState.value,
        )
    }
}
