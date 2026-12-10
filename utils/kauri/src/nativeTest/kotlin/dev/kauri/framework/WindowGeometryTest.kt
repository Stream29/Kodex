package dev.kauri.framework

import kotlin.test.*

class WindowGeometryTest {
    private val primary = DisplayWorkArea(WindowPosition(0, 24), WindowSize(1440, 876))
    private val left = DisplayWorkArea(WindowPosition(-1280, 0), WindowSize(1280, 960))
    private val minimum = WindowSize(640, 480)
    private val initial = WindowPlacement(WindowSize(900, 640), WindowPosition(160, 120))

    @Test fun sizeMustBePositive() {
        for ((width, height) in listOf(0 to 1, 1 to 0, -1 to 1, 1 to -1)) {
            assertFailsWith<IllegalArgumentException> { WindowSize(width, height) }
        }
    }

    @Test fun firstLaunchPreservesPlatformPositioning() {
        val first = WindowPlacement(WindowSize(1180, 860))
        assertEquals(first, resolveWindowPlacement(first, listOf(primary, left), minimum))
        assertEquals(
            first.copy(normalSize = minimum),
            resolveWindowPlacement(WindowPlacement(WindowSize(320, 200)), listOf(primary), minimum),
        )
    }

    @Test fun normalFrameRoundTripsWithoutDrift() {
        var placement = initial.copy(normalPosition = WindowPosition(0, 24), mode = WindowDisplayMode.Maximized)
        val original = placement
        repeat(20) { placement = resolveWindowPlacement(placement, listOf(primary, left), minimum) }
        assertEquals(original, placement)
    }

    @Test fun overlappingWorkAreasStillReachAFixedPoint() {
        val a = DisplayWorkArea(WindowPosition(0, 0), WindowSize(250, 120))
        val b = DisplayWorkArea(WindowPosition(150, 0), WindowSize(200, 200))
        val overlapping = listOf(a, b)
        val saved = WindowPlacement(WindowSize(80, 100), WindowPosition(155, 0))
        val minimum = WindowSize(180, 120)
        val resolved = resolveWindowPlacement(saved, overlapping, minimum)
        // Both areas contain the saved frame; prefer the first, and fit the minimum inside it.
        assertEquals(WindowPlacement(minimum, WindowPosition(70, 0)), resolved)
        assertEquals(resolved, resolveWindowPlacement(resolved, overlapping, minimum))
    }

    @Test fun tinyDisplayCapsEvenTheMinimum() {
        val tiny = DisplayWorkArea(WindowPosition(10, 20), WindowSize(300, 220))
        assertEquals(
            WindowPlacement(tiny.size, tiny.position),
            resolveWindowPlacement(initial.copy(normalPosition = WindowPosition(15, 30)), listOf(tiny), minimum),
        )
    }

    @Test fun largestIntersectionWinsAndPreservesNegativeCoordinates() {
        val saved = initial.copy(normalPosition = WindowPosition(-800, -20))
        assertEquals(
            saved.copy(normalPosition = WindowPosition(-900, 0)),
            resolveWindowPlacement(saved, listOf(primary, left), minimum),
        )
        val entireLeft = initial.copy(normalPosition = WindowPosition(-1000, 120))
        assertEquals(entireLeft, resolveWindowPlacement(entireLeft, listOf(primary, left), minimum))
    }

    @Test fun unpluggedMonitorFallsBackCenteredInPrimaryWorkArea() {
        val saved = initial.copy(normalPosition = WindowPosition(2000, 40), mode = WindowDisplayMode.Maximized)
        val centered = saved.copy(normalPosition = WindowPosition(270, 142))
        assertEquals(centered, resolveWindowPlacement(saved, listOf(primary), minimum))
        assertEquals(centered, resolveWindowPlacement(centered, listOf(primary), minimum))
    }

    @Test fun waylandSizeIsClampedWithoutInventingPosition() {
        val saved = WindowPlacement(WindowSize(2700, 1200), mode = WindowDisplayMode.Maximized)
        assertEquals(saved.copy(normalSize = primary.size), resolveWindowPlacement(saved, listOf(primary, left), minimum))
        val changes = mutableListOf<WindowPlacement>()
        val tracker = WindowGeometryTracker(saved, changes::add)
        tracker.mapped()
        tracker.observeState(WindowGeometryState())
        tracker.observeNormalBounds(WindowSize(1000, 700), null, 0)
        tracker.tick(250)
        assertNull(changes.last().normalPosition)
    }

    @Test fun noDisplaysPreservesModeAndMinimumButNotPosition() {
        val saved = initial.copy(normalSize = WindowSize(500, 900), mode = WindowDisplayMode.Maximized)
        assertEquals(
            saved.copy(normalSize = WindowSize(640, 900), normalPosition = null),
            resolveWindowPlacement(saved, emptyList(), minimum),
        )
    }

    @Test fun macYFlipIsAnInvolutionForFramesAboveAndBelowPrimary() {
        val yBases = listOf(-900.0, 0.0, 100.5, 1100.0)
        val expected = listOf(1520.0, 620.0, 519.5, -480.0)
        for ((y, desktopY) in yBases.zip(expected)) {
            assertEquals(desktopY, flipMacWindowY(1000.0, y, 380.0))
            assertEquals(y, flipMacWindowY(1000.0, desktopY, 380.0))
        }
    }

    @Test fun windowsWorkspaceRoundTripsWithTopAndLeftTaskbars() {
        val workspace = WindowPosition(-1280, 50)
        for (offset in listOf(WindowPosition(0, 44), WindowPosition(48, 0), WindowPosition(0, 0))) {
            val screen = windowsWorkspaceToScreen(workspace, offset)
            assertEquals(WindowPosition(workspace.x + offset.x, workspace.y + offset.y), screen)
            assertEquals(workspace, windowsScreenToWorkspace(screen, offset))
        }
    }

    @Test fun initializingEventsAreDiscarded() {
        val events = mutableListOf<WindowPlacement>()
        val tracker = WindowGeometryTracker(initial, events::add)
        assertFalse(tracker.canRecordNormalBounds)
        tracker.observeState(WindowGeometryState(maximized = true))
        tracker.observeNormalBounds(primary.size, primary.position, 0)
        tracker.tick(250)
        tracker.mapped()
        assertTrue(tracker.canRecordNormalBounds)
        tracker.tick(500)
        tracker.close()
        assertTrue(events.isEmpty())
    }

    @Test fun maximizingPreservesNormalFrameAndTransientModesDoNotReplaceTheLastMode() {
        val events = mutableListOf<WindowPlacement>()
        val tracker = WindowGeometryTracker(initial, events::add)
        tracker.mapped()
        tracker.observeState(WindowGeometryState(maximized = true))
        assertFalse(tracker.canRecordNormalBounds)
        tracker.observeNormalBounds(primary.size, primary.position, 0)
        for (state in listOf(
            WindowGeometryState(minimized = true),
            WindowGeometryState(fullscreen = true),
            WindowGeometryState(fullscreenTransitioning = true),
            WindowGeometryState(tiled = true),
        )) {
            tracker.observeState(state)
            assertFalse(tracker.canRecordNormalBounds)
            tracker.observeNormalBounds(primary.size, primary.position, 0)
            tracker.tick(250)
        }
        val maximized = initial.copy(mode = WindowDisplayMode.Maximized)
        assertEquals(listOf(maximized), events)
        tracker.observeState(WindowGeometryState())
        tracker.close()
        assertEquals(listOf(maximized, initial), events)
    }

    @Test fun lateWindowStateInvalidatesEarlyConfigureEvenAfterReturningToNormal() {
        for (state in listOf(
            WindowGeometryState(maximized = true),
            WindowGeometryState(minimized = true),
            WindowGeometryState(fullscreen = true),
            WindowGeometryState(fullscreenTransitioning = true),
            WindowGeometryState(tiled = true),
        )) {
            val events = mutableListOf<WindowPlacement>()
            val tracker = WindowGeometryTracker(initial, events::add)
            tracker.mapped()
            tracker.observeNormalBounds(primary.size, primary.position, 0)
            tracker.tick(249)
            tracker.observeState(state)
            tracker.observeState(WindowGeometryState())
            tracker.tick(250)
            tracker.close()
            assertEquals(
                if (state.maximized) listOf(initial.copy(mode = WindowDisplayMode.Maximized), initial) else emptyList(),
                events,
            )
        }
    }

    @Test fun debounceCommitsTheLatestStableBoundsOnlyOnceAndCloseFlushes() {
        val events = mutableListOf<WindowPlacement>()
        val tracker = WindowGeometryTracker(initial, events::add)
        val moved = initial.copy(normalPosition = WindowPosition(180, 140))
        tracker.mapped()
        tracker.observeNormalBounds(primary.size, primary.position, 10)
        tracker.observeNormalBounds(moved.normalSize, moved.normalPosition, 170)
        tracker.observeNormalBounds(moved.normalSize, moved.normalPosition, 400)
        tracker.tick(419)
        assertTrue(events.isEmpty())
        tracker.tick(420)
        tracker.tick(500)
        assertEquals(listOf(moved), events)

        val resized = moved.copy(normalSize = WindowSize(1100, 760))
        tracker.observeNormalBounds(resized.normalSize, resized.normalPosition, 510)
        tracker.close()
        tracker.close()
        tracker.observeState(WindowGeometryState(maximized = true))
        tracker.observeNormalBounds(initial.normalSize, initial.normalPosition, 550)
        tracker.tick(1000)
        assertEquals(listOf(moved, resized), events)
    }

    @Test fun closingBeforeMappingNeverEmitsAndCannotBeReopened() {
        val events = mutableListOf<WindowPlacement>()
        val tracker = WindowGeometryTracker(initial, events::add)
        tracker.observeNormalBounds(primary.size, primary.position, 0)
        tracker.close()
        tracker.mapped()
        assertFalse(tracker.canRecordNormalBounds)
        tracker.observeState(WindowGeometryState(maximized = true))
        tracker.tick(250)
        assertTrue(events.isEmpty())
    }

    @Test fun callbackFailuresDoNotEscapeOrCauseDuplicateDelivery() {
        val events = mutableListOf<WindowPlacement>()
        val tracker = WindowGeometryTracker(initial) {
            events.add(it)
            error("consumer unavailable")
        }
        tracker.mapped()
        tracker.observeNormalBounds(primary.size, primary.position, 0)
        tracker.tick(250)
        tracker.tick(500)
        tracker.observeNormalBounds(initial.normalSize, initial.normalPosition, 501)
        tracker.close()
        assertEquals(listOf(WindowPlacement(primary.size, primary.position), initial), events)
    }
}
