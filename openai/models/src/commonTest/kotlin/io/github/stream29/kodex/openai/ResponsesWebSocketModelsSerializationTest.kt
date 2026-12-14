package io.github.stream29.kodex.openai

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.StringPropertyDefinition
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val wsJson: Json = OpenAiJsonCodec

val responsesWebSocketModelsSerializationTest by testSuite {
    test("WS response.create flattens ResponsesApiRequest without response wrapper and omits null previous_response_id") {
        val tool = ResponsesApiTool(
            name = "probe_echo",
            description = "Echo test tool",
            parameters = ObjectPropertyDefinition(
                properties = mapOf("tag" to StringPropertyDefinition()),
                required = listOf("tag"),
            ),
        )
        val initialRequest = ResponsesApiRequest(
            model = OpenAiModelId("gpt-6.2-sol"),
            input = listOf(
                ResponseItem.Message(
                    role = MessageRole.User,
                    content = listOf(ContentItem.InputText("hello")),
                ),
            ),
            instructions = "be concise",
            store = false,
            previousResponseId = null,
            tools = listOf(tool),
            toolChoice = ToolChoice.Auto,
            parallelToolCalls = true,
            reasoning = Reasoning(effort = ReasoningEffort.Low),
            include = setOf(ResponseInclude.ReasoningEncryptedContent),
            serviceTier = ServiceTier.Ultrafast,
            promptCacheKey = "thread-1",
            text = TextControls(verbosity = OpenAiVerbosity.High),
            clientMetadata = CodexResponsesClientMetadata(
                installationId = "inst-1",
                sessionId = "sess-1",
                threadId = "thread-1",
                turnId = "turn-1",
                windowId = "window-1",
                turnMetadata = """{"thread_id":"thread-1"}""",
            ),
        )

        val wsInitial: ResponsesWsRequest = ResponsesWsRequest.ResponseCreate(initialRequest)
        val encodedText = wsJson.encodeToString(ResponsesWsRequest.serializer(), wsInitial)
        val encoded = wsJson.parseToJsonElement(encodedText).jsonObject
        val httpEncoded = wsJson.encodeToJsonElement(ResponsesApiRequest.serializer(), initialRequest).jsonObject

        assertEquals(JsonPrimitive("response.create"), encoded["type"])
        assertFalse("response" in encoded)
        assertFalse("previous_response_id" in encoded)
        assertEquals(httpEncoded, JsonObject(encoded - "type"))
        assertEquals(JsonPrimitive("gpt-6.2-sol"), encoded["model"])
        assertEquals(JsonPrimitive(false), encoded["store"])
        assertEquals(JsonPrimitive(true), encoded["stream"])
        assertEquals(JsonPrimitive("be concise"), encoded["instructions"])
        assertEquals(JsonPrimitive("ultrafast"), encoded["service_tier"])
        assertEquals(1, encoded["tools"]?.jsonArray?.size)
        assertEquals(wsInitial, wsJson.decodeFromString(ResponsesWsRequest.serializer(), encodedText))

        // Even with explicitNulls = true, null previous_response_id is still omitted on the wire.
        val explicitNullsJson = Json(wsJson) { explicitNulls = true }
        val encodedWithExplicitNulls = explicitNullsJson
            .encodeToJsonElement(ResponsesWsRequest.serializer(), wsInitial)
            .jsonObject
        assertFalse("previous_response_id" in encodedWithExplicitNulls)

        val incrementalRequest = initialRequest.copy(
            previousResponseId = "resp_prev_1",
            input = listOf(
                ResponseItem.FunctionCallOutput(
                    callId = "call_1",
                    output = FunctionCallOutputPayload.fromText("ok"),
                ),
            ),
        )
        val wsIncremental: ResponsesWsRequest = ResponsesWsRequest.ResponseCreate(incrementalRequest)
        val incrementalText = wsJson.encodeToString(ResponsesWsRequest.serializer(), wsIncremental)
        val incrementalEncoded = wsJson.parseToJsonElement(incrementalText).jsonObject

        assertEquals(JsonPrimitive("response.create"), incrementalEncoded["type"])
        assertFalse("response" in incrementalEncoded)
        assertEquals(JsonPrimitive("resp_prev_1"), incrementalEncoded["previous_response_id"])
        assertEquals(JsonPrimitive("be concise"), incrementalEncoded["instructions"])
        assertEquals(1, incrementalEncoded["tools"]?.jsonArray?.size)
        assertEquals(1, incrementalEncoded["input"]?.jsonArray?.size)
        assertEquals(
            JsonPrimitive("function_call_output"),
            incrementalEncoded["input"]?.jsonArray?.single()?.jsonObject?.get("type"),
        )
        assertEquals(wsIncremental, wsJson.decodeFromString(ResponsesWsRequest.serializer(), incrementalText))
    }

    test("WS response.create decoding rejects non-create types and nested response wrappers") {
        assertFailsWith<SerializationException> {
            wsJson.decodeFromString(
                ResponsesWsRequest.serializer(),
                """{"type":"response.cancel","model":"m","input":[]}""",
            )
        }
        assertFailsWith<SerializationException> {
            wsJson.decodeFromString(
                ResponsesWsRequest.serializer(),
                """{"type":"response.create","response":{"model":"m","input":[]}}""",
            )
        }
        assertFailsWith<SerializationException> {
            wsJson.decodeFromString(
                ResponsesWsRequest.serializer(),
                """{"model":"m","input":[]}""",
            )
        }
    }

    test("extension events decode without failing and stay non-error non-terminal") {
        val rateLimits = assertIs<ResponsesStreamEvent.Other>(
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                """{"type":"codex.rate_limits","rate_limits":{"primary":{"used_percent":12.5}}}""",
            ),
        )
        assertEquals(JsonPrimitive("codex.rate_limits"), rateLimits.payload.jsonObject["type"])

        val codexMetadata = assertIs<ResponsesStreamEvent.Other>(
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                """{"type":"codex.response.metadata","headers":{"x-models-etag":"etag_1"}}""",
            ),
        )
        assertEquals(JsonPrimitive("codex.response.metadata"), codexMetadata.payload.jsonObject["type"])

        val responseMetadata = assertIs<ResponsesStreamEvent.Metadata>(
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                """{"type":"response.metadata","response_id":"resp_meta_1","headers":{"x-codex-turn-state":"ts_1"}}""",
            ),
        )
        assertEquals("resp_meta_1", responseMetadata.responseId)

        val timing = assertIs<ResponsesStreamEvent.Other>(
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                """{"type":"responsesapi.websocket_timing","timing_metrics":{"engine_service_total_ms":457}}""",
            ),
        )
        assertEquals(JsonPrimitive("responsesapi.websocket_timing"), timing.payload.jsonObject["type"])

        val futureExt = assertIs<ResponsesStreamEvent.Other>(
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                """{"type":"codex.future_extension","opaque":{"nested":true}}""",
            ),
        )
        assertEquals(JsonPrimitive("codex.future_extension"), futureExt.payload.jsonObject["type"])
    }

    test("top-level and nested error events are recognized ahead of Other fallback alongside failed and incomplete") {
        val observedTopLevel = assertIs<ResponsesStreamEvent.Error>(
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                """{"type":"invalid_request_error","message":"Invalid `previous_response_id`."}""",
            ),
        )
        assertEquals("invalid_request_error", observedTopLevel.error.type)
        assertEquals("Invalid `previous_response_id`.", observedTopLevel.error.message)
        assertNull(observedTopLevel.error.code)
        assertNull(observedTopLevel.error.param)
        assertNull(observedTopLevel.status)

        val wrappedError = assertIs<ResponsesStreamEvent.Error>(
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                """{"type":"error","status":429,"response_id":"resp_err_1","error":{"type":"usage_limit_reached","code":"usage_limit_reached","message":"Quota reached","param":"tier"},"headers":{"retry-after":"12"}}""",
            ),
        )
        assertEquals(429, wrappedError.status)
        assertEquals("resp_err_1", wrappedError.responseId)
        assertEquals("usage_limit_reached", wrappedError.error.type)
        assertEquals("usage_limit_reached", wrappedError.error.code)
        assertEquals("Quota reached", wrappedError.error.message)
        assertEquals("tier", wrappedError.error.param)
        assertEquals(JsonPrimitive("12"), wrappedError.headers?.get("retry-after"))
        assertEquals(
            wrappedError,
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                wsJson.encodeToString(ResponsesStreamEvent.serializer(), wrappedError),
            ),
        )

        val flatTypedError = assertIs<ResponsesStreamEvent.Error>(
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                """{"type":"error","code":"content_policy_violation","message":"blocked"}""",
            ),
        )
        assertEquals("content_policy_violation", flatTypedError.error.code)
        assertEquals("blocked", flatTypedError.error.message)
        assertNull(flatTypedError.error.type)

        val nestedWithoutTopType = assertIs<ResponsesStreamEvent.Error>(
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                """{"error":{"type":"invalid_request_error","code":"invalid_previous_response_id","param":"previous_response_id","message":"bad id"}}""",
            ),
        )
        assertEquals("invalid_request_error", nestedWithoutTopType.error.type)
        assertEquals("invalid_previous_response_id", nestedWithoutTopType.error.code)
        assertEquals("previous_response_id", nestedWithoutTopType.error.param)
        assertEquals("bad id", nestedWithoutTopType.error.message)

        val failed = assertIs<ResponsesStreamEvent.Failed>(
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                """{"type":"response.failed","response":{"id":"resp_f","error":{"type":"invalid_request_error","code":"previous_response_not_found","param":"previous_response_id","message":"missing"}}}""",
            ),
        )
        assertEquals("resp_f", failed.response.id)
        assertEquals("previous_response_not_found", failed.response.error?.code)
        assertEquals("previous_response_id", failed.response.error?.param)

        val incomplete = assertIs<ResponsesStreamEvent.Incomplete>(
            wsJson.decodeFromString(
                ResponsesStreamEvent.serializer(),
                """{"type":"response.incomplete","response":{"id":"resp_i","incomplete_details":{"reason":"max_output_tokens"}}}""",
            ),
        )
        assertEquals("resp_i", incomplete.response.id)
        assertEquals("max_output_tokens", incomplete.response.incompleteDetails?.reason)

        assertFailsWith<SerializationException> {
            wsJson.decodeFromString(ResponsesStreamEvent.serializer(), """{"unexpected":"no_type_or_error"}""")
        }
    }

    test("observed codeless invalid previous_response_id matcher requires exact type, message, and absent code/param") {
        val exact = OpenAiFailureDiagnostic(
            termination = OpenAiFailureTermination.ResponseFailed,
            errorType = "invalid_request_error",
            errorMessage = "Invalid `previous_response_id`.",
            errorCode = null,
            errorParam = null,
        )
        assertTrue(exact.isObservedCodelessInvalidPreviousResponseId())

        assertFalse(exact.copy(errorType = "server_error").isObservedCodelessInvalidPreviousResponseId())
        assertFalse(exact.copy(errorType = null).isObservedCodelessInvalidPreviousResponseId())
        assertFalse(exact.copy(errorMessage = "Invalid previous_response_id.").isObservedCodelessInvalidPreviousResponseId())
        assertFalse(exact.copy(errorMessage = "Invalid `previous_response_id`").isObservedCodelessInvalidPreviousResponseId())
        assertFalse(exact.copy(errorMessage = "Invalid `previous_response_id`. Extra").isObservedCodelessInvalidPreviousResponseId())
        assertFalse(exact.copy(errorCode = "some_code").isObservedCodelessInvalidPreviousResponseId())
        assertFalse(exact.copy(errorCode = "").isObservedCodelessInvalidPreviousResponseId())
        assertFalse(exact.copy(errorParam = "previous_response_id").isObservedCodelessInvalidPreviousResponseId())
        assertFalse(exact.copy(errorParam = "").isObservedCodelessInvalidPreviousResponseId())
    }
}
