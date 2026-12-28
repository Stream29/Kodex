package io.github.stream29.kodex.openai

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

val explicitReasoningSerializationTest by testSuite {
    val model = OpenAiModelId("test-model")
    val codecs = listOf(OpenAiJsonCodec, Json(OpenAiJsonCodec) { encodeDefaults = false })

    test("known effort selections use strings and reject metadata-only values") {
        for (wire in listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "auto")) {
            val encoded = "\"$wire\""
            val effort = OpenAiJsonCodec.decodeFromString<ReasoningEffort.Known>(encoded)
            assertEquals(wire, effort.wireName)
            assertEquals(encoded, OpenAiJsonCodec.encodeToString(effort))
        }
        for (wire in listOf("future", "ultra", "persistent", "disabled")) {
            assertFailsWith<SerializationException> {
                OpenAiJsonCodec.decodeFromString<ReasoningEffort.Known>("\"$wire\"")
            }
        }
    }

    test("default and explicit efforts are sent in full response and search requests") {
        for (codec in codecs) {
            val defaults = listOf(
                codec.encodeToJsonElement(ResponsesApiRequest.serializer(), ResponsesApiRequest(model, emptyList())),
                codec.encodeToJsonElement(SearchRequest.serializer(), SearchRequest("test", model)),
            )
            for (encoded in defaults) {
                assertEquals(JsonPrimitive("medium"), encoded.jsonObject["reasoning"]!!.jsonObject["effort"])
            }
            for ((effort, wireEffort) in listOf(
                ReasoningEffort.None to "none",
                ReasoningEffort.Minimal to "minimal",
                ReasoningEffort.Low to "low",
                ReasoningEffort.Medium to "medium",
                ReasoningEffort.High to "high",
                ReasoningEffort.XHigh to "xhigh",
                ReasoningEffort.Max to "max",
                ReasoningEffort.Custom("future-effort") to "future-effort",
            )) {
                val reasoning = Reasoning(effort = effort)
                val requests = listOf(
                    codec.encodeToJsonElement(ResponsesApiRequest.serializer(), ResponsesApiRequest(model, emptyList(), reasoning = reasoning)),
                    codec.encodeToJsonElement(SearchRequest.serializer(), SearchRequest("test", model, reasoning)),
                )
                for (request in requests) {
                    val encoded = request.jsonObject["reasoning"]!!.jsonObject
                    assertEquals(JsonPrimitive(wireEffort), encoded["effort"])
                    assertFalse("summary" in encoded)
                    assertFalse("context" in encoded)
                }
            }
        }
    }

    test("non-default summary and context survive with medium") {
        for (summary in listOf(ReasoningSummary.Auto, ReasoningSummary.Concise, ReasoningSummary.Detailed)) {
            for (context in listOf(ReasoningContext.Auto, ReasoningContext.CurrentTurn, ReasoningContext.AllTurns)) {
                val value = Reasoning(summary = summary, context = context)
                val encoded = OpenAiJsonCodec.encodeToJsonElement(Reasoning.serializer(), value).jsonObject
                assertEquals(JsonPrimitive("medium"), encoded["effort"])
                assertEquals(summary != ReasoningSummary.Auto, "summary" in encoded)
                assertEquals(context != ReasoningContext.Auto, "context" in encoded)
                assertEquals(value, OpenAiJsonCodec.decodeFromJsonElement(Reasoning.serializer(), encoded))
            }
        }
    }

    test("Auto translates to OpenAI disabled wire effort while preserving non-Auto efforts") {
        assertEquals(ReasoningEffort.Custom("disabled"), ReasoningEffort.Auto.toOpenAiRequestEffort())
        val translated = Reasoning(
            effort = ReasoningEffort.Auto,
            summary = ReasoningSummary.Concise,
            context = ReasoningContext.AllTurns,
        ).toOpenAiRequestReasoning()
        assertEquals(ReasoningEffort.Custom("disabled"), translated.effort)
        assertEquals(ReasoningSummary.Concise, translated.summary)
        assertEquals(ReasoningContext.AllTurns, translated.context)
        val encoded = OpenAiJsonCodec.encodeToJsonElement(
            ResponsesApiRequest.serializer(),
            ResponsesApiRequest(model, emptyList(), reasoning = translated),
        ).jsonObject.getValue("reasoning").jsonObject
        assertEquals(JsonPrimitive("disabled"), encoded["effort"])
        for (effort in listOf(
            ReasoningEffort.None, ReasoningEffort.Minimal, ReasoningEffort.Low,
            ReasoningEffort.Medium, ReasoningEffort.High, ReasoningEffort.XHigh, ReasoningEffort.Max,
        )) {
            assertEquals(effort, effort.toOpenAiRequestEffort())
        }
    }
}
