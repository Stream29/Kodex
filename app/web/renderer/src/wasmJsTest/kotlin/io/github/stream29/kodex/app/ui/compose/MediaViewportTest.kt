package io.github.stream29.kodex.app.ui.compose

import de.infix.testBalloon.framework.core.testSuite
import kotlin.math.abs
import kotlin.math.exp
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun assertClose(expected: Double, actual: Double, eps: Double = 1e-9, message: String? = null) {
    assertTrue(
        abs(expected - actual) <= eps,
        "${message ?: "Value mismatch"}: expected=$expected actual=$actual diff=${abs(expected - actual)}",
    )
}

val mediaViewportTest by testSuite {
    test("fit, 100% center anchor, and width resize follow exact Double equations") {
        val controller = MediaViewportController(contentWidth = 800.0, contentHeight = 600.0)
        assertFalse(controller.usable)
        assertNull(controller.currentTransform())

        controller.onViewportChanged(400.0, 400.0)
        assertTrue(controller.usable)
        assertEquals(MediaViewportState.Fit, controller.state)
        val fit = assertNotNull(controller.currentTransform())
        assertClose(0.5, fit.scale, message = "fit scale")
        assertClose(0.0, fit.tx, message = "fit tx")
        assertClose(50.0, fit.ty, message = "fit ty")

        assertTrue(controller.actualSize())
        val actual = assertIs<MediaViewportState.Free>(controller.state)
        assertClose(1.0, actual.scale, message = "100% scale")
        assertClose(-200.0, actual.tx, message = "100% tx")
        assertClose(-100.0, actual.ty, message = "100% ty")

        controller.onViewportChanged(500.0, 400.0)
        val resized = assertIs<MediaViewportState.Free>(controller.state)
        assertClose(1.0, resized.scale, message = "resized scale")
        assertClose(-150.0, resized.tx, message = "resized tx")
        assertClose(-100.0, resized.ty, message = "resized ty")

        assertTrue(controller.fit())
        assertEquals(MediaViewportState.Fit, controller.state)
        val refit = assertNotNull(controller.currentTransform())
        assertClose(500.0 / 800.0, refit.scale, message = "refit scale")
        assertClose(0.0, refit.tx, message = "refit tx")
        assertClose((400.0 - 600.0 * (500.0 / 800.0)) / 2.0, refit.ty, message = "refit ty")
    }

    test("extreme Fit bypasses Free clamp while Free clamps within [min(0.05, s), max(32.0, s)]") {
        // Tiny image: Fit scale = 40.0 > MaxScale (32.0)
        val tiny = MediaViewportController(10.0, 10.0)
        tiny.onViewportChanged(400.0, 400.0)
        val tinyFit = assertNotNull(tiny.currentTransform())
        assertClose(40.0, tinyFit.scale)

        // Panning from extreme Fit preserves scale 40.0 without snapping down to 32.0.
        assertTrue(tiny.applyTransform(40.0, 200.0, 200.0, 220.0, 210.0))
        assertClose(40.0, assertNotNull(tiny.currentTransform()).scale)

        // Zooming below 32 then zooming in clamps at 32.0.
        assertTrue(tiny.actualSize())
        assertClose(1.0, assertNotNull(tiny.currentTransform()).scale)
        assertTrue(tiny.applyTransform(100.0, 200.0, 200.0))
        assertClose(MediaViewportConstants.MaxScale, assertNotNull(tiny.currentTransform()).scale)

        // Giant image: Fit scale = 0.04 < MinScale (0.05)
        val giant = MediaViewportController(10_000.0, 100.0)
        giant.onViewportChanged(400.0, 400.0)
        assertClose(0.04, assertNotNull(giant.currentTransform()).scale)
        assertTrue(giant.applyTransform(0.04, 100.0, 100.0, 110.0, 100.0))
        assertClose(0.04, assertNotNull(giant.currentTransform()).scale)

        // Once above 0.05, zooming out clamps at 0.05.
        assertTrue(giant.applyTransform(0.2, 200.0, 200.0))
        assertTrue(giant.applyTransform(0.001, 200.0, 200.0))
        assertClose(MediaViewportConstants.MinScale, assertNotNull(giant.currentTransform()).scale)
    }

    test("anchor inverse mapping invariant holds across zoomIn, zoomOut, wheel modes, and DPR changes") {
        val controller = MediaViewportController(800.0, 600.0)
        controller.onViewportChanged(400.0, 400.0)

        // Arbitrary off-center anchor zoom + pan
        val ax = 123.5
        val ay = 277.25
        val bx = 180.0
        val by = 240.5
        val before = assertNotNull(controller.currentTransform())
        val contentPoint = before.viewportToContent(ax, ay)
        assertTrue(controller.applyTransform(2.75, ax, ay, bx, by))
        val after = assertNotNull(controller.currentTransform())
        val mapped = after.contentToViewport(contentPoint.x, contentPoint.y)
        assertClose(bx, mapped.x, eps = 1e-8)
        assertClose(by, mapped.y, eps = 1e-8)

        // zoomIn and zoomOut preserve viewport center (not re-centering the image)
        val centerBefore = after.viewportToContent(200.0, 200.0)
        assertTrue(controller.zoomIn())
        val zoomedIn = assertNotNull(controller.currentTransform())
        assertClose(2.75 * 1.25, zoomedIn.scale)
        val centerAfterIn = zoomedIn.contentToViewport(centerBefore.x, centerBefore.y)
        assertClose(200.0, centerAfterIn.x, eps = 1e-8)
        assertClose(200.0, centerAfterIn.y, eps = 1e-8)

        assertTrue(controller.zoomOut())
        val zoomedOut = assertNotNull(controller.currentTransform())
        assertClose(2.75, zoomedOut.scale, eps = 1e-8)
        val centerAfterOut = zoomedOut.contentToViewport(centerBefore.x, centerBefore.y)
        assertClose(200.0, centerAfterOut.x, eps = 1e-8)
        assertClose(200.0, centerAfterOut.y, eps = 1e-8)

        // Wheel deltaMode Pixel (u=1), Line (u=16), Page (u=Vh=400)
        val wheelAnchorX = 90.0
        val wheelAnchorY = 140.0
        val wheelModes = listOf(
            MediaWheelDeltaMode.Pixel to 1.0,
            MediaWheelDeltaMode.Line to 16.0,
            MediaWheelDeltaMode.Page to 400.0,
        )
        for ((mode, unit) in wheelModes) {
            controller.fit()
            val start = assertNotNull(controller.currentTransform())
            val anchorContent = start.viewportToContent(wheelAnchorX, wheelAnchorY)
            val deltaY = -2.0
            assertTrue(controller.onWheel(deltaY, mode, wheelAnchorX, wheelAnchorY))
            val expectedScale = (start.scale * exp(-deltaY * unit / 500.0)).coerceIn(0.05, 32.0)
            val end = assertNotNull(controller.currentTransform())
            assertClose(expectedScale, end.scale, eps = 1e-9, message = "mode=$mode")
            val endPoint = end.contentToViewport(anchorContent.x, anchorContent.y)
            assertClose(wheelAnchorX, endPoint.x, eps = 1e-8, message = "mode=$mode x")
            assertClose(wheelAnchorY, endPoint.y, eps = 1e-8, message = "mode=$mode y")
        }

        // deltaY == 0 keeps Fit untouched
        controller.fit()
        assertFalse(controller.onWheel(0.0, MediaWheelDeltaMode.Pixel, 100.0, 100.0))
        assertEquals(MediaViewportState.Fit, controller.state)

        // DPR 1 -> DPR 2: same CSS viewport keeps exact scale=1.0 (1 source px = 1 CSS px) and clears active pointers
        controller.actualSize()
        val beforeDpr = assertNotNull(controller.currentTransform())
        assertTrue(controller.pointerDown(1L, 100.0, 100.0))
        assertEquals(1, controller.activePointerCount)
        controller.onDensityChanged()
        assertEquals(0, controller.activePointerCount)
        controller.onViewportChanged(800.0 / 2.0, 800.0 / 2.0)
        assertEquals(beforeDpr, controller.currentTransform())
    }

    test("single pointer, two-pointer pinch, third-pointer rejection, finger lift, zero-distance, cancel, and resize baseline reset") {
        val controller = MediaViewportController(400.0, 400.0)
        controller.onViewportChanged(400.0, 400.0) // Fit: s = 1, t = (0, 0)

        // Single-finger pan
        assertTrue(controller.pointerDown(1L, 100.0, 100.0))
        assertTrue(controller.pointerMove(1L, 130.0, 80.0))
        val afterPan = assertNotNull(controller.currentTransform())
        assertClose(1.0, afterPan.scale)
        assertClose(30.0, afterPan.tx)
        assertClose(-20.0, afterPan.ty)

        // Add second finger; third finger is rejected
        assertTrue(controller.pointerDown(2L, 230.0, 80.0))
        assertFalse(controller.pointerDown(3L, 300.0, 300.0))
        assertEquals(2, controller.activePointerCount)
        assertFalse(controller.isTrackingPointer(3L))

        // Batched pinch: distance 100 -> 200 around centroid (180, 80)
        val centroidBefore = afterPan.viewportToContent(180.0, 80.0)
        assertTrue(
            controller.pointerMove(
                mapOf(
                    1L to MediaViewportPoint(80.0, 80.0),
                    2L to MediaViewportPoint(280.0, 80.0),
                ),
            ),
        )
        val afterPinch = assertNotNull(controller.currentTransform())
        assertClose(2.0, afterPinch.scale)
        val mappedCentroid = afterPinch.contentToViewport(centroidBefore.x, centroidBefore.y)
        assertClose(180.0, mappedCentroid.x, eps = 1e-8)
        assertClose(80.0, mappedCentroid.y, eps = 1e-8)

        // Zero-distance pinch collapses both fingers to same point -> keeps scale without NaN, pans cleanly
        assertTrue(
            controller.pointerMove(
                mapOf(
                    1L to MediaViewportPoint(200.0, 100.0),
                    2L to MediaViewportPoint(200.0, 100.0),
                ),
            ),
        )
        val afterZero = assertNotNull(controller.currentTransform())
        assertClose(2.0, afterZero.scale)
        assertClose(afterPinch.tx + 20.0, afterZero.tx)
        assertClose(afterPinch.ty + 20.0, afterZero.ty)

        // Lifting finger 2 rebuilds baseline from finger 1 alone without jump
        assertTrue(controller.pointerUp(2L))
        assertEquals(1, controller.activePointerCount)
        assertTrue(controller.pointerMove(1L, 215.0, 105.0))
        val afterLiftPan = assertNotNull(controller.currentTransform())
        assertClose(2.0, afterLiftPan.scale)
        assertClose(afterZero.tx + 15.0, afterLiftPan.tx)
        assertClose(afterZero.ty + 5.0, afterLiftPan.ty)

        // pointerCancel clears ALL active pointers
        assertTrue(controller.pointerDown(4L, 260.0, 120.0))
        assertEquals(2, controller.activePointerCount)
        controller.pointerCancel()
        assertEquals(0, controller.activePointerCount)
        assertFalse(controller.pointerMove(1L, 250.0, 150.0))

        // Effective resize resets gesture baseline (stale move ignored, viewport center preserved)
        assertTrue(controller.pointerDown(5L, 50.0, 50.0))
        val beforeResize = assertNotNull(controller.currentTransform())
        controller.onViewportChanged(500.0, 440.0)
        assertEquals(0, controller.activePointerCount)
        val afterResize = assertNotNull(controller.currentTransform())
        assertClose(beforeResize.scale, afterResize.scale)
        assertClose(beforeResize.tx + 50.0, afterResize.tx)
        assertClose(beforeResize.ty + 20.0, afterResize.ty)
        assertFalse(controller.pointerMove(5L, 200.0, 200.0))
        assertEquals(afterResize, controller.currentTransform())
    }

    test("rejects non-finite and non-positive inputs and preserves last valid viewport across unusable sizes") {
        assertFailsWith<IllegalArgumentException> { MediaViewportController(0.0, 100.0) }
        assertFailsWith<IllegalArgumentException> { MediaViewportController(100.0, -5.0) }
        assertFailsWith<IllegalArgumentException> { MediaViewportController(Double.NaN, 100.0) }
        assertFailsWith<IllegalArgumentException> { MediaViewportController(Double.POSITIVE_INFINITY, 100.0) }

        val controller = MediaViewportController(800.0, 600.0)
        controller.onViewportChanged(16.0, 16.0)
        assertFalse(controller.usable)
        assertNull(controller.lastValidViewportCssSize)
        assertFalse(controller.actualSize())
        assertFalse(controller.pointerDown(1L, 8.0, 8.0))

        controller.onViewportChanged(400.0, 400.0)
        assertTrue(controller.actualSize())
        val validBeforeCollapse = assertNotNull(controller.currentTransform())

        // Reject NaN / Infinity / <= 0 transforms
        assertFalse(controller.applyTransform(Double.NaN, 100.0, 100.0))
        assertFalse(controller.applyTransform(Double.POSITIVE_INFINITY, 100.0, 100.0))
        assertFalse(controller.applyTransform(0.0, 100.0, 100.0))
        assertFalse(controller.applyTransform(-1.0, 100.0, 100.0))
        assertFalse(controller.applyTransform(2.0, Double.NaN, 100.0))
        assertFalse(controller.applyTransform(2.0, 100.0, 100.0, Double.NEGATIVE_INFINITY, 100.0))
        assertFalse(controller.onWheel(Double.NaN, MediaWheelDeltaMode.Pixel, 100.0, 100.0))
        assertFalse(controller.onWheel(Double.POSITIVE_INFINITY, MediaWheelDeltaMode.Pixel, 100.0, 100.0))
        assertEquals(validBeforeCollapse, controller.currentTransform())

        // Collapse to unusable size (0x0): pauses interactions, clears pointers, retains last valid viewport size
        assertTrue(controller.pointerDown(1L, 50.0, 50.0))
        controller.onViewportChanged(0.0, 0.0)
        assertFalse(controller.usable)
        assertEquals(0, controller.activePointerCount)
        assertEquals(MediaViewportCssSize(400.0, 400.0), controller.lastValidViewportCssSize)
        assertFalse(controller.zoomIn())
        assertFalse(controller.zoomOut())
        assertFalse(controller.actualSize())
        assertFalse(controller.fit())
        assertFalse(controller.onWheel(-100.0, MediaWheelDeltaMode.Pixel, 200.0, 200.0))
        assertFalse(controller.pointerDown(2L, 50.0, 50.0))

        // Recover to 500x400: adjusts from retained 400x400 baseline (+50 on tx)
        controller.onViewportChanged(500.0, 400.0)
        assertTrue(controller.usable)
        val recovered = assertNotNull(controller.currentTransform())
        assertClose(1.0, recovered.scale)
        assertClose(-150.0, recovered.tx)
        assertClose(-100.0, recovered.ty)
    }
}
