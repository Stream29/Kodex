package io.github.stream29.kodex.cli.acp

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.*

val mosaicAcpPageLayoutTest by testSuite {
    test("short terminals keep History, Ask, and queue viewports bounded in the outer scroller") {
        val compact = measureMosaicAcpPage(3, hasAsk = true, queuedCount = 3, desiredComposerRows = 8, hasNotice = true)
        assertEquals(MosaicAcpPageLayout(1, 2, 2, 1, showNotice = false, scrollOuter = true), compact)
    }

    test("ordinary terminals reserve history space and bound all auxiliary panels") {
        val full = measureMosaicAcpPage(40, hasAsk = true, queuedCount = 40, desiredComposerRows = 18, hasNotice = true)
        assertFalse(full.scrollOuter)
        assertTrue(full.historyRows > 1)
        assertTrue(full.showNotice)
        assertEquals(12, full.askRows)
        assertEquals(5, full.queueRows)
        assertEquals(6, full.composerRows)
        assertEquals(40, full.historyRows + full.askRows + full.queueRows + full.composerRows + 3)
    }
}
