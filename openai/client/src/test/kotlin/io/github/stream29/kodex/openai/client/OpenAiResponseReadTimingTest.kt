package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.TestTimeSource

val openAiResponseReadTimingTest by testSuite {
    test("missing usage, partial usage, and a reported zero remain distinct") {
        val missing = observe(frame("created"), frame("completed"))
        val partial = observe(frame("created"), frame("completed", usage = """{"input_tokens":100,"total_tokens":140}"""))
        val zero = observe(frame("created"), frame("completed", usage = fullUsage(0)))
        assertNull(assertIs<ResponsesStreamEvent.Completed>(missing.event).response.usage)
        assertEquals(ObservedResponseCompletion(100.microseconds, null, null, 100_000L), missing.completion)
        assertNull(assertIs<ResponsesStreamEvent.Completed>(partial.event).response.usage)
        assertEquals(ObservedResponseCompletion(100.microseconds, null, 140L, 100_000L), partial.completion)
        assertEquals(0L, assertIs<ResponsesStreamEvent.Completed>(zero.event).response.usage?.outputTokens)
        assertEquals(ObservedResponseCompletion(100.microseconds, 0L, 100L, 100_000L), zero.completion)
    }

    test("completed response extracts reasoning_removals counts and tolerates empty or malformed input_transformations") {
        val withRemovals = """{"type":"response.completed","response":{"id":"r1","input_transformations":[""" +
            """{"type":"reasoning","action":"removed","reason":"prefix_mismatch"},""" +
            """{"type":"reasoning","action":"removed","reason":"turn_boundary"},""" +
            """{"type":"reasoning","action":"removed","reason":"prefix_mismatch"},""" +
            """{"type":"reasoning","action":"removed","reason":"unrecognized_reason"},""" +
            """{"type":"reasoning","action":"kept","reason":"prefix_mismatch"},""" +
            """{"type":"message","action":"removed","reason":"model_mismatch"},""" +
            """null,"malformed"],"usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}"""
        val emptyTransformations =
            """{"type":"response.completed","response":{"id":"r1","input_transformations":[],"usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}"""
        val malformedTransformations =
            """{"type":"response.completed","response":{"id":"r1","input_transformations":"not-an-array","usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}"""

        val first = observe(frame("created", "r1"), withRemovals)
        val second = observe(frame("created", "r1"), emptyTransformations)
        val third = observe(frame("created", "r1"), malformedTransformations)
        assertEquals(
            mapOf("other" to 1L, "prefix_mismatch" to 2L, "turn_boundary" to 1L),
            first.completion?.reasoningRemovals,
        )
        assertEquals(emptyMap(), second.completion?.reasoningRemovals)
        assertNull(third.completion?.reasoningRemovals)
    }

    test("mismatched IDs and timestamps without positive elapsed time do not produce a duration") {
        val mismatched = observe(frame("created", "one"), frame("completed", "two"))
        val sameTime = observe(frame("created"), frame("completed"), step = Duration.ZERO)
        assertNull(assertNotNull(mismatched.completion).elapsed)
        assertNull(mismatched.completion.ttftNanoseconds)
        assertNull(assertNotNull(sameTime.completion).elapsed)
        assertNull(sameTime.completion.ttftNanoseconds)
    }

    test("a failed or incomplete attempt cannot yield a subsequent measurement on that stream") {
        for (terminal in listOf("failed", "incomplete")) {
            assertNull(observe(frame("created"), frame(terminal), frame("completed")).completion)
        }
    }
}

private fun frame(kind: String, id: String = "r", usage: String? = null): String {
    val usageProperty = usage?.let { ""","usage":$it""" }.orEmpty()
    return """{"type":"response.$kind","response":{"id":"$id"$usageProperty}}"""
}

private fun fullUsage(outputTokens: Long): String =
    """{"input_tokens":100,"output_tokens":$outputTokens,"total_tokens":${100 + outputTokens}}"""

private fun observe(vararg frames: String, step: Duration = 100.microseconds): ObservedResponseEvent {
    val clock = TestTimeSource()
    val attempt = ResponseAttemptObservation().apply { requestSentAt = clock.markNow() }
    return frames.map { frame ->
        clock += step
        attempt.observe(decodeObservedResponseEvent(frame), clock.markNow())
    }.last()
}
