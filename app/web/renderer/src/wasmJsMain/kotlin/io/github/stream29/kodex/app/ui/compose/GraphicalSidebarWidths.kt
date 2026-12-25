package io.github.stream29.kodex.app.ui.compose

import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarWidthRequests
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import kotlin.math.roundToInt

internal data class DockedSidebarSpace(
    val budgetBeforeGutters: Int,
    val gutter: Int,
    val minimum: Int,
    val columnPixels: Float,
    val leftDocked: Boolean,
    val rightDocked: Boolean,
) {
    val available = budgetBeforeGutters - (if (leftDocked) gutter else 0) - (if (rightDocked) gutter else 0)
}

/** Pixel allocation only; the application owner retains both unclamped column requests. */
internal data class DockedSidebarLayout(
    val space: DockedSidebarSpace,
    val requests: SidebarWidthRequests,
    val left: Int,
    val right: Int,
) {
    fun maximum(side: ToolWindowSide): Int = space.available - if (side == ToolWindowSide.Left) right else left
}

internal fun allocateDockedSidebars(
    space: DockedSidebarSpace,
    requests: SidebarWidthRequests,
    previous: DockedSidebarLayout?,
): DockedSidebarLayout {
    if (!space.leftDocked && !space.rightDocked) return DockedSidebarLayout(space, requests, 0, 0)
    val wantLeft = (requests.left * space.columnPixels).roundToInt()
    val wantRight = (requests.right * space.columnPixels).roundToInt()
    fun fit(wanted: Int, reserved: Int = 0) = wanted.coerceIn(space.minimum, space.available - reserved)
    if (!space.rightDocked) return DockedSidebarLayout(space, requests, fit(wantLeft), 0)
    if (!space.leftDocked) return DockedSidebarLayout(space, requests, 0, fit(wantRight))
    if (previous?.space == space) {
        if (previous.requests == requests) return previous
        // A one-sided edit (including drag release) uses only the unused space. Do not fill
        // newly freed space with the other side's previously clipped request.
        if (previous.requests.right == requests.right) {
            return DockedSidebarLayout(space, requests, fit(wantLeft, previous.right), previous.right)
        }
        if (previous.requests.left == requests.left) {
            return DockedSidebarLayout(space, requests, previous.left, fit(wantRight, previous.left))
        }
    }
    if (previous != null && previous.space == space.copy(
            leftDocked = previous.space.leftDocked, rightDocked = previous.space.rightDocked,
        )
    ) {
        if (previous.left > 0 && previous.right == 0) {
            val left = fit(previous.left, space.minimum)
            return DockedSidebarLayout(space, requests, left, fit(wantRight, left))
        }
        if (previous.right > 0 && previous.left == 0) {
            val right = fit(previous.right, space.minimum)
            return DockedSidebarLayout(space, requests, fit(wantLeft, right), right)
        }
    }
    // Initial layout (or viewport/density change): reserve both minima, then favor Left.
    val left = fit(wantLeft, space.minimum)
    return DockedSidebarLayout(space, requests, left, fit(wantRight, left))
}
