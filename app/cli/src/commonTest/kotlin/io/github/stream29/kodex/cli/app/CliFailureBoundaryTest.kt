package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.coroutines.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertContains

val cliFailureBoundaryTest by testSuite {
    test("successful invocation does not log or print") {
        assertEquals(17, runCliSafely({ error("unexpected report") }, { error("unexpected output") }) { 17 })
    }

    test("failure is reported with original cause and existing terminal diagnostic") {
        val cause = IllegalArgumentException("cause marker")
        val failure = IllegalStateException("failure marker", cause)
        var reported: Throwable? = null
        val output = mutableListOf<String>()
        val code = runCliSafely({ reported = it }, { output += it }) { throw failure }
        assertEquals(1, code)
        assertSame(failure, reported)
        assertSame(cause, reported?.cause)
        assertEquals(listOf("Unable to run Kodex: failure marker"), output)
    }

    test("diagnostic survives logger failure") {
        val output = mutableListOf<String>()
        val code = runCliSafely({ error("logger unavailable") }, { output += it }) {
            throw IllegalStateException("startup failed")
        }
        assertEquals(1, code)
        assertEquals(listOf("Unable to run Kodex: startup failed"), output)
    }

    test("startup rejection retains route, error code, and request ID in stderr") {
        val output = mutableListOf<String>()
        val failure = BusinessCallException(
            BusinessCallFailure.Reported(BusinessError(BusinessErrorCode.UNAUTHENTICATED, "startup-request")),
            "G01",
        )
        val result = runCliSafely({}, { output += it }) { throw failure }
        assertEquals(1, result)
        assertContains(output.single(), "[G01] HTTP 401 UNAUTHENTICATED requestId=startup-request")
    }

    test("early initialization failure retains fallback diagnostic") {
        val output = mutableListOf<String>()
        val code = runCliSafely({ error("cannot initialize file logging") }, { output += it }) {
            throw IllegalStateException()
        }
        assertEquals(1, code)
        assertEquals(listOf("Unable to run Kodex: operation failed"), output)
    }

    test("cancellation remains status 130 without reporting or output") {
        val code = runCliSafely({ error("unexpected report") }, { error("unexpected output") }) {
            throw CancellationException("cancelled")
        }
        assertEquals(130, code)
    }

    test("all runtime invocation branches retain their failure boundary") {
        val cases = listOf(
            listOf("tui"),
            listOf("tui", "--backend-url", "https://kodex.example.com", "--token", "test-token"),
            listOf("session", "list"),
        )
        for (arguments in cases) {
            val failure = IllegalStateException("branch failure")
            val parserOutput = mutableListOf<Pair<String, Boolean>>()
            val output = mutableListOf<String>()
            var reported: Throwable? = null
            val code = dispatchCli(arguments, { msg, err -> parserOutput += msg to err }) { _ ->
                runCliSafely({ reported = it }, { output += it }) {
                    throw failure
                }
            }
            assertEquals(emptyList(), parserOutput, arguments.toString())
            assertEquals(1, code, arguments.toString())
            assertSame(failure, reported, arguments.toString())
            assertEquals(listOf("Unable to run Kodex: branch failure"), output, arguments.toString())
        }
    }
}
