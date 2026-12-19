package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.compose.CatalogMenuPosition
import io.github.stream29.kodex.app.ui.compose.PointerPopupPosition
import io.github.stream29.kodex.app.ui.compose.RowEdgePopupPosition
import kotlin.test.assertEquals

val sidebarHoverPopupPositionTest by testSuite {
    val popup = IntSize(160, 120)

    test("positions absolutely on the center-facing side, aligned to row top") {
        val row = Rect(200f, 40f, 330f, 72f)
        assertEquals(IntOffset(334, 40), position(row, true, IntSize(700, 300), popup))
        assertEquals(IntOffset(36, 40), position(row, false, IntSize(700, 300), popup))
    }

    test("flips horizontally and clamps against the viewport bottom") {
        val narrow = IntSize(420, 200)
        assertEquals(IntOffset(36, 80), position(Rect(200f, 180f, 330f, 212f), true, narrow, popup))
        assertEquals(IntOffset(154, 80), position(Rect(10f, 180f, 150f, 212f), false, narrow, popup))
    }

    test("reflows wide content if neither side fits and clamps to nonnegative coordinates") {
        val row = Rect(55f, -8f, 145f, 24f)
        val window = IntSize(230, 80)
        val maximum = RowEdgePopupPosition(row, preferAfter = false, gap = 4).maximumWidth(window.width)
        assertEquals(81, maximum)
        assertEquals(IntOffset(149, 0), position(row, false, window, IntSize(maximum, popup.height)))
        assertEquals(IntOffset.Zero, position(row, true, IntSize(100, 80), popup))
    }

    test("aligns hover popups across desktop 26px and relaxed 32px row bounds including scrolled rows") {
        val desktopRow = Rect(200f, 40f, 330f, 66f)
        assertEquals(IntOffset(334, 40), position(desktopRow, true, IntSize(700, 300), popup))
        assertEquals(IntOffset(36, 40), position(desktopRow, false, IntSize(700, 300), popup))
        assertEquals(IntOffset(36, 80), position(Rect(200f, 174f, 330f, 200f), true, IntSize(420, 200), popup))
        val scrolledDesktopRow = Rect(55f, -10f, 145f, 16f)
        val narrowWindow = IntSize(230, 80)
        val maximum = RowEdgePopupPosition(scrolledDesktopRow, preferAfter = false, gap = 4).maximumWidth(narrowWindow.width)
        assertEquals(81, maximum)
        assertEquals(IntOffset(149, 0), position(scrolledDesktopRow, false, narrowWindow, IntSize(maximum, popup.height)))
    }

    test("anchors pointer and keyboard menus to desktop 26px and relaxed 32px row heights") {
        val desktopRow = Rect(200f, 40f, 330f, 66f)
        val relaxedRow = Rect(200f, 40f, 330f, 72f)
        assertEquals(IntOffset(204, 69), pointerPosition(desktopRow, true, null, IntSize(700, 300), popup))
        assertEquals(IntOffset(36, 69), pointerPosition(desktopRow, false, null, IntSize(700, 300), popup))
        assertEquals(IntOffset(204, 75), pointerPosition(relaxedRow, true, null, IntSize(700, 300), popup))
        assertEquals(IntOffset(244, 57), pointerPosition(desktopRow, true, Offset(40f, 13f), IntSize(700, 300), popup))

        // At viewport height 260, a 26px row at y=111 still fits a 120px menu below while a 32px row flips above.
        val edgeWindow = IntSize(700, 260)
        assertEquals(IntOffset(204, 140), pointerPosition(Rect(200f, 111f, 330f, 137f), true, null, edgeWindow, popup))
        assertEquals(IntOffset(204, 18), pointerPosition(Rect(200f, 111f, 330f, 143f), true, null, edgeWindow, popup))
        assertEquals(IntOffset(204, 13), pointerPosition(Rect(200f, 112f, 330f, 138f), true, null, edgeWindow, popup))
    }

    test("anchors catalog menus to desktop 26px, relaxed 32px, and two-line task row bounds") {
        val menu = IntSize(180, 120)
        val window = IntSize(500, 260)
        assertEquals(IntOffset(12, 140), catalogPosition(Rect(12f, 114f, 240f, 140f), null, window, menu))
        assertEquals(IntOffset(12, 0), catalogPosition(Rect(12f, 114f, 240f, 146f), null, window, menu))
        assertEquals(IntOffset(12, 10), catalogPosition(Rect(12f, 130f, 240f, 168f), null, window, menu))
        assertEquals(IntOffset(42, 53), catalogPosition(Rect(12f, 40f, 240f, 66f), Offset(30f, 13f), window, menu))
    }
}

private fun position(row: Rect, preferAfter: Boolean, window: IntSize, popup: IntSize): IntOffset =
    RowEdgePopupPosition(row, preferAfter, gap = 4).calculatePosition(IntRect.Zero, window, LayoutDirection.Rtl, popup)

private fun pointerPosition(row: Rect, preferAfter: Boolean, point: Offset?, window: IntSize, popup: IntSize): IntOffset =
    PointerPopupPosition(row, preferAfter, point).calculatePosition(IntRect.Zero, window, LayoutDirection.Ltr, popup)

private fun catalogPosition(row: Rect, point: Offset?, window: IntSize, popup: IntSize): IntOffset =
    CatalogMenuPosition(row, point).calculatePosition(IntRect.Zero, window, LayoutDirection.Ltr, popup)
