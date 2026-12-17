package io.github.stream29.kodex.cli.settings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.components.TextInputValue
import kotlin.test.*

val mosaicAccessSettingsRendererTest by testSuite {
    test("the password projection preserves UTF-16 offsets and masks all characters") {
        val value = TextInputValue("x🔒\nz", 3)
        assertEquals(TextInputValue("*****", 3), maskPassword(value))
    }
}
