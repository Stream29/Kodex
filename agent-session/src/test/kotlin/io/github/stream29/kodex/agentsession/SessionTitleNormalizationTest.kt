package io.github.stream29.kodex.agentsession

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.sanitizeGeneratedSessionTitle
import kotlin.test.assertEquals

val sessionTitleNormalizationTest by testSuite {
    test("normalizes title prefix punctuation and length") {
        assertEquals("Investigate flaky test", sanitizeGeneratedSessionTitle("  \"Investigate flaky test.\"  "))
        assertEquals("Locate foo_bar creation", sanitizeGeneratedSessionTitle("TITLE  Locate foo_bar creation?"))
        assertEquals("Fix bug", sanitizeGeneratedSessionTitle("Fix bug"))
        assertEquals("Fix TypeScript", sanitizeGeneratedSessionTitle("Fix TypeScript\nschema"))
        assertEquals("排查线上400错误原因", sanitizeGeneratedSessionTitle("排查线上400错误原因"))
        assertEquals(null, sanitizeGeneratedSessionTitle("   "))
        assertEquals(null, sanitizeGeneratedSessionTitle("Title: \"...\""))
        assertEquals(
            "Refactor authentication middleware…",
            sanitizeGeneratedSessionTitle("Refactor authentication middleware configuration safely"),
        )
    }
}
