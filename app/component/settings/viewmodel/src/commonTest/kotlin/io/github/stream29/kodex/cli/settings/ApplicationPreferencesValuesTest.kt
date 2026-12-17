package io.github.stream29.kodex.cli.settings

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val applicationPreferencesValuesTest by testSuite {
    test("both sidebar widths enforce the original minimum on construction and copy") {
        assertFailsWith<IllegalArgumentException> { SidebarSettings(leftWidth = 3) }
        assertFailsWith<IllegalArgumentException> { SidebarSettings(rightWidth = 3) }
        val smallest = SidebarSettings(leftWidth = 4, rightWidth = 4)
        assertEquals(4, smallest.leftWidth)
        assertEquals(4, smallest.rightWidth)
        assertFailsWith<IllegalArgumentException> { smallest.copy(leftWidth = -1) }
        assertFailsWith<IllegalArgumentException> { smallest.copy(rightWidth = -1) }
    }
}
