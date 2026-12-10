@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import platform.posix.SIGINT
import platform.posix.getpid
import platform.posix.kill
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

val cliInterruptTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("SIGINT cancels the forwarded command, unwinds cleanup and exits 130") {
        var cleaned = false
        val code = withTimeout(5_000) {
            runCliSafely(reportFailure = { fail(it.toString()) }, output = { fail(it) }) {
                withCliInterrupt {
                    try {
                        assertEquals(0, kill(getpid(), SIGINT))
                        awaitCancellation()
                    } finally {
                        cleaned = true
                    }
                }
            }
        }
        assertEquals(130, code)
        assertTrue(cleaned)
    }
}
