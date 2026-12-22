package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.TokenUsage
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

@OptIn(ExperimentalSerializationApi::class)
val responseMeasurementWireTest by testSuite {
    test("positive elapsed nanoseconds and real zero output serialize separately from usage and latency") {
        val response = LlmRequestMeta.Response(
            totalTokens = 30,
            elapsedNanoseconds = 450,
            outputTokens = 0,
            usage = TokenUsage(inputTokens = 30, outputTokens = 0, totalTokens = 30),
            latencyMs = 19,
        )
        val serializer = LlmRequestMeta.Response.serializer()
        val payload = Json.encodeToJsonElement(serializer, response).jsonObject
        assertEquals(JsonPrimitive(450), payload["elapsed_ns"])
        assertEquals(JsonPrimitive(0), payload["output_tokens"])
        assertEquals(JsonPrimitive(19), payload["latency_ms"])
        assertEquals(JsonPrimitive(30), payload["total_tokens"])
        assertEquals(response, Json.decodeFromString(serializer, payload.toString()))
    }

    test("nullable total_tokens round-trips cleanly, decodes legacy numbers, and rejects negative or empty Usage") {
        val compactJson = Json { explicitNulls = false }
        val responseSerializer = LlmRequestMeta.Response.serializer()
        val usageSerializer = LlmRequestMeta.Usage.serializer()

        val unknownTotalResponse = LlmRequestMeta.Response(
            totalTokens = null,
            elapsedNanoseconds = 450,
            outputTokens = 12,
            contextWindowTokens = 128_000L,
        )
        val responseJson = compactJson.encodeToJsonElement(responseSerializer, unknownTotalResponse).jsonObject
        assertFalse("total_tokens" in responseJson)
        assertEquals(unknownTotalResponse, compactJson.decodeFromString(responseSerializer, responseJson.toString()))
        assertNull(compactJson.decodeFromString(responseSerializer, responseJson.toString()).totalTokens)

        val legacyResponse = compactJson.decodeFromString(
            responseSerializer,
            """{"total_tokens":99,"elapsed_ns":100,"output_tokens":7}""",
        )
        assertEquals(99L, legacyResponse.totalTokens)

        val windowOnlyUsage = LlmRequestMeta.Usage(totalTokens = null, contextWindowTokens = 128_000L)
        val usageJson = compactJson.encodeToJsonElement(usageSerializer, windowOnlyUsage).jsonObject
        assertFalse("total_tokens" in usageJson)
        assertEquals(JsonPrimitive(128_000L), usageJson["context_window_tokens"])
        assertEquals(windowOnlyUsage, compactJson.decodeFromString(usageSerializer, usageJson.toString()))

        val legacyUsage = compactJson.decodeFromString(usageSerializer, """{"total_tokens":0}""")
        assertEquals(0L, legacyUsage.totalTokens)

        assertFailsWith<IllegalArgumentException> {
            LlmRequestMeta.Response(totalTokens = -1, elapsedNanoseconds = 5, outputTokens = 1)
        }
        assertFailsWith<IllegalArgumentException> {
            LlmRequestMeta.Usage(totalTokens = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            LlmRequestMeta.Usage(totalTokens = null, contextWindowTokens = null)
        }
    }

    test("an unbackfilled response cannot silently decode into a measured sample") {
        val serializer = LlmRequestMeta.Response.serializer()
        assertFailsWith<MissingFieldException> {
            Json.decodeFromString(serializer, """{"total_tokens":41,"usage":{"input_tokens":40,"output_tokens":1,"total_tokens":41}}""")
        }
        assertFailsWith<IllegalArgumentException> {
            LlmRequestMeta.Response(totalTokens = 41, elapsedNanoseconds = 0, outputTokens = 1)
        }
        assertFailsWith<IllegalArgumentException> {
            LlmRequestMeta.Response(totalTokens = 41, elapsedNanoseconds = 5, outputTokens = -1)
        }
    }
}
