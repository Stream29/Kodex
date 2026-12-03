package io.github.stream29.kodex.app.ui.compose

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.SidebarWidthRequests
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import kotlin.test.assertEquals

val graphicalSidebarWidthsTest by testSuite {
    test("900px uses the remaining shared budget without resizing the opposite panel, on either side") {
        for (side in ToolWindowSide.entries) {
            val isLeft = side == ToolWindowSide.Left
            val space = dockedSpace(900)
            val requests = if (isLeft) SidebarWidthRequests(242.0, 220.0) else SidebarWidthRequests(220.0, 242.0)
            val layout = allocateDockedSidebars(space, requests, null)
            assertEquals(264, layout.maximum(side))
            val changed = if (isLeft) requests.copy(left = 264.0) else requests.copy(right = 264.0)
            val result = allocateDockedSidebars(space, changed, layout)
            assertEquals(if (isLeft) 264 to 220 else 220 to 264, result.left to result.right)
            assertEquals(320, 900 - 80 - 16 - result.left - result.right)
        }
    }

    test("a clipped opposite request is reserved at its actual size until geometry changes") {
        val requests = SidebarWidthRequests(543.0, 317.5)
        val wide = allocateDockedSidebars(dockedSpace(1200), requests, null)
        assertEquals(543 to 241, wide.left to wide.right)
        val narrowed = allocateDockedSidebars(wide.space, requests.copy(left = 382.0), wide)
        assertEquals(382 to 241, narrowed.left to narrowed.right, "Don't give the right side freed width mid-edit")
        assertEquals(narrowed, allocateDockedSidebars(wide.space, narrowed.requests, narrowed))
        val resized = allocateDockedSidebars(dockedSpace(1280), narrowed.requests, narrowed)
        assertEquals(382 to 318, resized.left to resized.right, "A wider viewport recovers the exact request")
        assertEquals(317.5, resized.requests.right)
    }

    test("when opening a second panel, the existing panel gets first use of space above the two minima") {
        val space = dockedSpace(1200)
        val requests = SidebarWidthRequests(420.0, 493.0)
        val solo = allocateDockedSidebars(space.copy(leftDocked = false), requests, null)
        assertEquals(0 to 493, solo.left to solo.right)
        val opened = allocateDockedSidebars(space, requests, solo)
        assertEquals(291 to 493, opened.left to opened.right)
        val closed = allocateDockedSidebars(space.copy(rightDocked = false), requests, opened)
        assertEquals(420 to 0, closed.left to closed.right, "Closing a panel releases its reservation")
        assertEquals(requests, closed.requests)
    }
}

private fun dockedSpace(viewport: Int) = DockedSidebarSpace(viewport - 80 - 320, 8, 220, 1f, true, true)
