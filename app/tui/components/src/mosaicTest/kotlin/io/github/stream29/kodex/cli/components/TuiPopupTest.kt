package io.github.stream29.kodex.cli.components

import com.jakewharton.mosaic.ui.unit.IntOffset
import com.jakewharton.mosaic.ui.unit.IntSize
import com.jakewharton.mosaic.terminal.MouseEvent
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val tuiPopupTest by testSuite {
    test("only a press supersedes a pending return and nested interactive overlays count independently") {
        val host = TuiPopupHostState()
        host.pointer(MouseEvent.Type.Press)
        val pressed = host.interactionGeneration
        assertEquals(1L, pressed)
        host.pointer(MouseEvent.Type.Motion)
        host.pointer(MouseEvent.Type.Drag)
        host.pointer(MouseEvent.Type.Release)
        assertEquals(pressed, host.interactionGeneration)
        host.enterOverlay()
        host.enterOverlay()
        assertEquals(2, host.activeInteractiveOverlays)
        host.leaveOverlay()
        assertEquals(1, host.activeInteractiveOverlays)
        host.leaveOverlay()
        assertEquals(0, host.activeInteractiveOverlays)
        assertEquals(pressed + 2, host.interactionGeneration)
    }

    test("above-start positioning prefers the space above its anchor") {
        val positionProvider = TuiPopupPositionProvider.AboveStart

        assertEquals(
            IntSize(80, 22),
            positionProvider.calculateMaximumSize(
                anchorBounds = TuiPopupAnchorBounds(IntOffset(11, 22), IntSize(20, 1)),
                surfaceSize = IntSize(80, 24),
            ),
        )
        assertEquals(
            IntOffset(11, 15),
            positionProvider.calculatePosition(
                anchorBounds = TuiPopupAnchorBounds(IntOffset(11, 22), IntSize(20, 1)),
                surfaceSize = IntSize(80, 24),
                popupContentSize = IntSize(10, 7),
            ),
        )
        assertEquals(
            IntOffset(11, 1),
            positionProvider.calculatePosition(
                anchorBounds = TuiPopupAnchorBounds(IntOffset(11, 0), IntSize(20, 1)),
                surfaceSize = IntSize(80, 24),
                popupContentSize = IntSize(10, 7),
            ),
        )
        assertEquals(
            IntSize(80, 23),
            positionProvider.calculateMaximumSize(
                anchorBounds = TuiPopupAnchorBounds(IntOffset(11, 0), IntSize(20, 1)),
                surfaceSize = IntSize(80, 24),
            ),
        )
        assertEquals(
            IntOffset(14, 4),
            positionProvider.calculatePosition(
                anchorBounds = TuiPopupAnchorBounds(IntOffset(22, 7), IntSize(2, 1)),
                surfaceSize = IntSize(24, 8),
                popupContentSize = IntSize(10, 3),
            ),
        )
    }

    test("end-top positioning prefers the end side and falls back to the start side") {
        val positionProvider = EndTopPopupPositionProvider

        assertEquals(
            IntSize(62, 24),
            positionProvider.calculateMaximumSize(
                anchorBounds = TuiPopupAnchorBounds(IntOffset(12, 9), IntSize(6, 1)),
                surfaceSize = IntSize(80, 24),
            ),
        )
        assertEquals(
            IntOffset(18, 9),
            positionProvider.calculatePosition(
                anchorBounds = TuiPopupAnchorBounds(IntOffset(12, 9), IntSize(6, 1)),
                surfaceSize = IntSize(80, 24),
                popupContentSize = IntSize(10, 7),
            ),
        )
        assertEquals(
            IntOffset(12, 5),
            positionProvider.calculatePosition(
                anchorBounds = TuiPopupAnchorBounds(IntOffset(22, 7), IntSize(2, 1)),
                surfaceSize = IntSize(24, 8),
                popupContentSize = IntSize(10, 3),
            ),
        )
        assertEquals(
            IntSize(22, 8),
            positionProvider.calculateMaximumSize(
                anchorBounds = TuiPopupAnchorBounds(IntOffset(22, 7), IntSize(2, 1)),
                surfaceSize = IntSize(24, 8),
            ),
        )
    }

    test("position providers clamp stale anchor bounds after a surface resize") {
        val staleAnchor = TuiPopupAnchorBounds(IntOffset(15, 7), IntSize(2, 1))

        assertEquals(
            IntOffset(6, 0),
            TuiPopupPositionProvider.AboveStart.calculatePosition(
                anchorBounds = staleAnchor,
                surfaceSize = IntSize(10, 4),
                popupContentSize = IntSize(4, 4),
            ),
        )
        assertEquals(
            IntOffset(6, 0),
            EndTopPopupPositionProvider.calculatePosition(
                anchorBounds = staleAnchor,
                surfaceSize = IntSize(10, 4),
                popupContentSize = IntSize(4, 4),
            ),
        )
    }
}
