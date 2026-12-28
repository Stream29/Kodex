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
import kotlin.test.assertNull

val serviceTierSerializationTest by testSuite {
    val wireValues = listOf(
        ServiceTier.Fast to "priority",
        ServiceTier.Flex to "flex",
        ServiceTier.Ultrafast to "ultrafast",
    )
    val codecs = listOf(
        OpenAiJsonCodec,
        Json(OpenAiJsonCodec) { encodeDefaults = false },
        Json(OpenAiJsonCodec) { explicitNulls = true },
    )

    test("only special routing has a tier wire value") {
        assertEquals(wireValues.map { it.first }, ServiceTier.entries.toList())
        for ((tier, wireValue) in wireValues) {
            assertEquals(wireValue, tier.requestValue)
            assertEquals("\"$wireValue\"", OpenAiJsonCodec.encodeToString(tier))
            assertEquals(tier, OpenAiJsonCodec.decodeFromString<ServiceTier>("\"$wireValue\""))
        }
    }

    test("responses omit standard routing and preserve every explicit tier") {
        val standard = ResponsesApiRequest(OpenAiModelId("test-model"), emptyList())
        for (codec in codecs) {
            val omitted = codec.encodeToJsonElement(ResponsesApiRequest.serializer(), standard).jsonObject
            assertFalse("service_tier" in omitted)
            assertNull(codec.decodeFromJsonElement(ResponsesApiRequest.serializer(), omitted).serviceTier)
            for ((tier, wireValue) in wireValues) {
                val request = standard.copy(serviceTier = tier)
                val body = codec.encodeToJsonElement(ResponsesApiRequest.serializer(), request).jsonObject
                assertEquals(JsonPrimitive(wireValue), body["service_tier"])
                assertEquals(tier, codec.decodeFromJsonElement(ResponsesApiRequest.serializer(), body).serviceTier)
                assertFalse("x-codex-routing-hint" in body)
                assertFalse("OpenAI-Service-Tier" in body)
            }
        }
    }

    test("provider reported tiers remain nullable open strings without usage") {
        for (actual in listOf("ultrafast", "default", "priority", "flex", "future-tier")) {
            val response = OpenAiJsonCodec.decodeFromString<Response>(
                """{"id":"response","service_tier":"$actual"}""",
            )
            assertEquals(actual, response.serviceTier)
            assertNull(response.usage)
            val encoded = OpenAiJsonCodec.encodeToJsonElement(Response.serializer(), response)
            assertEquals(JsonPrimitive(actual), encoded.jsonObject["service_tier"])
        }
        assertNull(OpenAiJsonCodec.decodeFromString<Response>("""{"id":"response"}""").serviceTier)
    }

    test("unknown request tiers are not silently converted to defaults") {
        for (unknown in listOf("default", "future-tier", "ultra-fast", "ultra")) {
            assertFailsWith<SerializationException> {
                OpenAiJsonCodec.decodeFromString<ServiceTier>("\"$unknown\"")
            }
            assertFailsWith<SerializationException> {
                OpenAiJsonCodec.decodeFromString<ResponsesApiRequest>(
                    """{"model":"test-model","input":[],"service_tier":"$unknown"}""",
                )
            }
        }
    }
}
