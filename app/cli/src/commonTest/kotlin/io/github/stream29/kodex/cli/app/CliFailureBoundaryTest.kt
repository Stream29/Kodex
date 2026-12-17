package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlinx.coroutines.CancellationException

val cliFailureBoundaryTest by testSuite {
    test("successful invocation does not log or print") {
        assertEquals(17, runCliSafely({ error("unexpected report") }, { error("unexpected output") }) { 17 })
    }

    test("failure is reported with original cause and existing terminal diagnostic") {
        val root = IllegalArgumentException("root marker")
        val cause = IllegalStateException("cause marker", root)
        val failure = IllegalStateException("failure marker", cause).apply {
            addSuppressed(IllegalStateException("cleanup marker"))
        }
        var reported: Throwable? = null
        val output = mutableListOf<String>()
        val code = runCliSafely({ reported = it }, { output += it }) { throw failure }
        assertEquals(1, code)
        assertSame(failure, reported)
        assertSame(cause, reported?.cause)
        val diagnostic = output.single()
        assertContains(diagnostic, "Unable to run Kodex: failure marker")
        assertContains(diagnostic, "Caused by: IllegalStateException: cause marker")
        assertContains(diagnostic, "Caused by: IllegalArgumentException: root marker")
        assertContains(diagnostic, "Suppressed: IllegalStateException: cleanup marker")
    }

    test("only actual credential material is removed from rendered causes") {
        val root = IllegalArgumentException(
            "requestId=wire-7, failed for some-exact-secret with Bearer separate-secret\n" +
                """{"cookie":"session=a-secret; csrf=another-secret","requestId":"wire-8","message":"bad role"}""",
        )
        val failure = CliOutcomeUnknown(root, "some-exact-secret")
        val output = mutableListOf<String>()
        assertEquals(1, runCliSafely({}, output::add) { throw failure })
        val diagnostic = output.single()
        for (secret in listOf("some-exact-secret", "separate-secret", "a-secret", "another-secret")) {
            assertFalse(secret in diagnostic, diagnostic)
        }
        for (detail in listOf("outcome is unknown", "requestId=wire-7", "wire-8", "bad role")) {
            assertContains(diagnostic, detail)
        }
    }

    test("cancellation remains status 130 without reporting or output") {
        val code = runCliSafely({ error("unexpected report") }, { error("unexpected output") }) {
            throw CancellationException("cancelled")
        }
        assertEquals(130, code)
    }
}
