package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val toolEventJson = Json

val stableToolEventSerializationTest by testSuite {
    test("fallback json tool reconstructs calls and typed outputs as read-only archive") {
        val arguments = buildJsonObject { put("query", "design context") }
        val event = StableFallbackJsonTool(
            callId = "call_json",
            itemId = ResponseItemId("item_json"),
            name = "search",
            namespace = "google_drive",
            arguments = arguments,
            result = buildJsonObject { put("matches", 1) },
            success = true,
        )

        assertToolEventRoundTripWithoutRawItems(event)
        val output = event.toResponseHistoryItems()
            .filterIsInstance<ResponseItem.FunctionCallOutput>()
            .single()
        assertEquals("call_json", output.callId)
        assertEquals(event.result, toolEventJson.parseToJsonElement(output.output.text()))
    }

    test("invalid tool calls preserve each protocol call kind") {
        val functionMessage = "failed to parse function arguments"
        val customMessage = "invalid patch"
        val events: List<StableInvalidToolCall> = listOf(
            StableInvalidToolCall(
                callId = "call_function",
                itemId = ResponseItemId("item_function"),
                invocation = InvalidToolInvocation.Function(
                    name = "search",
                    namespace = "google_drive",
                    arguments = """{"query":42}""",
                ),
                message = functionMessage,
            ),
            StableInvalidToolCall(
                callId = "call_custom",
                itemId = ResponseItemId("item_custom"),
                invocation = InvalidToolInvocation.Custom(
                    name = "apply_patch",
                    input = "not a patch",
                ),
                message = customMessage,
            ),
        )

        events.forEach(::assertToolEventRoundTripWithoutRawItems)
        events.forEach { event ->
            val element = toolEventJson.parseToJsonElement(
                toolEventJson.encodeToString<WorkCommit>(event),
            ).jsonObject
            assertEquals(JsonPrimitive("Work.CompletedTool.InvalidToolCall"), element["type"])
        }
        assertEquals(
            listOf(
                ResponseItem.FunctionCall(
                    id = ResponseItemId("item_function"),
                    callId = "call_function",
                    name = "search",
                    namespace = "google_drive",
                    arguments = """{"query":42}""",
                ),
                ResponseItem.FunctionCallOutput(
                    callId = "call_function",
                    output = FunctionCallOutputPayload.fromText(functionMessage)
                        .copy(success = false),
                ),
                ResponseItem.CustomToolCall(
                    id = ResponseItemId("item_custom"),
                    callId = "call_custom",
                    name = "apply_patch",
                    input = "not a patch",
                ),
                ResponseItem.CustomToolCallOutput(
                    callId = "call_custom",
                    output = FunctionCallOutputPayload.fromText(customMessage)
                        .copy(success = false),
                ),
            ),
            events.flatMap(AgentCommit::toResponseHistoryItems),
        )
    }
}

private fun assertToolEventRoundTripWithoutRawItems(
    event: WorkCommit,
) {
    val encoded = toolEventJson.encodeToString<WorkCommit>(event)
    val element = toolEventJson.parseToJsonElement(encoded).jsonObject

    assertTrue("call" !in element)
    assertTrue("output" !in element)
    assertEquals(event, toolEventJson.decodeFromString<WorkCommit>(encoded))
    assertEquals(2, event.toResponseHistoryItems().size)
}

private fun FunctionCallOutputPayload.text(): String =
    (body as FunctionCallOutputBody.Text).text
