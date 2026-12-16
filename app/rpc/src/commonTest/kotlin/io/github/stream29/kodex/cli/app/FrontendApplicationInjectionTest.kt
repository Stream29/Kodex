package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FrontendApplicationInjectionTest {
    @Test
    fun upgradeDuringAssemblyCancelsTheWorkspaceAndPreservesTheFirstRejection() = runTest {
        var closed = 0
        val failure = assertFailsWith<BusinessCallException> {
            withFrontendApplication(FrontendApplicationServices { context ->
                context.onClose { closed++ }
                for (request in listOf("first", "second")) {
                    val rejection = BusinessError(BusinessErrorCode.UPGRADE_REQUIRED, request)
                    context.reportUnhandledError(BusinessCallException(BusinessCallFailure.Reported(rejection)))
                }
                awaitCancellation()
            }) { error("must not render") }
        }
        assertEquals("first", failure.reportedError?.requestId)
        assertEquals(1, closed)
    }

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
