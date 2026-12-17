package io.github.stream29.kodex.app.ui.compose

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val assistantMarkdownSafetyTest by testSuite {
    test("only well-formed HTTP scheme prefixes are admitted") {
        listOf("https://example.test/a?b=1", "HTTP://example.test").forEach {
            assertTrue(isSafeAssistantMarkdownUrl(it), it)
        }
        listOf("", "javascript:alert(1)", "file:///tmp/a", "data:text/html,x", "//example.test",
            " https://example.test", "https://", "https:///a", "https://@evil", "https://example.test\\@evil",
            "https://example.test/\nnext").forEach {
            assertFalse(isSafeAssistantMarkdownUrl(it), it)
        }
    }
}
