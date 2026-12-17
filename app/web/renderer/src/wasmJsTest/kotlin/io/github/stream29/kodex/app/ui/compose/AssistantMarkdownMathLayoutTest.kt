package io.github.stream29.kodex.app.ui.compose

import com.hrm.latex.renderer.measure.LatexDimensions
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val assistantMarkdownMathLayoutTest by testSuite {
    test("rejects nonfinite, oversized, empty, or inconsistent measurements") {
        val box = LatexDimensions(51f, 23f, 16f, 49f, 21f, 15f)
        assertTrue(assistantMarkdownMathDimensionsFit(box))
        for (invalid in listOf(
            box.copy(widthPx = Float.NaN),
            box.copy(heightPx = Float.POSITIVE_INFINITY),
            box.copy(widthPx = 8193f),
            box.copy(heightPx = 2049f),
            box.copy(widthPx = 8192f, heightPx = 2048f),
            box.copy(contentWidthPx = 0f),
            box.copy(baselinePx = 24f),
            box.copy(contentBaselinePx = -1f),
        )) {
            assertFalse(assistantMarkdownMathDimensionsFit(invalid))
        }
    }
}
