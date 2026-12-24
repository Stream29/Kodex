package io.github.stream29.kodex.tool.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

val toolContractTest by testSuite {
    test("tool names distinguish namespaces and reject blank components") {
        assertNotEquals(ToolName.plain("view_image"), ToolName(name = "view_image", namespace = "image_gen"))
        assertFailsWith<IllegalArgumentException> { ToolName.plain(" ") }
        assertFailsWith<IllegalArgumentException> { ToolName(name = "run", namespace = "") }
    }
}
