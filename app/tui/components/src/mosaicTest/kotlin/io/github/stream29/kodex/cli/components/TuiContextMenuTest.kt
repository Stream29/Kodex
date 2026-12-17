package io.github.stream29.kodex.cli.components

import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.ui.unit.IntOffset
import com.jakewharton.mosaic.ui.unit.IntSize
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val tuiContextMenuTest by testSuite {
    test("context menu positions use the click cell and stay inside the host") {
        val surfaceSize = IntSize(width = 30, height = 10)
        val popupContentSize = IntSize(width = 8, height = 2)

        assertEquals(
            IntOffset(x = 9, y = 4),
            calculateContextMenuPosition(
                anchorPosition = IntOffset(x = 4, y = 3),
                clickPosition = IntOffset(x = 5, y = 1),
                surfaceSize = surfaceSize,
                popupContentSize = popupContentSize,
            ),
        )
        assertEquals(
            IntOffset(x = 22, y = 8),
            calculateContextMenuPosition(
                anchorPosition = IntOffset(x = 25, y = 9),
                clickPosition = IntOffset(x = 2, y = 1),
                surfaceSize = surfaceSize,
                popupContentSize = popupContentSize,
            ),
        )
        assertEquals(
            IntOffset(x = 4, y = 3),
            calculateContextMenuPosition(
                anchorPosition = IntOffset(x = 4, y = 3),
                clickPosition = null,
                surfaceSize = surfaceSize,
                popupContentSize = popupContentSize,
            ),
        )
    }
}
