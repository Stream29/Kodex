package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiDiagnosticText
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
        val zero = observe(frame("created"), frame("completed", usage = fullUsage(0)))
        assertNull(assertIs<ResponsesStreamEvent.Completed>(missing.event).response.usage)
        val timing = ObservedResponseCompletion(100.microseconds, null, null, 100_000L, totalElapsedNanoseconds = 200_000L)
        assertEquals(timing, missing.completion)
        for ((usage, output, total) in listOf(
            Triple("""{"input_tokens":100,"total_tokens":140}""", null, 140L),
            Triple("""{"output_tokens":100,"total_tokens":500}""", 100L, 500L),
            Triple("""{"output_tokens":0,"total_tokens":500}""", 0L, 500L),
            Triple("""{"output_tokens":100}""", 100L, null),
            Triple("""{"output_tokens":-1,"total_tokens":500}""", -1L, 500L),
        )) {
            val partial = observe(frame("created"), frame("completed", usage = usage))
            assertNull(assertIs<ResponsesStreamEvent.Completed>(partial.event).response.usage, usage)
            assertEquals(timing.copy(reportedOutputTokens = output, reportedTotalTokens = total), partial.completion, usage)
        }
        assertEquals(0L, assertIs<ResponsesStreamEvent.Completed>(zero.event).response.usage?.outputTokens)
        assertEquals(timing.copy(reportedOutputTokens = 0L, reportedTotalTokens = 100L), zero.completion)
    }

    test("completed response extracts reasoning_removals counts and tolerates empty or malformed input_transformations") {
        val withRemovals = """{"type":"response.completed","response":{"id":"r1","service_tier":"raw","input_transformations":[""" +
            """{"type":"reasoning","action":"removed","reason":"prefix_mismatch"},""" +
            """{"type":"reasoning","action":"removed","reason":"turn_boundary"},""" +
            """{"type":"reasoning","action":"removed","reason":"prefix_mismatch"},""" +
            """{"type":"reasoning","action":"removed","reason":"unrecognized_reason"},""" +
            """{"type":"reasoning","action":"kept","reason":"prefix_mismatch"},""" +
            """{"type":"message","action":"removed","reason":"model_mismatch"},""" +
            """null,"malformed"],"usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}"""
        val emptyTransformations =
            """{"type":"response.completed","response":{"id":"r1","service_tier":"raw","input_transformations":[],"usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}"""
        val malformedTransformations =
            """{"type":"response.completed","response":{"id":"r1","input_transformations":"not-an-array","usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}}"""

        val counts = mapOf("other" to 1L, "prefix_mismatch" to 2L, "turn_boundary" to 1L)
        for ((payload, expected) in listOf(withRemovals to counts, emptyTransformations to emptyMap())) {
            assertEquals(expected, observe(frame("created", "r1"), payload).completion?.reasoningRemovals)
            val untimed = observe(payload)
            assertNull(assertNotNull(untimed.completion).elapsed)
            assertEquals(expected, untimed.completion.reasoningRemovals)
            assertEquals("raw", assertIs<ResponsesStreamEvent.Completed>(untimed.event).response.serviceTier)
        }
        val third = observe(frame("created", "r1"), malformedTransformations)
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

    test("unsuccessful completed ends measurement and reports a response error without usage, including moderation") {
        for (code in listOf("server_error", "content_policy_violation")) {
            val terminal = """{"type":"response.completed","response":{"id":"r","error":{"code":"$code"},"usage":${fullUsage(5)}}}"""
            val observed = observe(frame("created"), terminal)
            assertNotNull(assertIs<ResponsesStreamEvent.Completed>(observed.event).response.usage)
            assertNull(observed.completion)
            assertNull(observe(frame("created"), terminal, frame("completed")).completion)

            val attempts = mutableListOf<OpenAiAttemptResult>()
            val calls = mutableListOf<Pair<OpenAiCallOutcome, TokenUsage?>>()
            val call = ObservedOpenAiCall(object : OpenAiCallObservation, OpenAiAttemptObservation {
                override fun startAttempt(number: Int) = this
                override fun stage(stage: OpenAiAttemptStage) = Unit
                override fun finish(result: OpenAiAttemptResult) { attempts += result }
                override fun finish(outcome: OpenAiCallOutcome, usage: TokenUsage?) { calls += outcome to usage }
            })
            call.beginAttempt()
            call.event(observed.event, OpenAiDiagnosticText())
            val blocked = observed.event.moderationFailureOrNull()
            assertEquals(code == "content_policy_violation", blocked != null)
            call.finish(blocked)
            assertEquals(OpenAiCallOutcome.ResponseError, attempts.single().outcome)
            assertEquals(code, attempts.single().errorCode)
            assertNull(attempts.single().usage)
            assertEquals(OpenAiCallOutcome.ResponseError, calls.single().first)
            assertNull(calls.single().second)
        }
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
