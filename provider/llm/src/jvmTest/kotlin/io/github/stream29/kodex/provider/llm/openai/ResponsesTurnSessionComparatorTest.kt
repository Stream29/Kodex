package io.github.stream29.kodex.provider.llm.openai

import io.github.stream29.kodex.openai.client.contract.mergeCompletedOutputs

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.CodexResponsesClientMetadata
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiVerbosity
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.TextFormat
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.StringPropertyDefinition
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
val responsesTurnSessionComparatorTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("non-input comparator detects every semantic property change and ignores only transport/tracing fields") {
        val toolA = ResponsesApiTool(
            name = "tool_a",
            description = "A",
            parameters = ObjectPropertyDefinition(properties = mapOf("x" to StringPropertyDefinition())),
        )
        val toolB = ResponsesApiTool(
            name = "tool_b",
            description = "B",
            parameters = ObjectPropertyDefinition(properties = mapOf("y" to StringPropertyDefinition())),
        )
        val base = ResponsesApiRequest(
            model = OpenAiModelId("gpt-6.2-sol"),
            input = listOf(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("hi")))),
            instructions = "be brief",
            store = false,
            previousResponseId = null,
            tools = listOf(toolA, toolB),
            toolChoice = ToolChoice.Auto,
            parallelToolCalls = true,
            reasoning = Reasoning(effort = ReasoningEffort.Medium),
            include = setOf(ResponseInclude.ReasoningEncryptedContent),
            serviceTier = null,
            promptCacheKey = "thread-1",
            text = TextControls(verbosity = OpenAiVerbosity.Medium),
            clientMetadata = CodexResponsesClientMetadata(
                installationId = "inst-1",
                sessionId = "sess-1",
                threadId = "thread-1",
                turnId = "turn-1",
                windowId = "win-1",
                turnMetadata = """{"thread_id":"thread-1","window_id":"win-1","request_kind":"turn"}""",
            ),
        )

        assertTrue(responsesRequestNonInputFieldsEqual(base, base.copy(previousResponseId = "resp_ignored")))
        // Input-only changes and default / @EncodeDefault equivalence remain equal.
        assertTrue(
            responsesRequestNonInputFieldsEqual(
                base,
                base.copy(
                    input = base.input + ResponseItem.Message(
                        role = MessageRole.Assistant,
                        content = listOf(ContentItem.OutputText("hello")),
                    ),
                ),
            ),
        )
        val minimalBase = ResponsesApiRequest(
            model = OpenAiModelId("gpt-6.2-sol"),
            input = emptyList(),
        )
        assertTrue(
            responsesRequestNonInputFieldsEqual(
                minimalBase,
                minimalBase.copy(
                    instructions = "",
                    reasoning = Reasoning(),
                    serviceTier = null,
                    text = TextControls(),
                ),
            ),
        )
        // Pure tracing key differences inside turnMetadata are ignored.
        assertTrue(
            responsesRequestNonInputFieldsEqual(
                base,
                base.copy(
                    clientMetadata = requireNotNull(base.clientMetadata).copy(
                        turnMetadata = """{"window_id":"win-1","thread_id":"thread-1","request_kind":"turn","trace_id":"t-2","request_id":"r-2"}""",
                    ),
                ),
            ),
        )

        val mutatedRequests = listOf(
            base.copy(model = OpenAiModelId("gpt-6.3")),
            base.copy(instructions = "be verbose"),
            base.copy(store = true),
            base.copy(tools = listOf(toolB, toolA)),
            base.copy(tools = listOf(toolA)),
            base.copy(toolChoice = ToolChoice.Required),
            base.copy(parallelToolCalls = false),
            base.copy(reasoning = Reasoning(effort = ReasoningEffort.High)),
            base.copy(include = emptySet()),
            base.copy(serviceTier = ServiceTier.Ultrafast),
            base.copy(promptCacheKey = "thread-2"),
            base.copy(text = TextControls(verbosity = OpenAiVerbosity.High)),
            base.copy(clientMetadata = requireNotNull(base.clientMetadata).copy(windowId = "win-2")),
            base.copy(clientMetadata = requireNotNull(base.clientMetadata).copy(turnId = "turn-2")),
            base.copy(clientMetadata = null),
        )
        for (mutated in mutatedRequests) {
            assertFalse(responsesRequestNonInputFieldsEqual(base, mutated), "Expected mismatch for $mutated")
        }
        // Known effort vs Custom effort with identical wireName falls back conservatively.
        assertFalse(
            responsesRequestNonInputFieldsEqual(
                base.copy(reasoning = Reasoning(effort = ReasoningEffort.High)),
                base.copy(reasoning = Reasoning(effort = ReasoningEffort.Custom("high"))),
            ),
        )
        val parsedDecimal = OpenAiJsonCodec.parseToJsonElement("1.00")
        val unquotedDecimal = JsonUnquotedLiteral("1.00")
        assertFalse(
            responsesRequestNonInputFieldsEqual(
                base.copy(text = TextControls(format = TextFormat(name = "f", schema = JsonObject(mapOf("v" to parsedDecimal))))),
                base.copy(text = TextControls(format = TextFormat(name = "f", schema = JsonObject(mapOf("v" to unquotedDecimal))))),
            ),
        )
        assertFalse(
            responsesRequestNonInputFieldsEqual(
                base.copy(
                    tools = listOf(
                        toolA.copy(parameters = ObjectPropertyDefinition(default = parsedDecimal)),
                    ),
                ),
                base.copy(
                    tools = listOf(
                        toolA.copy(parameters = ObjectPropertyDefinition(default = unquotedDecimal)),
                    ),
                ),
            ),
        )
    }

    test("top-level schema descriptor guard matches known wire keys and rejects drift") {
        val requestDescriptor = ResponsesApiRequest.serializer().descriptor
        val metadataDescriptor = CodexResponsesClientMetadata.serializer().descriptor
        assertTrue(descriptorMatchesKnownKeys(requestDescriptor, KnownResponsesRequestWireKeys))
        assertTrue(descriptorMatchesKnownKeys(metadataDescriptor, KnownClientMetadataWireKeys))
        assertFalse(descriptorMatchesKnownKeys(requestDescriptor, KnownResponsesRequestWireKeys + "extra_key"))
        assertFalse(descriptorMatchesKnownKeys(requestDescriptor, KnownResponsesRequestWireKeys - "stream"))
        assertFalse(descriptorMatchesKnownKeys(metadataDescriptor, (KnownClientMetadataWireKeys - "turn_id") + "turnId"))
        assertFalse(descriptorMatchesKnownKeys(JsonPrimitive.serializer().descriptor, KnownResponsesRequestWireKeys))
        assertFalse(descriptorMatchesKnownKeys(ListSerializer(String.serializer()).descriptor, KnownClientMetadataWireKeys))
    }

    test("strict input delta extractor enforces exact I == P ++ O ++ D with non-empty D and opaque equality") {
        val p0 = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("u1")))
        val o0 = ResponseItem.Reasoning(id = ResponseItemId("rs_1"), encryptedContent = "cipher_1")
        val o1 = ResponseItem.FunctionCall(id = ResponseItemId("fc_1"), name = "update_plan", arguments = """{"plan":[]}""", callId = "call_1")
        val d0 = ResponseItem.FunctionCallOutput(callId = "call_1", output = FunctionCallOutputPayload.fromText("Plan updated"))

        assertEquals(listOf(d0), extractStrictIncrementalDelta(listOf(p0), listOf(o0, o1), listOf(p0, o0, o1, d0)))
        // Empty delta D -> null (forces full)
        assertNull(extractStrictIncrementalDelta(listOf(p0), listOf(o0, o1), listOf(p0, o0, o1)))
        // Shortened input -> null
        assertNull(extractStrictIncrementalDelta(listOf(p0), listOf(o0, o1), listOf(p0, o0)))
        // Opaque encrypted reasoning changed -> null
        assertNull(
            extractStrictIncrementalDelta(
                listOf(p0),
                listOf(o0, o1),
                listOf(p0, o0.copy(encryptedContent = "cipher_2"), o1, d0),
            ),
        )
        // Tool call arguments or callId mismatch -> null
        assertNull(
            extractStrictIncrementalDelta(
                listOf(p0),
                listOf(o0, o1),
                listOf(p0, o0, o1.copy(callId = "call_other"), d0),
            ),
        )
        // ResponseItem.Other never matches
        assertNull(extractStrictIncrementalDelta(listOf(ResponseItem.Other), emptyList(), listOf(ResponseItem.Other, d0)))

        val msgNoPhase = ResponseItem.Message(
            id = ResponseItemId("m1"),
            role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("ok")),
            phase = null,
        )
        val msgCommentary = msgNoPhase.copy(phase = MessagePhase.Commentary)
        val msgFinal = msgNoPhase.copy(phase = MessagePhase.FinalAnswer)
        val blankAssistant = msgCommentary.copy(
            id = ResponseItemId("m_blank"),
            content = listOf(ContentItem.OutputText("   ")),
        )
        val dUser = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("u2")))

        // Exact phase and order match (including f,O comparator equality and c,O)
        assertEquals(
            listOf(dUser),
            extractStrictIncrementalDelta(listOf(p0), listOf(msgFinal, o0), listOf(p0, msgFinal, o0, dUser)),
        )
        assertEquals(
            listOf(dUser),
            extractStrictIncrementalDelta(listOf(p0), listOf(msgCommentary, o0), listOf(p0, msgCommentary, o0, dUser)),
        )
        // Phase mismatches: A,O vs F,O / C,O and f,O vs C,O -> null
        assertNull(extractStrictIncrementalDelta(listOf(p0), listOf(msgNoPhase, o0), listOf(p0, msgFinal, o0, dUser)))
        assertNull(extractStrictIncrementalDelta(listOf(p0), listOf(msgNoPhase, o0), listOf(p0, msgCommentary, o0, dUser)))
        assertNull(extractStrictIncrementalDelta(listOf(p0), listOf(msgFinal, o0), listOf(p0, msgCommentary, o0, dUser)))
        // Message id mismatch -> null
        assertNull(
            extractStrictIncrementalDelta(
                listOf(p0),
                listOf(msgFinal, o0),
                listOf(p0, msgFinal.copy(id = ResponseItemId("m2")), o0, dUser),
            ),
        )
        // Order mismatch: f,O vs O,f -> null
        assertNull(extractStrictIncrementalDelta(listOf(p0), listOf(msgFinal, o0), listOf(p0, o0, msgFinal, dUser)))
        // Non-empty whitespace-only content participates in strict equality comparison
        assertEquals(
            listOf(dUser),
            extractStrictIncrementalDelta(listOf(p0), listOf(blankAssistant, o0), listOf(p0, blankAssistant, o0, dUser)),
        )
        assertNull(
            extractStrictIncrementalDelta(
                listOf(p0),
                listOf(blankAssistant, o0),
                listOf(p0, blankAssistant.copy(content = listOf(ContentItem.OutputText("  "))), o0, dUser),
            ),
        )
        assertNull(
            extractStrictIncrementalDelta(
                listOf(p0),
                listOf(blankAssistant, o0),
                listOf(p0, blankAssistant.copy(phase = MessagePhase.FinalAnswer), o0, dUser),
            ),
        )
    }

    test("WS output alignment and storage replay reject different loss modes") {
        val msg = ResponseItem.Message(
            id = ResponseItemId("m1"),
            role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("ok")),
            phase = MessagePhase.FinalAnswer,
        )
        val encryptedReasoning = ResponseItem.Reasoning(id = ResponseItemId("rs_1"), encryptedContent = "enc_ok")
        val plainReasoning = ResponseItem.Reasoning(id = ResponseItemId("rs_plain"), encryptedContent = null)

        val items = listOf(encryptedReasoning, msg)
        assertTrue(mergeCompletedOutputs(mapOf(0L to encryptedReasoning, 1L to msg), items).outputAligned)
        val done = mapOf(0L to msg)
        val merged = mergeCompletedOutputs(done, emptyList())
        assertTrue(merged.outputAligned)
        assertEquals(listOf(msg), merged.output)
        assertFalse(mergeCompletedOutputs(mapOf(1L to msg), emptyList()).outputAligned)
        assertFalse(mergeCompletedOutputs(done, listOf(msg.copy(id = ResponseItemId("m2")))).outputAligned)
        assertFalse(mergeCompletedOutputs(done, listOf(msg), true).outputAligned)
        assertFalse(mergeCompletedOutputs(emptyMap(), listOf(msg, ResponseItem.Other)).outputAligned)
        assertTrue(items.canReplayWebSocketBaseline())
        assertFalse(listOf(plainReasoning, msg).canReplayWebSocketBaseline())

        val emptyAssistant = ResponseItem.Message(
            id = ResponseItemId("m_empty"),
            role = MessageRole.Assistant,
            content = emptyList(),
            phase = MessagePhase.Commentary,
        )
        val blankAssistant = emptyAssistant.copy(
            id = ResponseItemId("m_blank"),
            content = listOf(ContentItem.OutputText("   ")),
        )
        assertFalse(listOf(emptyAssistant).canReplayWebSocketBaseline())
        assertFalse(listOf(encryptedReasoning.copy(encryptedContent = "   "), msg).canReplayWebSocketBaseline())
        assertTrue(listOf(blankAssistant, encryptedReasoning).canReplayWebSocketBaseline())
    }
}
