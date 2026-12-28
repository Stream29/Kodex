package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FreeformTool
import io.github.stream29.kodex.openai.FreeformToolFormat
import io.github.stream29.kodex.openai.ImageDetail
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.OpenAiVerbosity
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.TextFormat
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseObservationSource
import io.github.stream29.kodex.openai.client.contract.collectResponseEvents
import io.github.stream29.kodex.openai.client.contract.encodeResponsesBody
import io.github.stream29.kodex.openai.client.contract.encodeResponsesTools
import io.github.stream29.kodex.openai.client.contract.mergeCompletedOutputs
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

// Synthetic frames model Gate A; no captured account data or external endpoint is used.
private val deepSeek = OpenAiResponsesProtocol.DeepSeekResponses
private val flash = OpenAiModelId("deepseek-flash")
private val high = Reasoning(ReasoningEffort.High, summary = ReasoningSummary.Detailed)
private val patchTool = FreeformTool("apply_patch", "Local grammar", FreeformToolFormat("grammar", "lark", "local"))
private val thought = ResponseItem.Reasoning(
    id = ResponseItemId("r"),
    content = listOf(ReasoningItemContent.ReasoningText("preserve")),
    encryptedContent = "synthetic",
)
private val function = ResponseItem.FunctionCall(ResponseItemId("f"), "update_plan", arguments = "{}", callId = "one")
private val custom = ResponseItem.CustomToolCall(ResponseItemId("c"), callId = "two", name = "apply_patch", input = "patch")

val deepSeekResponsesTest by testSuite {
    test("outgoing bytes omit defaults, private options and custom grammar, but preserve image detail and JSON format") {
        val image = ContentItem.InputImage("data:image/png;base64,AAAA", ImageDetail.Original)
        val snapshot = projectResponsesApiRequest(
            model = flash,
            input = listOf(thought, ResponseItem.Message(role = MessageRole.User, content = listOf(image))),
            reasoning = high,
            threadId = "ignored",
            promptCacheKey = "ignored",
            parallelToolCalls = true,
            protocol = deepSeek,
        )
        val plain = OpenAiJsonCodec.parseToJsonElement(snapshot.encodeResponsesBody(deepSeek).decodeToString()).jsonObject
        assertEquals(setOf("model", "input", "stream", "reasoning"), plain.keys)
        assertEquals(JsonObject(mapOf("effort" to JsonPrimitive("high"))), plain["reasoning"])
        assertEquals(JsonPrimitive(true), plain["stream"])
        assertEquals(setOf("type", "content"), plain.getValue("input").jsonArray[0].jsonObject.keys)
        val media = plain.getValue("input").jsonArray[1].jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("original"), media["detail"])
        val tools = listOf(patchTool)
        val body = snapshot.copy(
            instructions = "prompt",
            tools = tools,
            text = TextControls(format = TextFormat("session_title", JsonObject(emptyMap()))),
        ).encodeResponsesBody(deepSeek)
        val wire = OpenAiJsonCodec.parseToJsonElement(body.decodeToString()).jsonObject
        val expectedTools = OpenAiJsonCodec.parseToJsonElement("""[{"type":"custom","name":"apply_patch"}]""")
        assertEquals(expectedTools, OpenAiJsonCodec.parseToJsonElement(encodeResponsesTools(deepSeek, tools)))
        assertEquals(expectedTools, wire["tools"])
        assertEquals(JsonPrimitive("auto"), wire["tool_choice"])
        assertEquals(setOf("format"), wire.getValue("text").jsonObject.keys)
        assertFalse("service_tier" in wire)
        for (tier in ServiceTier.entries) {
            assertFailsWith<IllegalArgumentException> { snapshot.copy(serviceTier = tier).encodeResponsesBody(deepSeek) }
        }
        for (bad in listOf(
            snapshot.copy(store = true),
            snapshot.copy(previousResponseId = "remote"),
            snapshot.copy(include = setOf(ResponseInclude.ReasoningEncryptedContent)),
            snapshot.copy(text = TextControls(OpenAiVerbosity.High)),
            snapshot.copy(tools = listOf(patchTool.copy(name = "unavailable"))),
            snapshot.copy(toolChoice = ToolChoice.Required),
        )) assertFailsWith<IllegalArgumentException> { bad.encodeResponsesBody(deepSeek) }
    }

    test("only complete snapshots with unambiguous ID replacements retain streamed items without alignment") {
        val message = ResponseItem.Message(id = ResponseItemId("m"), role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("answer")))
        val r = thought.copy(id = ResponseItemId("new-r"))
        val f = function.copy(id = ResponseItemId("new-f"))
        for ((original, finalItem) in listOf(message to message, function to f)) {
            val done = mapOf(1L to original, 0L to thought)
            val expected = listOf(thought, original)
            assertTrue(mergeCompletedOutputs(done, expected, protocol = deepSeek).outputAligned)
            val merged = mergeCompletedOutputs(done, listOf(r, finalItem), protocol = deepSeek)
            assertEquals(expected, merged.output)
            assertFalse(merged.outputAligned)
        }
        val indexed = mapOf(0L to thought, 1L to function)
        for (invalid in listOf(
            listOf(r.copy(content = emptyList()), f),
            listOf(r, f.copy(callId = "other")),
            listOf(r, f.copy(name = "other")),
            listOf(r, f.copy(arguments = "{ }")),
            listOf(r.copy(id = null), f),
            listOf(r, f.copy(id = ResponseItemId(" "))),
            listOf(r, f.copy(id = r.id)),
            listOf(r.copy(id = function.id), f),
        )) {
            assertFailsWith<IllegalStateException> { mergeCompletedOutputs(indexed, invalid, protocol = deepSeek) }
            assertFailsWith<IllegalStateException> {
                mergeCompletedOutputs(mapOf(0L to invalid[0], 1L to invalid[1]), listOf(thought, function), protocol = deepSeek)
            }
        }
        assertFailsWith<IllegalStateException> {
            val changed = message.copy(content = listOf(ContentItem.OutputText("changed")))
            mergeCompletedOutputs(mapOf(0L to thought, 1L to message), listOf(r, changed), protocol = deepSeek)
        }
    }

    test("tool frames round trip and only final matching output can complete with a shifted reasoning slot") {
        val events = listOf(
            ResponsesStreamEvent.OutputItemDone(0, thought),
            ResponsesStreamEvent.OutputItemAdded(1, function.copy(arguments = "")),
            ResponsesStreamEvent.FunctionCallArgumentsDelta("f", "one", "{", 1),
            ResponsesStreamEvent.FunctionCallArgumentsDone("f", "one", "{}", 1),
            ResponsesStreamEvent.OutputItemDone(1, function),
            ResponsesStreamEvent.OutputItemAdded(2, custom.copy(input = "")),
            ResponsesStreamEvent.ToolCallInputDelta("c", "two", "pa", 2),
            ResponsesStreamEvent.ToolCallInputDone("c", "two", "patch", 2),
            ResponsesStreamEvent.OutputItemDone(2, custom),
            ResponsesStreamEvent.Completed(Response("resp", listOf(function, custom))),
        )
        var closed = false
        val delivered = mutableListOf<ResponsesStreamEvent>()
        withTimeout(3000) {
            flow {
                try {
                    for (event in events) {
                        val json = OpenAiJsonCodec.encodeToString(ResponsesStreamEvent.serializer(), event)
                        emit(decodeObservedResponseEvent(json).event)
                    }
                    awaitCancellation()
                } finally {
                    closed = true
                }
            }.collectResponseEvents(deepSeek) { delivered += it.event }
        }
        assertTrue(closed)
        assertEquals(events.dropLast(1), delivered.dropLast(1))
        assertEquals(listOf(thought, function, custom), assertIs<ResponsesStreamEvent.Completed>(delivered.last()).response.output)
        for (invalid in listOf(
            ResponsesStreamEvent.FunctionCallArgumentsDone("f", "other", "{}", 1),
            ResponsesStreamEvent.FunctionCallArgumentsDone("f", "one", "mismatch", 1),
            ResponsesStreamEvent.ToolCallInputDelta("c", "two", "fragment", 1),
        )) {
            assertFailsWith<IllegalStateException> {
                flowOf<ResponsesStreamEvent>(events[0], events[1], invalid, events[4], events[8], events.last())
                    .collectResponseEvents(deepSeek) {}
            }
        }
        val indexed = mapOf(0L to thought, 1L to function)
        for (invalid in listOf(
            listOf(thought.copy(encryptedContent = "different"), function),
            listOf(thought, function.copy(arguments = "mismatch")),
            listOf(thought, function, custom.copy(callId = "one")),
            listOf(thought, function, ResponseItem.Other),
        )) assertFailsWith<IllegalStateException> {
            mergeCompletedOutputs(indexed, invalid, protocol = deepSeek)
        }
        assertFailsWith<IllegalStateException> { mergeCompletedOutputs(mapOf(2L to custom), emptyList(), protocol = deepSeek) }
        assertFalse(mergeCompletedOutputs(indexed, listOf(function)).outputAligned)
    }

    test("only successful completions merge done items and verify slots; failures retain the first terminal unchanged") {
        val done = ResponsesStreamEvent.OutputItemDone(0, thought)
        val unresolved = ResponsesStreamEvent.OutputItemAdded(1, function)
        val failed = ResponsesStreamEvent.Completed(Response("r", status = "failed"))
        val success = ResponsesStreamEvent.Completed(Response("r"))
        for (protocol in listOf(deepSeek, OpenAiResponsesProtocol.CodexApi)) {
            val wire = flowOf<ResponsesStreamEvent>(done, unresolved, failed, success)
            val source = object : Flow<ResponsesStreamEvent> by wire, OpenAiResponseObservationSource {
                override val eventsWithObservations = wire.map {
                    ObservedResponseEvent(it, if (it == failed) ObservedResponseCompletion(null, 1, 2) else null)
                }
            }
            val delivered = mutableListOf<ObservedResponseEvent>()
            source.collectResponseEvents(protocol) { delivered += it }
            assertEquals(listOf(done, unresolved, failed), delivered.map { it.event })
            assertEquals(ObservedResponseEvent(failed, completion = null, outputAligned = false), delivered.last())
        }
        assertFailsWith<IllegalStateException> {
            flowOf<ResponsesStreamEvent>(done, unresolved, success).collectResponseEvents(deepSeek) {}
        }
    }

    test("only a structured DeepSeek Responses 400 refines the exact context limit sentence") {
        fun classify(message: String, protocol: OpenAiResponsesProtocol = deepSeek,
                     operation: ResponsesEndpoint = ResponsesEndpoint.Responses, status: Int = 400) =
            """{"error":{"message":"$message","type":"invalid_request_error","code":"invalid_request_error"}}"""
                .httpFailureDiagnostic(protocol = protocol, operation = operation, status = status)
        val example = "This model's maximum context length is 123456 tokens. Please reduce input."
        assertEquals(OpenAiFailureReason.ContextLengthExceeded, classify(example).reason)
        assertEquals(example, classify(example).errorMessage)
        assertEquals(OpenAiFailureReason.InvalidRequest, classify(example, OpenAiResponsesProtocol.CodexApi).reason)
        assertEquals(OpenAiFailureReason.InvalidRequest, classify(example, operation = ResponsesEndpoint.Search).reason)
        assertEquals(OpenAiFailureReason.InvalidRequest, classify(example, status = 413).reason)
        for (message in listOf("The reasoning_text in the thinking mode must be passed back to the API",
            "too many tokens", example.replace("123456", "0"), example.replace("tokens", "tokensExtra"))) {
            assertEquals(OpenAiFailureReason.InvalidRequest, classify(message).reason)
        }
    }
}
