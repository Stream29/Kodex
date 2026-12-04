package io.github.stream29.kodex.cli.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FrontendApplicationInjectionTest {
    @Test
    fun partiallyAssembledTypedGraphIsReleasedWithoutAnyConnection() = runTest {
        lateinit var scope: CoroutineScope
        val acquired = mutableListOf<Int>()
        val startup = IllegalStateException("third binding failed")
        val teardown = IllegalStateException("second binding failed to close")
        val services = FrontendApplicationServices { context ->
            scope = context.scope
            assertEquals("/owner", context.workingDirectory)
            assertEquals(120, context.applicationWidth)
            context.onClose { acquired.add(1) }
            context.onClose { acquired.add(2); throw teardown }
            throw startup
        }
        val failure = assertFailsWith<IllegalStateException> {
            withFrontendApplication(services, workingDirectory = "/owner", applicationWidth = 120) {
                error("The failed binding must not reach the renderer")
            }
        }
        assertEquals(startup.message, failure.message)
        // JVM coroutine stack recovery can wrap the original throw site at a suspend boundary.
        assertTrue(generateSequence<Throwable>(failure) { it.cause }
            .any { it.suppressedExceptions.singleOrNull()?.message == teardown.message })
        assertEquals(listOf(2, 1), acquired)
        assertFalse(scope.isActive)
    }
}
