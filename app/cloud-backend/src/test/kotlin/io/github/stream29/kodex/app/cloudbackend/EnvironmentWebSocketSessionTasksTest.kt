package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val cloudRemoteDispatchUnitTestSessionTasks by testSuite(compartment = { TestCompartment.RealTime }) {
    test("initial command subscription timeout stops lease renewal and the socket reader") {
        val renewing = CompletableDeferred<Unit>()
        val reading = CompletableDeferred<Unit>()
        val ownerStopped = CompletableDeferred<Unit>()
        val readerStopped = CompletableDeferred<Unit>()
        withTimeout(5_000L) {
            assertFailsWith<TimeoutCancellationException> {
                runEnvironmentSessionTasks(
                    {
                        renewing.complete(Unit)
                        try { awaitCancellation() } finally { ownerStopped.complete(Unit) }
                    },
                    {
                        renewing.await()
                        reading.await()
                        withTimeout(10L) { awaitCancellation() }
                    },
                    {
                        reading.complete(Unit)
                        try { awaitCancellation() } finally { readerStopped.complete(Unit) }
                    },
                )
            }
            assertTrue(ownerStopped.isCompleted)
            assertTrue(readerStopped.isCompleted)
        }
    }

    test("a command pump returning on owner loss does not wait for an idle reader") {
        val reading = CompletableDeferred<Unit>()
        val readerStopped = CompletableDeferred<Unit>()
        withTimeout(5_000L) {
            runEnvironmentSessionTasks(
                { reading.await() },
                {
                    reading.complete(Unit)
                    try { awaitCancellation() } finally { readerStopped.complete(Unit) }
                },
            )
            assertTrue(readerStopped.isCompleted)
        }
    }
}
