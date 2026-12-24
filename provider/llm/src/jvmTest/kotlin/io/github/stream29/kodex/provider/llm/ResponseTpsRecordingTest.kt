package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.provider.llm.gemini.*
import io.github.stream29.kodex.provider.llm.responses.ResponseOutputEstimate

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.*
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.BufferedReader
import java.io.Reader
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

val responseTpsRecordingTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("output estimate counts terminal, streamed text, reasoning, and tools at most once and distinguishes absent vs empty") {
        val estimate = ResponseOutputEstimate()
        estimate.observe(ResponsesStreamEvent.OutputTextDelta("msg", 0, 0, "stale delta"))
        estimate.observe(ResponsesStreamEvent.ContentPartDone("msg", 0, 0, ContentItem.OutputText("abcd")))
        estimate.observe(ResponsesStreamEvent.ReasoningSummaryTextDelta("reason", 1, "summary", 0))
        estimate.observe(ResponsesStreamEvent.ReasoningTextDone("reason", 1, "1234", 0))
        estimate.observe(ResponsesStreamEvent.OutputItemDone(2, ResponseItem.CustomToolCall(name = "fixture", callId = "tool", input = "xyz")))
        val response = Response(
            "response",
            output = listOf(ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("hello"))), ResponseItem.Reasoning(encryptedContent = "ignored")),
            outputText = "hello",
        )
        assertEquals(3L, estimate.estimatedTokens(response)) // ceil((5 + 4 + 3) / 4)
        assertNull(ResponseOutputEstimate().estimatedTokens(response.copy(output = listOf(ResponseItem.Reasoning(encryptedContent = "ignored")), outputText = null)))

        val fallback = ResponseOutputEstimate()
        assertNull(fallback.estimatedTokens(Response(id = "unknown", output = listOf(ResponseItem.Reasoning(encryptedContent = "hidden")))))
        assertEquals(0L, fallback.estimatedTokens(Response(id = "empty", outputText = "")))
        fallback.observe(ResponsesStreamEvent.OutputTextDelta("msg", 1, 0, "first"))
        fallback.observe(ResponsesStreamEvent.OutputTextDelta("msg", 1, 0, "second"))
        fallback.observe(ResponsesStreamEvent.OutputTextDone("msg", 1, 0, "whole"))
        assertEquals(2L, fallback.estimatedTokens(Response(id = "delta")))
    }

    test("estimateGeminiOutputTokens sums text and tool payloads once, distinguishes empty text from media/thought, and ignores placeholders") {
        fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject

        val mixedSteps = listOf(
            obj("""{"type":"thought","signature":"ignored-signature-payload","summary":[{"type":"text","text":"ignored thought"}]}"""),
            obj("""{"type":"model_output","content":[{"type":"text","text":"abc"},{"type":"image","data":"AAAA"}]}"""),
            obj("""{"type":"function_call","id":"c1","name":"read_media","arguments":{"a":1}}"""),
            obj("""{"type":"function_call","id":"c2","name":"${ApplyPatchTools.Name}","arguments":{"patch":"patch"}}"""),
        )
        val projected = projectGeminiResponse(mixedSteps, scope = "scope", requiresAction = true)
        // "abc" (3) + "{\"a\":1}" (7) + "patch" (5) = 15 -> ceil(15 / 4) = 4
        assertEquals(4L, estimateGeminiOutputTokens(mixedSteps, projected.calls))

        // Tool-only response: projectGeminiResponse injects placeholder text into commits, which must NOT be counted.
        val toolOnlySteps = listOf(
            obj("""{"type":"function_call","id":"c1","name":"read_media","arguments":{"k":"v"}}"""),
        )
        val toolOnlyProjected = projectGeminiResponse(toolOnlySteps, scope = "scope", requiresAction = true)
        // "{\"k\":\"v\"}" = 9 chars -> ceil(9 / 4) = 3
        assertEquals(3L, estimateGeminiOutputTokens(toolOnlySteps, toolOnlyProjected.calls))

        // Empty text is measurable -> 0L.
        val emptyTextSteps = listOf(obj("""{"type":"model_output","content":[{"type":"text","text":""}]}"""))
        assertEquals(0L, estimateGeminiOutputTokens(emptyTextSteps, emptyList()))

        // Media-only and thought-only without text or tool calls -> null (never fabricate 0).
        val mediaAndThoughtOnly = listOf(
            obj("""{"type":"thought","signature":"sig"}"""),
            obj("""{"type":"model_output","content":[{"type":"image","data":"AAAA"}]}"""),
        )
        assertNull(estimateGeminiOutputTokens(mediaAndThoughtOnly, emptyList()))
    }

    test("readGeminiInteractionsStream measures monotonic positive created-to-completed duration without fabricating missing or zero intervals") {
        suspend fun runStream(
            store: Boolean,
            frames: List<Pair<Duration, String>>,
        ): GeminiInteractionsResponse {
            val clock = TestTimeSource()
            val reader = timedSseReader(clock, frames)
            return readGeminiInteractionsStream(
                reader = reader,
                store = store,
                hasPrevious = false,
                onTextDelta = {},
                timeSource = clock,
            )
        }

        val stepStart = """{"event_type":"step.start","index":0,"step":{"type":"model_output","content":[{"type":"text","text":"hi"}]}}"""
        val stepStop = """{"event_type":"step.stop","index":0}"""

        // 1. First created -> completed positive duration; duplicate same-ID created keeps first mark.
        val measured = runStream(
            store = true,
            frames = listOf(
                10.milliseconds to """{"event_type":"interaction.created","interaction":{"id":"ix-1"}}""",
                25.milliseconds to """{"event_type":"interaction.created","interaction":{"id":"ix-1"}}""",
                5.milliseconds to stepStart,
                5.milliseconds to stepStop,
                15.milliseconds to """{"event_type":"interaction.completed","interaction":{"id":"ix-1","status":"completed"}}""",
            ),
        )
        assertEquals(50.milliseconds.inWholeNanoseconds, measured.elapsedNanoseconds)

        // 2. Missing interaction.created -> null elapsedNanoseconds.
        val missingCreated = runStream(
            store = true,
            frames = listOf(
                10.milliseconds to stepStart,
                10.milliseconds to stepStop,
                10.milliseconds to """{"event_type":"interaction.completed","interaction":{"id":"ix-2","status":"completed"}}""",
            ),
        )
        assertNull(missingCreated.elapsedNanoseconds)

        // 3. Zero elapsed duration -> null (never fabricate 1ns).
        val zeroElapsed = runStream(
            store = true,
            frames = listOf(
                Duration.ZERO to """{"event_type":"interaction.created","interaction":{"id":"ix-3"}}""",
                Duration.ZERO to stepStart,
                Duration.ZERO to stepStop,
                Duration.ZERO to """{"event_type":"interaction.completed","interaction":{"id":"ix-3","status":"completed"}}""",
            ),
        )
        assertNull(zeroElapsed.elapsedNanoseconds)

        // 4. store=false with both IDs omitted produces valid positive duration.
        val statelessNoIds = runStream(
            store = false,
            frames = listOf(
                Duration.ZERO to """{"event_type":"interaction.created","interaction":{}}""",
                12.milliseconds to stepStart,
                8.milliseconds to stepStop,
                20.milliseconds to """{"event_type":"interaction.completed","interaction":{"status":"completed"}}""",
            ),
        )
        assertEquals(40.milliseconds.inWholeNanoseconds, statelessNoIds.elapsedNanoseconds)

        // 5. store=true when created omitted ID -> null elapsedNanoseconds.
        val statefulMissingCreatedId = runStream(
            store = true,
            frames = listOf(
                Duration.ZERO to """{"event_type":"interaction.created","interaction":{}}""",
                10.milliseconds to stepStart,
                10.milliseconds to stepStop,
                10.milliseconds to """{"event_type":"interaction.completed","interaction":{"id":"ix-5","status":"completed"}}""",
            ),
        )
        assertNull(statefulMissingCreatedId.elapsedNanoseconds)
    }

    val completion = timedCompletion(Response(id = "response", outputText = "output"), 7L, 17L)
    val failure = ObservedResponseEvent(
        ResponsesStreamEvent.Failed(FailedResponse(id = "response", error = ResponseError(code = "invalid_request_error"))),
    )

    test("WebSocket collection preserves duplicate and conflicting terminals for settlement checks") {
        for (tail in listOf(completion, failure)) {
            val delivered = mutableListOf<ObservedResponseEvent>()
            flowOf(completion, tail).asObservedWireFlow().collectResponseEvents(isWebSocket = { true }) {
                delivered += it
            }
            assertEquals(listOf(completion, tail), delivered)
        }
    }
}

private fun timedSseReader(clock: TestTimeSource, frames: List<Pair<Duration, String>>): BufferedReader {
    val iterator = frames.iterator()
    return object : BufferedReader(Reader.nullReader()) {
        private var pendingBlank = false

        override fun readLine(): String? {
            if (pendingBlank) {
                pendingBlank = false
                return ""
            }
            if (!iterator.hasNext()) return null
            val (advance, payload) = iterator.next()
            clock += advance
            pendingBlank = true
            return "data: $payload"
        }
    }
}

private fun timedCompletion(response: Response, outputTokens: Long?, totalTokens: Long?) =
    ObservedResponseEvent(ResponsesStreamEvent.Completed(response), ObservedResponseCompletion(500.microseconds, outputTokens, totalTokens))
