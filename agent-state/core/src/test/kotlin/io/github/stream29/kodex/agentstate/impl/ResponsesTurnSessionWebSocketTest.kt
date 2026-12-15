package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmTurnSession
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ResponsesProviderProtocol
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.openai.CodexResponsesClientMetadata
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.OpenAiVerbosity
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.OpenAiAttemptObservation
import io.github.stream29.kodex.openai.client.OpenAiAttemptResult
import io.github.stream29.kodex.openai.client.OpenAiAttemptStage
import io.github.stream29.kodex.openai.client.OpenAiCallObservation
import io.github.stream29.kodex.openai.client.OpenAiCallOutcome
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiClientConfig
import io.github.stream29.kodex.openai.client.OpenAiClientRetryConfig
import io.github.stream29.kodex.openai.client.OpenAiCompressionEndpoint
import io.github.stream29.kodex.openai.client.OpenAiRequestShape
import io.github.stream29.kodex.openai.client.OpenAiTransportObserver
import io.github.stream29.kodex.openai.client.OpenAiWebSocketUnknownOutcomeException
import io.github.stream29.kodex.openai.client.test.InMemoryOpenAiAuthStore
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.StringPropertyDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Inflater
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val StateWsToken = "sk-proj-state-ws-v2-token-123456"
private const val StateWsAccountId = "acct_state_ws_01"
private const val StateWsTurnState = "ts-state-ws-turn-state-9988"
private const val StateWsAcceptGuid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

private val noStateWsRetry = OpenAiClientRetryConfig(
    maxRetries = 0,
    baseDelayMillis = 1,
    maxDelayMillis = 1,
    randomizationMillis = 0,
)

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
            serviceTier = ServiceTier.Default,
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
    }

    test("mergeCompletedOutputs rejects index gaps, conflicts, unprojected items, and unencrypted reasoning for baseline") {
        val msg = ResponseItem.Message(
            id = ResponseItemId("m1"),
            role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("ok")),
            phase = MessagePhase.FinalAnswer,
        )
        val encryptedReasoning = ResponseItem.Reasoning(id = ResponseItemId("rs_1"), encryptedContent = "enc_ok")
        val plainReasoning = ResponseItem.Reasoning(id = ResponseItemId("rs_plain"), encryptedContent = null)

        val aligned = mergeCompletedOutputs(mapOf(0L to encryptedReasoning, 1L to msg), listOf(encryptedReasoning, msg), false)
        assertEquals(listOf(encryptedReasoning, msg), aligned.baselineItems)

        val alignedFromDoneOnly = mergeCompletedOutputs(mapOf(0L to msg), emptyList(), false)
        assertEquals(listOf(msg), alignedFromDoneOnly.baselineItems)

        // Gap in done indices -> baseline discarded
        assertNull(mergeCompletedOutputs(mapOf(1L to msg), emptyList(), false).baselineItems)
        // Conflict between done and completed.output -> baseline discarded
        assertNull(mergeCompletedOutputs(mapOf(0L to msg), listOf(msg.copy(id = ResponseItemId("m2"))), false).baselineItems)
        // Output conflict flag -> baseline discarded
        assertNull(mergeCompletedOutputs(mapOf(0L to msg), listOf(msg), true).baselineItems)
        // Dropped non-HistoryItem -> baseline discarded
        assertNull(mergeCompletedOutputs(emptyMap(), listOf(msg, ResponseItem.Other), false).baselineItems)
        // Unencrypted reasoning (dropped by ModelHistoryProjection) -> baseline discarded
        assertNull(mergeCompletedOutputs(emptyMap(), listOf(plainReasoning, msg), false).baselineItems)
    }
}

val responsesTurnSessionWebSocketTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("multi-step tool round-trips reuse one WS socket across fresh ResponsesLlmProvider instances, shrink bytes, and never write WS ID to storage") {
        val args1 = UpdatePlanArgs(plan = listOf(PlanItemArg("Step 1", StepStatus.InProgress)))
        val args2 = UpdatePlanArgs(plan = listOf(PlanItemArg("Step 1", StepStatus.Completed), PlanItemArg("Step 2", StepStatus.InProgress)))
        val args1Json = Json.encodeToString(UpdatePlanArgs.serializer(), args1)
        val args2Json = Json.encodeToString(UpdatePlanArgs.serializer(), args2)

        val server = StateLoopbackServer(
            handshakeResponseHeaders = mapOf("x-codex-turn-state" to StateWsTurnState),
            onWsRequest = { ctx, _ ->
                when (ctx.requestIndex) {
                    1 -> {
                        ctx.sendText("""{"type":"codex.rate_limits","rate_limits":{"primary":{"used_percent":5.0}}}""")
                        ctx.sendText("""{"type":"response.created","response":{"id":"resp_step_1"}}""")
                        val reasoning = ResponseItem.Reasoning(id = ResponseItemId("rs_1"), encryptedContent = "enc_rs_1")
                        val commentary = ResponseItem.Message(
                            id = ResponseItemId("msg_c1"),
                            role = MessageRole.Assistant,
                            content = listOf(ContentItem.OutputText("calling plan 1")),
                            phase = MessagePhase.Commentary,
                        )
                        val call1 = ResponseItem.FunctionCall(
                            id = ResponseItemId("fc_1"),
                            name = "update_plan",
                            arguments = args1Json,
                            callId = "call_1",
                        )
                        ctx.sendOutputItemDone(0, reasoning)
                        ctx.sendOutputItemDone(1, commentary)
                        ctx.sendOutputItemDone(2, call1)
                        ctx.sendCompleted("resp_step_1", listOf(reasoning, commentary, call1), endTurn = false)
                    }
                    2 -> {
                        ctx.sendText("""{"type":"response.created","response":{"id":"resp_step_2"}}""")
                        val call2 = ResponseItem.FunctionCall(
                            id = ResponseItemId("fc_2"),
                            name = "update_plan",
                            arguments = args2Json,
                            callId = "call_2",
                        )
                        ctx.sendOutputItemDone(0, call2)
                        ctx.sendCompleted("resp_step_2", listOf(call2), endTurn = false)
                    }
                    else -> {
                        ctx.sendText("""{"type":"response.created","response":{"id":"resp_step_3"}}""")
                        val finalMsg = ResponseItem.Message(
                            id = ResponseItemId("msg_final"),
                            role = MessageRole.Assistant,
                            content = listOf(ContentItem.OutputText("all steps done")),
                            phase = MessagePhase.FinalAnswer,
                        )
                        ctx.sendOutputItemDone(0, finalMsg)
                        ctx.sendCompleted("resp_step_3", listOf(finalMsg), endTurn = true)
                    }
                }
            },
        )
        try {
            val baseUrl = "${server.baseUrl}/backend-api/codex"
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
            val observer = StateRecordingTransportObserver()
            OpenAiClient(
                authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState(StateWsToken, StateWsAccountId)),
                config = OpenAiClientConfig(
                    baseUrl = baseUrl,
                    retry = noStateWsRetry,
                    responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                ),
                transportObserver = observer,
            ).use { client ->
                val storage = InMemoryKodexAgentStorage(
                    testResponsesSettings(model = OpenAiModelId("gpt-6.2-sol")).copy(instructions = "follow rules"),
                )
                val baseHost = TestProviderHost(storage).also { it.acquire() }
                val firstMarker = "FIRST-STEP-UNIQUE-MARKER-8822 " + "long-history-padding ".repeat(60)
                baseHost.appendCommits(StableUserMessage(listOf(ContentItem.InputText(firstMarker))))

                val resolver: suspend (String) -> ProviderExecutionTarget = { id ->
                    ProviderExecutionTarget(
                        providerId = id,
                        target = ProviderTarget(baseUrl, StateWsToken, StateWsAccountId),
                        compactionMode = ResponsesCompactionMode.RemoteV2,
                        protocol = ResponsesProviderProtocol.ChatGptOAuth,
                    )
                }

                TurnSessionTestHost(baseHost).use { host ->
                    // Step 1: brand-new provider instance
                    val p1 = testResponsesProvider(client, providerResolver = resolver)
                    assertEquals(RequestFinish.Continue, withTimeout(10.seconds) { p1.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource) })
                    p1.completeToolCall(host, StablePlanUpdate("call_1", ResponseItemId("fc_1"), args1, StablePlanUpdateResult.Success))

                    // Step 2: BRAND NEW ResponsesLlmProvider instance reusing Turn host session!
                    val p2 = testResponsesProvider(client, providerResolver = resolver)
                    assertEquals(RequestFinish.Continue, withTimeout(10.seconds) { p2.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource) })
                    p2.completeToolCall(host, StablePlanUpdate("call_2", ResponseItemId("fc_2"), args2, StablePlanUpdateResult.Success))

                    // Step 3: third BRAND NEW ResponsesLlmProvider instance!
                    val p3 = testResponsesProvider(client, providerResolver = resolver)
                    assertEquals(RequestFinish.Finish, withTimeout(10.seconds) { p3.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource) })
                }

                // Single WS handshake across all 3 steps, zero HTTP SSE POSTs.
                assertEquals(1, server.wsHandshakes.size)
                assertEquals(0, server.httpPosts.size)
                assertEquals(3, server.wsFrames.size)

                val f1 = server.wsFrames[0]
                val f2 = server.wsFrames[1]
                val f3 = server.wsFrames[2]

                val j1 = OpenAiJsonCodec.parseToJsonElement(f1.decodedText).jsonObject
                val j2 = OpenAiJsonCodec.parseToJsonElement(f2.decodedText).jsonObject
                val j3 = OpenAiJsonCodec.parseToJsonElement(f3.decodedText).jsonObject

                assertEquals(JsonPrimitive("response.create"), j1["type"])
                assertFalse("previous_response_id" in j1)
                assertTrue(f1.decodedText.contains("FIRST-STEP-UNIQUE-MARKER-8822"))

                assertEquals(JsonPrimitive("resp_step_1"), j2["previous_response_id"])
                assertEquals(JsonPrimitive("follow rules"), j2["instructions"])
                assertEquals(1, j2["input"]?.jsonArray?.size)
                assertEquals(JsonPrimitive("function_call_output"), j2["input"]?.jsonArray?.single()?.jsonObject?.get("type"))
                assertFalse(f2.decodedText.contains("FIRST-STEP-UNIQUE-MARKER-8822"))
                assertTrue(f2.decodedUtf8Bytes.size < f1.decodedUtf8Bytes.size)

                assertEquals(JsonPrimitive("resp_step_2"), j3["previous_response_id"])
                assertEquals(1, j3["input"]?.jsonArray?.size)
                assertFalse(f3.decodedText.contains("FIRST-STEP-UNIQUE-MARKER-8822"))
                assertTrue(f3.decodedUtf8Bytes.size < f1.decodedUtf8Bytes.size)

                // Telemetry confirms incremental bytes < full bytes on steps 2 and 3.
                assertEquals(3, observer.attempts.size)
                assertEquals("ws_v2", observer.attempts[0].transport)
                assertEquals("full", observer.attempts[0].requestMode)
                assertEquals("incremental", observer.attempts[1].requestMode)
                assertTrue(requireNotNull(observer.attempts[1].requestRawBytes) < requireNotNull(observer.attempts[1].requestFullRawBytes))
                assertEquals("incremental", observer.attempts[2].requestMode)
                assertTrue(requireNotNull(observer.attempts[2].requestRawBytes) < requireNotNull(observer.attempts[2].requestFullRawBytes))

                // Storage MUST NEVER persist WS previousResponseId; turnState path still works.
                val continuations = storage.recordsOf(AgentCommitType.Continuation).filterIsInstance<StableContinuation>()
                assertTrue(continuations.isNotEmpty())
                for (cont in continuations) {
                    val cursor = cont.cursor as ContinuationCursor.Responses
                    assertNull(cursor.previousResponseId, "WS previousResponseId must never be persisted in storage")
                    assertEquals(StateWsTurnState, cursor.turnState)
                }
            }
            waitForStateCondition { server.activeSockets.get() == 0 }
        } finally {
            server.close()
        }
    }

    test("dynamic AgentContextPrefix change, SubagentCompletionRequired appear/disappear, and model change fall back to full and re-anchor") {
        val server = StateLoopbackServer(
            onWsRequest = { ctx, _ ->
                val msg = ResponseItem.Message(
                    id = ResponseItemId("msg_${ctx.requestIndex}"),
                    role = MessageRole.Assistant,
                    content = listOf(ContentItem.OutputText("reply-${ctx.requestIndex}")),
                    phase = MessagePhase.Commentary,
                )
                ctx.sendOutputItemDone(0, msg)
                ctx.sendCompleted("resp_dyn_${ctx.requestIndex}", listOf(msg), endTurn = false)
            },
        )
        try {
            val baseUrl = "${server.baseUrl}/backend-api/codex"
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
            OpenAiClient(
                authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState(StateWsToken, StateWsAccountId)),
                config = OpenAiClientConfig(
                    baseUrl = baseUrl,
                    retry = noStateWsRetry,
                    responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                ),
            ).use { client ->
                val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("gpt-6.2-sol")))
                val baseHost = TestProviderHost(storage).also { it.acquire() }
                baseHost.appendCommits(testUserMessage("start"))

                val dynamicDoc = AtomicReference("DOC-V1")
                val dynamicPrefix = AgentContextPrefixSource { settings, _ ->
                    AgentContextPrefix(
                        cwd = settings.cwd.path,
                        agentMd = AgentsMdInstructions(
                            globalInstructions = listOf(AgentsMdInstruction(Path("/AGENTS.md"), dynamicDoc.get())),
                        ),
                        requestUserInputMode = settings.requestUserInputMode,
                    )
                }
                val resolver: suspend (String) -> ProviderExecutionTarget = { id ->
                    ProviderExecutionTarget(
                        providerId = id,
                        target = ProviderTarget(baseUrl, StateWsToken, StateWsAccountId),
                        compactionMode = ResponsesCompactionMode.RemoteV2,
                        protocol = ResponsesProviderProtocol.ChatGptOAuth,
                    )
                }

                TurnSessionTestHost(baseHost).use { host ->
                    val provider = testResponsesProvider(client, providerResolver = resolver)
                    // Step 1: full with DOC-V1
                    provider.requestLlm(host, ProviderTurn(), dynamicPrefix)

                    // Step 2: SubagentCompletionRequired synthetic prompt appears -> incremental with ONLY synthetic prompt!
                    provider.requestLlm(
                        host,
                        ProviderTurn(resumeReason = ResumeReason.SubagentCompletionRequired, beforeInputsIndex = null),
                        dynamicPrefix,
                    )

                    // Step 3: synthetic prompt disappears + user message added -> mismatch -> full (no previous_response_id)!
                    baseHost.appendCommits(testUserMessage("after-reminder"))
                    provider.requestLlm(host, ProviderTurn(), dynamicPrefix)

                    // Step 4: dynamic AgentContextPrefix changes to DOC-V2 -> mismatch -> full (no previous_response_id) and re-anchors!
                    dynamicDoc.set("DOC-V2")
                    baseHost.appendCommits(testUserMessage("with-doc-v2"))
                    provider.requestLlm(host, ProviderTurn(), dynamicPrefix)

                    // Step 5: prefix stays DOC-V2 -> incremental referencing resp_dyn_4!
                    baseHost.appendCommits(testUserMessage("follow-doc-v2"))
                    provider.requestLlm(host, ProviderTurn(), dynamicPrefix)

                    // Step 6: model changes in settings -> full (no previous_response_id)
                    val updatedSettings = storage.getSettingsAt(storage.latestIndex()).withResponses {
                        copy(providerConfig = providerConfig.copy(model = OpenAiModelId("gpt-6.3-pro")))
                    }
                    baseHost.appendCommits(updatedSettings, testUserMessage("after-model-change"))
                    provider.requestLlm(host, ProviderTurn(), dynamicPrefix)
                }

                assertEquals(1, server.wsHandshakes.size)
                assertEquals(6, server.wsFrames.size)
                val frames = server.wsFrames.map { OpenAiJsonCodec.parseToJsonElement(it.decodedText).jsonObject }
                assertFalse("previous_response_id" in frames[0])
                assertEquals(JsonPrimitive("resp_dyn_1"), frames[1]["previous_response_id"])
                assertEquals(1, frames[1]["input"]?.jsonArray?.size)
                assertFalse("previous_response_id" in frames[2], "Disappearing synthetic prompt must send full")
                assertFalse("previous_response_id" in frames[3], "Changed AgentContextPrefix must send full")
                assertEquals(JsonPrimitive("resp_dyn_4"), frames[4]["previous_response_id"], "Should re-anchor on resp_dyn_4")
                assertFalse("previous_response_id" in frames[5], "Changed model must send full")
            }
            waitForStateCondition { server.activeSockets.get() == 0 }
        } finally {
            server.close()
        }
    }

    test("missing continuation errors (previous_response_not_found, invalid_previous_response_id, and exact observed codeless error) auto-recover once with full on same socket; non-matching errors never recover") {
        val matchingShapes = listOf(
            "previous_response_not_found" to """{"type":"response.failed","response":{"id":"r_f","error":{"type":"invalid_request_error","code":"previous_response_not_found","message":"Previous response not found."}}}""",
            "invalid_previous_response_id" to """{"type":"response.failed","response":{"id":"r_f","error":{"type":"invalid_request_error","code":"invalid_previous_response_id","message":"Invalid id."}}}""",
            "observed_codeless" to """{"type":"invalid_request_error","message":"Invalid `previous_response_id`."}""",
        )

        for ((label, errorFrame) in matchingShapes) {
            val server = StateLoopbackServer(
                onWsRequest = { ctx, _ ->
                    when (ctx.requestIndex) {
                        1 -> {
                            val msg = ResponseItem.Message(id = ResponseItemId("m1"), role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("ok1")), phase = MessagePhase.Commentary)
                            ctx.sendOutputItemDone(0, msg)
                            ctx.sendCompleted("resp_chain_1", listOf(msg), endTurn = false)
                        }
                        2 -> ctx.sendText(errorFrame)
                        else -> {
                            val msg = ResponseItem.Message(id = ResponseItemId("m3"), role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("recovered")), phase = MessagePhase.FinalAnswer)
                            ctx.sendOutputItemDone(0, msg)
                            ctx.sendCompleted("resp_recovered", listOf(msg), endTurn = true)
                        }
                    }
                },
            )
            try {
                val baseUrl = "${server.baseUrl}/backend-api/codex"
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
                OpenAiClient(
                    authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState(StateWsToken, StateWsAccountId)),
                    config = OpenAiClientConfig(
                        baseUrl = baseUrl,
                        retry = noStateWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("gpt-6.2-sol")))
                    val baseHost = TestProviderHost(storage).also { it.acquire() }
                    baseHost.appendCommits(testUserMessage("msg-1"))
                    val resolver: suspend (String) -> ProviderExecutionTarget = { id ->
                        ProviderExecutionTarget(
                            providerId = id,
                            target = ProviderTarget(baseUrl, StateWsToken, StateWsAccountId),
                            compactionMode = ResponsesCompactionMode.RemoteV2,
                            protocol = ResponsesProviderProtocol.ChatGptOAuth,
                        )
                    }
                    TurnSessionTestHost(baseHost).use { host ->
                        val provider = testResponsesProvider(client, providerResolver = resolver)
                        provider.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource)
                        baseHost.appendCommits(testUserMessage("msg-2"))
                        assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
                    }
                    assertEquals(1, server.wsHandshakes.size, "$label: healthy socket must be reused for full recovery")
                    assertEquals(3, server.wsFrames.size, "$label: expected initial full + incremental + 1 full recovery")
                    val j2 = OpenAiJsonCodec.parseToJsonElement(server.wsFrames[1].decodedText).jsonObject
                    val j3 = OpenAiJsonCodec.parseToJsonElement(server.wsFrames[2].decodedText).jsonObject
                    assertEquals(JsonPrimitive("resp_chain_1"), j2["previous_response_id"], label)
                    assertFalse("previous_response_id" in j3, "$label: full recovery must omit previous_response_id")
                    assertTrue(
                        storage.recordsOf(AgentCommitType.ContinuationInvalid).filterIsInstance<StableContinuationInvalid>().isEmpty(),
                        "$label: WS recovery must not write StableContinuationInvalid to storage",
                    )
                }
                waitForStateCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }

        // Non-matching codeless errors must NEVER trigger recovery (and repeated error on full retry must not loop).
        val nonMatchingShapes = listOf(
            """{"type":"invalid_request_error","message":"Invalid previous_response_id."}""",
            """{"type":"server_error","message":"Invalid `previous_response_id`."}""",
            """{"type":"invalid_request_error","code":"other_code","message":"Invalid `previous_response_id`."}""",
            """{"type":"invalid_request_error","param":"model","message":"Invalid `previous_response_id`."}""",
        )
        for (badError in nonMatchingShapes) {
            val server = StateLoopbackServer(
                onWsRequest = { ctx, _ ->
                    when (ctx.requestIndex) {
                        1 -> {
                            val msg = ResponseItem.Message(id = ResponseItemId("m1"), role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("ok")), phase = MessagePhase.Commentary)
                            ctx.sendOutputItemDone(0, msg)
                            ctx.sendCompleted("resp_nm_1", listOf(msg), endTurn = false)
                        }
                        else -> ctx.sendText(badError)
                    }
                },
            )
            try {
                val baseUrl = "${server.baseUrl}/backend-api/codex"
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
                OpenAiClient(
                    authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState(StateWsToken, StateWsAccountId)),
                    config = OpenAiClientConfig(
                        baseUrl = baseUrl,
                        retry = noStateWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("gpt-6.2-sol")))
                    val baseHost = TestProviderHost(storage).also { it.acquire() }
                    baseHost.appendCommits(testUserMessage("msg-1"))
                    val resolver: suspend (String) -> ProviderExecutionTarget = { id ->
                        ProviderExecutionTarget(
                            providerId = id,
                            target = ProviderTarget(baseUrl, StateWsToken, StateWsAccountId),
                            compactionMode = ResponsesCompactionMode.RemoteV2,
                            protocol = ResponsesProviderProtocol.ChatGptOAuth,
                        )
                    }
                    TurnSessionTestHost(baseHost).use { host ->
                        val provider = testResponsesProvider(client, providerResolver = resolver)
                        provider.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource)
                        baseHost.appendCommits(testUserMessage("msg-2"))
                        val isServerErr = badError.contains("server_error")
                        assertFailsWith<IllegalStateException> {
                            provider.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource)
                        }
                        if (!isServerErr) {
                            assertEquals(2, server.wsFrames.size, "Non-matching error must not trigger recovery: $badError")
                        }
                    }
                }
                waitForStateCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }
    }

    test("OpenAiWebSocketUnknownOutcomeException never replays or advances baseline, and commit failure discards candidate") {
        // 1. Post-send disconnect -> OpenAiWebSocketUnknownOutcomeException, 0 replay, next call full
        run {
            val server = StateLoopbackServer(
                onWsRequest = { ctx, _ ->
                    when (ctx.requestIndex) {
                        1 -> {
                            val msg = ResponseItem.Message(id = ResponseItemId("m1"), role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("ok1")), phase = MessagePhase.Commentary)
                            ctx.sendOutputItemDone(0, msg)
                            ctx.sendCompleted("resp_u1", listOf(msg), endTurn = false)
                        }
                        2 -> {
                            ctx.sendText("""{"type":"response.created","response":{"id":"resp_drop"}}""")
                            ctx.dropSocket()
                        }
                        else -> {
                            val msg = ResponseItem.Message(id = ResponseItemId("m3"), role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("after-drop")), phase = MessagePhase.FinalAnswer)
                            ctx.sendOutputItemDone(0, msg)
                            ctx.sendCompleted("resp_u3", listOf(msg), endTurn = true)
                        }
                    }
                },
            )
            try {
                val baseUrl = "${server.baseUrl}/backend-api/codex"
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
                OpenAiClient(
                    authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState(StateWsToken, StateWsAccountId)),
                    config = OpenAiClientConfig(
                        baseUrl = baseUrl,
                        retry = noStateWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("gpt-6.2-sol")))
                    val baseHost = TestProviderHost(storage).also { it.acquire() }
                    baseHost.appendCommits(testUserMessage("msg-1"))
                    val resolver: suspend (String) -> ProviderExecutionTarget = { id ->
                        ProviderExecutionTarget(
                            providerId = id,
                            target = ProviderTarget(baseUrl, StateWsToken, StateWsAccountId),
                            compactionMode = ResponsesCompactionMode.RemoteV2,
                            protocol = ResponsesProviderProtocol.ChatGptOAuth,
                        )
                    }
                    TurnSessionTestHost(baseHost).use { host ->
                        val provider = testResponsesProvider(client, providerResolver = resolver)
                        provider.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource)
                        baseHost.appendCommits(testUserMessage("msg-2"))

                        assertFailsWith<OpenAiWebSocketUnknownOutcomeException> {
                            provider.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource)
                        }
                        assertEquals(2, server.wsFrames.size, "Unknown outcome must NEVER auto-replay")
                        assertEquals(0, server.httpPosts.size)

                        // Next independent request opens fresh socket and sends FULL (no previous_response_id)
                        assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
                        assertEquals(3, server.wsFrames.size)
                        val j3 = OpenAiJsonCodec.parseToJsonElement(server.wsFrames[2].decodedText).jsonObject
                        assertFalse("previous_response_id" in j3)
                    }
                }
                waitForStateCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }

        // 2. Commit failure after response.completed must NOT publish baseline
        run {
            val server = StateLoopbackServer(
                onWsRequest = { ctx, _ ->
                    val msg = ResponseItem.Message(id = ResponseItemId("mc_${ctx.requestIndex}"), role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)
                    ctx.sendOutputItemDone(0, msg)
                    ctx.sendCompleted("resp_cf_${ctx.requestIndex}", listOf(msg), endTurn = true)
                },
            )
            try {
                val baseUrl = "${server.baseUrl}/backend-api/codex"
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
                OpenAiClient(
                    authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState(StateWsToken, StateWsAccountId)),
                    config = OpenAiClientConfig(
                        baseUrl = baseUrl,
                        retry = noStateWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("gpt-6.2-sol")))
                    val baseHost = TestProviderHost(storage).also { it.acquire() }
                    baseHost.appendCommits(testUserMessage("commit-test"))
                    val resolver: suspend (String) -> ProviderExecutionTarget = { id ->
                        ProviderExecutionTarget(
                            providerId = id,
                            target = ProviderTarget(baseUrl, StateWsToken, StateWsAccountId),
                            compactionMode = ResponsesCompactionMode.RemoteV2,
                            protocol = ResponsesProviderProtocol.ChatGptOAuth,
                        )
                    }
                    val failAppend = AtomicBoolean(true)
                    TurnSessionTestHost(baseHost).use { turnHost ->
                        val flakyHost = object : ProviderHost by turnHost {
                            override suspend fun append(
                                commits: List<AgentCommit>,
                                patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
                                pendingDrafts: List<PendingToolDraft>?,
                            ): Int {
                                if (failAppend.compareAndSet(true, false)) {
                                    throw IllegalStateException("simulated PG commit failure")
                                }
                                return turnHost.append(commits, patchSettings, pendingDrafts)
                            }
                        }
                        val provider = testResponsesProvider(client, providerResolver = resolver)
                        assertFailsWith<IllegalStateException> {
                            provider.requestLlm(flakyHost, ProviderTurn(), EmptyTestPrefixSource)
                        }
                        // Next request must send FULL (baseline was NOT published!)
                        assertEquals(RequestFinish.Finish, provider.requestLlm(flakyHost, ProviderTurn(), EmptyTestPrefixSource))
                        val j2 = OpenAiJsonCodec.parseToJsonElement(server.wsFrames[1].decodedText).jsonObject
                        assertFalse("previous_response_id" in j2)
                    }
                }
                waitForStateCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }
    }

    test("handshake downgrade (426/404/503/oversize) sticks to SSE for remainder of Turn; CodexApi stays locked to L0 HTTP") {
        val downgradeModes = listOf(
            StateHandshakeBehavior.HttpError(426, """{"error":{"message":"upgrade required"}}"""),
            StateHandshakeBehavior.HttpError(404, "Not Found"),
            StateHandshakeBehavior.HttpError(503, """{"error":{"code":"server_error"}}"""),
            StateHandshakeBehavior.AcceptWithMaxBytes(16L),
        )
        for (mode in downgradeModes) {
            val server = StateLoopbackServer(handshakeBehaviorProvider = { mode })
            try {
                val baseUrl = "${server.baseUrl}/backend-api/codex"
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
                OpenAiClient(
                    authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState(StateWsToken, StateWsAccountId)),
                    config = OpenAiClientConfig(
                        baseUrl = baseUrl,
                        retry = noStateWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("gpt-6.2-sol")))
                    val baseHost = TestProviderHost(storage).also { it.acquire() }
                    baseHost.appendCommits(testUserMessage("step-1"))
                    val resolver: suspend (String) -> ProviderExecutionTarget = { id ->
                        ProviderExecutionTarget(
                            providerId = id,
                            target = ProviderTarget(baseUrl, StateWsToken, StateWsAccountId),
                            compactionMode = ResponsesCompactionMode.RemoteV2,
                            protocol = ResponsesProviderProtocol.ChatGptOAuth,
                        )
                    }
                    TurnSessionTestHost(baseHost).use { host ->
                        val p1 = testResponsesProvider(client, providerResolver = resolver)
                        assertEquals(RequestFinish.Finish, p1.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
                        baseHost.appendCommits(testUserMessage("step-2"))
                        val p2 = testResponsesProvider(client, providerResolver = resolver)
                        assertEquals(RequestFinish.Finish, p2.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
                    }
                    assertEquals(1, server.wsHandshakes.size)
                    assertEquals(0, server.wsFrames.size)
                    assertEquals(2, server.httpPosts.size)
                }
                waitForStateCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }

        // CodexApi protocol stays locked to L0 HTTP SSE even when loopback override enables endpoint
        val relayServer = StateLoopbackServer()
        try {
            val baseUrl = "${relayServer.baseUrl}/v1"
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
            OpenAiClient(
                authStore = null,
                config = OpenAiClientConfig(
                    baseUrl = baseUrl,
                    retry = noStateWsRetry,
                    responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                ),
            ).use { client ->
                val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("gpt-6.2-sol")))
                val baseHost = TestProviderHost(storage).also { it.acquire() }
                baseHost.appendCommits(testUserMessage("codex-api-msg"))
                val resolver: suspend (String) -> ProviderExecutionTarget = { id ->
                    ProviderExecutionTarget(
                        providerId = id,
                        target = ProviderTarget(baseUrl, StateWsToken, chatGptAccountId = null),
                        compactionMode = ResponsesCompactionMode.Disabled,
                        protocol = ResponsesProviderProtocol.CodexApi,
                    )
                }
                TurnSessionTestHost(baseHost).use { host ->
                    val provider = testResponsesProvider(client, providerResolver = resolver)
                    assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
                }
                assertEquals(0, relayServer.wsHandshakes.size)
                assertEquals(1, relayServer.httpPosts.size)
                assertNull(relayServer.httpPosts.single().header("content-encoding"))
                val postJson = OpenAiJsonCodec.parseToJsonElement(relayServer.httpPosts.single().body.decodeToString()).jsonObject
                assertEquals(JsonPrimitive(false), postJson["store"])
                assertFalse("previous_response_id" in postJson)
            }
        } finally {
            relayServer.close()
        }
    }

    test("manual compaction resets active WS socket and subsequent sampling starts fresh full chain on new window") {
        val server = StateLoopbackServer(
            onWsRequest = { ctx, _ ->
                val msg = ResponseItem.Message(
                    id = ResponseItemId("mc_${ctx.requestIndex}"),
                    role = MessageRole.Assistant,
                    content = listOf(ContentItem.OutputText("ok-${ctx.requestIndex}")),
                    phase = MessagePhase.FinalAnswer,
                )
                ctx.sendOutputItemDone(0, msg)
                ctx.sendCompleted("resp_cmp_${ctx.requestIndex}", listOf(msg), endTurn = true)
            },
            httpPostHandler = { _ ->
                """data: {"type":"response.output_text.done","item_id":"sum_1","output_index":0,"content_index":0,"text":"Compacted summary"}""" + "\n\n" +
                    """data: {"type":"response.completed","response":{"id":"resp_sum_1"}}""" + "\n\n"
            },
        )
        try {
            val baseUrl = "${server.baseUrl}/backend-api/codex"
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
            OpenAiClient(
                authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState(StateWsToken, StateWsAccountId)),
                config = OpenAiClientConfig(
                    baseUrl = baseUrl,
                    retry = noStateWsRetry,
                    responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                ),
            ).use { client ->
                val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("gpt-6.2-sol")))
                val baseHost = TestProviderHost(storage).also { it.acquire() }
                baseHost.appendCommits(testUserMessage("before-compact"))
                val resolver: suspend (String) -> ProviderExecutionTarget = { id ->
                    ProviderExecutionTarget(
                        providerId = id,
                        target = ProviderTarget(baseUrl, StateWsToken, StateWsAccountId),
                        compactionMode = ResponsesCompactionMode.LocalSummary(),
                        protocol = ResponsesProviderProtocol.ChatGptOAuth,
                    )
                }
                TurnSessionTestHost(baseHost).use { host ->
                    val provider = testResponsesProvider(client, providerResolver = resolver)
                    assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
                    assertEquals(1, server.wsHandshakes.size)

                    // Manual compaction must close old WS socket before running compaction
                    provider.compact(
                        host = host,
                        prefix = EmptyTestPrefixSource,
                        trigger = CompactionTrigger.Manual,
                        reason = CompactionReason.UserRequested,
                        phase = CompactionPhase.StandaloneTurn,
                    )
                    waitForStateCondition { server.activeSockets.get() == 0 }
                    assertEquals(1, server.httpPosts.size)

                    baseHost.appendCommits(testUserMessage("after-compact"))
                    assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
                    assertEquals(2, server.wsHandshakes.size)
                    val secondCreate = OpenAiJsonCodec.parseToJsonElement(server.wsFrames[1].decodedText).jsonObject
                    assertFalse("previous_response_id" in secondCreate)
                }
            }
            waitForStateCondition { server.activeSockets.get() == 0 }
        } finally {
            server.close()
        }
    }

    test("encrypted compaction self-heal resets WS socket and runs at most once per Turn across provider reconstructions") {
        val wsRequestCount = AtomicInteger(0)
        val server = StateLoopbackServer(
            onWsRequest = { ctx, _ ->
                when (wsRequestCount.incrementAndGet()) {
                    1 -> ctx.sendText(
                        """{"type":"response.failed","response":{"id":"r_enc_1","error":{"type":"invalid_request_error","code":"invalid_encrypted_content","message":"The encrypted content could not be verified."}}}""",
                    )
                    2 -> {
                        val msg = ResponseItem.Message(id = ResponseItemId("m_healed"), role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("healed ok")), phase = MessagePhase.Commentary)
                        ctx.sendOutputItemDone(0, msg)
                        ctx.sendCompleted("resp_healed", listOf(msg), endTurn = false)
                    }
                    else -> ctx.sendText(
                        """{"type":"response.failed","response":{"id":"r_enc_2","error":{"type":"invalid_request_error","code":"invalid_encrypted_content","message":"The encrypted content could not be verified."}}}""",
                    )
                }
            },
            httpPostHandler = { req ->
                val text = req.body.decodeToString()
                // Local summary request returns summary text
                """data: {"type":"response.output_text.done","item_id":"sum_1","output_index":0,"content_index":0,"text":"Plaintext summary of window"}""" + "\n\n" +
                    """data: {"type":"response.completed","response":{"id":"resp_sum_${text.length}"}}""" + "\n\n"
            },
        )
        try {
            val baseUrl = "${server.baseUrl}/backend-api/codex"
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
            OpenAiClient(
                authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState(StateWsToken, StateWsAccountId)),
                config = OpenAiClientConfig(
                    baseUrl = baseUrl,
                    retry = noStateWsRetry,
                    responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                ),
            ).use { client ->
                val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("gpt-6.2-sol")))
                val baseHost = TestProviderHost(storage).also { it.acquire() }
                baseHost.appendCommits(
                    StableContextCompaction(ResponseItemId("cmp_1"), "bad_cipher", emptyList()),
                    testUserMessage("after-compaction"),
                )
                val resolver: suspend (String) -> ProviderExecutionTarget = { id ->
                    ProviderExecutionTarget(
                        providerId = id,
                        target = ProviderTarget(baseUrl, StateWsToken, StateWsAccountId),
                        compactionMode = ResponsesCompactionMode.RemoteV2,
                        protocol = ResponsesProviderProtocol.ChatGptOAuth,
                    )
                }
                TurnSessionTestHost(baseHost).use { host ->
                    // Step 1 triggers self-heal ONCE (resetting old WS socket -> fresh handshake on retry).
                    val p1 = testResponsesProvider(client, providerResolver = resolver)
                    assertEquals(RequestFinish.Continue, p1.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
                    assertEquals(2, server.wsHandshakes.size, "Self-heal must close old socket and re-handshake")
                    assertEquals(1, server.httpPosts.size, "Self-heal runs 1 local summary HTTP call")
                    assertEquals(1, storage.recordsOf(AgentCommitType.SummaryCompaction).filterIsInstance<StableSummaryCompaction>().size)

                    // Inject another encrypted compaction and construct a BRAND NEW ResponsesLlmProvider in the SAME Turn:
                    // Per-Turn self-heal latch must prevent a 2nd self-heal!
                    baseHost.appendCommits(
                        StableContextCompaction(ResponseItemId("cmp_2"), "bad_cipher_2", emptyList()),
                        testUserMessage("step-2"),
                    )
                    val p2 = testResponsesProvider(client, providerResolver = resolver)
                    assertFailsWith<IllegalStateException> {
                        p2.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource)
                    }
                    assertEquals(1, server.httpPosts.size, "Self-heal must NEVER run twice in one Turn across provider rebuilds")
                }
            }
            waitForStateCondition { server.activeSockets.get() == 0 }
        } finally {
            server.close()
        }
    }
}

private class TurnSessionTestHost(
    private val delegate: TestProviderHost,
) : ProviderHost by delegate, AutoCloseable {
    private val lock = Any()
    private var active: AgentLlmTurnSession? = null
    private var closed: Boolean = false

    override fun turnSession(factory: () -> AgentLlmTurnSession?): AgentLlmTurnSession? {
        synchronized(lock) {
            if (closed) return null
            active?.let { return it }
        }
        val created = factory() ?: return null
        val discard = synchronized(lock) {
            if (closed || active != null) {
                created
            } else {
                active = created
                null
            }
        }
        discard?.close()
        return synchronized(lock) { active }
    }

    override fun resetTurnSession() {
        synchronized(lock) { active }?.reset()
    }

    override fun close() {
        val current = synchronized(lock) {
            closed = true
            val existing = active
            active = null
            existing
        }
        current?.close()
    }
}

private class StateRecordingTransportObserver : OpenAiTransportObserver {
    val attempts = CopyOnWriteArrayList<OpenAiAttemptResult>()

    override fun start(request: OpenAiRequestShape): OpenAiCallObservation = object : OpenAiCallObservation {
        override fun startAttempt(number: Int): OpenAiAttemptObservation = object : OpenAiAttemptObservation {
            override fun stage(stage: OpenAiAttemptStage) = Unit
            override fun finish(result: OpenAiAttemptResult) {
                attempts += result
            }
        }

        override fun finish(outcome: OpenAiCallOutcome, usage: TokenUsage?) = Unit
    }
}

private suspend fun waitForStateCondition(timeoutMillis: Long = 5_000L, predicate: () -> Boolean) {
    withTimeout(timeoutMillis) {
        while (!predicate()) {
            delay(15)
        }
    }
}

private sealed interface StateHandshakeBehavior {
    data object Accept : StateHandshakeBehavior
    data class AcceptWithMaxBytes(val maxBytes: Long) : StateHandshakeBehavior
    data class HttpError(val status: Int, val body: String) : StateHandshakeBehavior
}

private class StateCapturedHttpRequest(
    val method: String,
    val path: String,
    val headers: Map<String, List<String>>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]?.firstOrNull()
}

private class StateCapturedWsFrame(
    val decodedUtf8Bytes: ByteArray,
) {
    val decodedText: String get() = decodedUtf8Bytes.decodeToString()
}

private class StateWsContext(
    val requestIndex: Int,
    private val socket: Socket,
    private val output: OutputStream,
) {
    fun sendText(text: String) {
        writeStateServerWsFrame(output, opcode = 0x1, payload = text.encodeToByteArray())
    }

    fun sendOutputItemDone(outputIndex: Long, item: ResponseItem) {
        val itemJson = OpenAiJsonCodec.encodeToString(ResponseItem.serializer(), item)
        sendText("""{"type":"response.output_item.done","output_index":$outputIndex,"item":$itemJson}""")
    }

    fun sendCompleted(responseId: String, outputItems: List<ResponseItem>, endTurn: Boolean) {
        val outputJson = outputItems.joinToString(prefix = "[", postfix = "]") {
            OpenAiJsonCodec.encodeToString(ResponseItem.serializer(), it)
        }
        sendText(
            """{"type":"response.completed","response":{"id":"$responseId","end_turn":$endTurn,"output":$outputJson,"usage":{"input_tokens":50,"output_tokens":10,"total_tokens":60}}}""",
        )
    }

    fun dropSocket() {
        runCatching { socket.close() }
    }
}

private class StateLoopbackServer(
    private val handshakeResponseHeaders: Map<String, String> = emptyMap(),
    private val handshakeBehaviorProvider: () -> StateHandshakeBehavior = { StateHandshakeBehavior.Accept },
    private val onWsRequest: (StateWsContext, StateCapturedWsFrame) -> Unit = { ctx, _ ->
        val msg = ResponseItem.Message(
            id = ResponseItemId("msg_${ctx.requestIndex}"),
            role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("ok-${ctx.requestIndex}")),
            phase = MessagePhase.FinalAnswer,
        )
        ctx.sendOutputItemDone(0, msg)
        ctx.sendCompleted("resp_ws_${ctx.requestIndex}", listOf(msg), endTurn = true)
    },
    private val httpPostHandler: (StateCapturedHttpRequest) -> String = { _ ->
        val msg = ResponseItem.Message(
            id = ResponseItemId("msg_sse"),
            role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("sse-ok")),
            phase = MessagePhase.FinalAnswer,
        )
        val itemJson = OpenAiJsonCodec.encodeToString(ResponseItem.serializer(), msg)
        """data: {"type":"response.output_item.done","output_index":0,"item":$itemJson}""" + "\n\n" +
            """data: {"type":"response.completed","response":{"id":"resp_sse","end_turn":true,"output":[$itemJson]}}""" + "\n\n"
    },
) : AutoCloseable {
    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val closed = AtomicBoolean(false)
    private val requestCounter = AtomicInteger(0)
    private val openSockets = CopyOnWriteArrayList<Socket>()

    val baseUrl: String = "http://127.0.0.1:${serverSocket.localPort}"
    val activeSockets = AtomicInteger(0)
    val wsHandshakes = CopyOnWriteArrayList<StateCapturedHttpRequest>()
    val wsFrames = CopyOnWriteArrayList<StateCapturedWsFrame>()
    val httpPosts = CopyOnWriteArrayList<StateCapturedHttpRequest>()

    init {
        executor.execute {
            while (!closed.get()) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                openSockets += socket
                activeSockets.incrementAndGet()
                executor.execute { handleConnection(socket) }
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val req = readStateHttpRequest(input) ?: return
            val isUpgrade = req.method.equals("GET", ignoreCase = true) &&
                req.header("upgrade")?.equals("websocket", ignoreCase = true) == true
            if (isUpgrade) {
                wsHandshakes += req
                handleWsUpgrade(socket, req, input, output)
            } else {
                httpPosts += req
                val bodyBytes = httpPostHandler(req).encodeToByteArray()
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: text/event-stream\r\n")
                    append("Content-Length: ${bodyBytes.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(header.encodeToByteArray())
                output.write(bodyBytes)
                output.flush()
            }
        } catch (_: Exception) {
            // Peer closed or test terminated.
        } finally {
            openSockets.remove(socket)
            runCatching { socket.close() }
            activeSockets.decrementAndGet()
        }
    }

    private fun handleWsUpgrade(
        socket: Socket,
        req: StateCapturedHttpRequest,
        input: InputStream,
        output: OutputStream,
    ) {
        val behavior = handshakeBehaviorProvider()
        if (behavior is StateHandshakeBehavior.HttpError) {
            val bodyBytes = behavior.body.encodeToByteArray()
            val header = buildString {
                append("HTTP/1.1 ${behavior.status} Error\r\n")
                append("Content-Type: application/json\r\n")
                append("Content-Length: ${bodyBytes.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.encodeToByteArray())
            output.write(bodyBytes)
            output.flush()
            return
        }
        val key = req.header("sec-websocket-key") ?: return
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key.trim() + StateWsAcceptGuid).encodeToByteArray()),
        )
        val deflate = req.header("sec-websocket-extensions").orEmpty().contains("permessage-deflate", ignoreCase = true)
        val extraHeaders = buildMap {
            putAll(handshakeResponseHeaders)
            if (behavior is StateHandshakeBehavior.AcceptWithMaxBytes) {
                put("x-codex-websocket-max-message-bytes", behavior.maxBytes.toString())
            }
        }
        val responseHeader = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: $accept\r\n")
            if (deflate) append("Sec-WebSocket-Extensions: permessage-deflate\r\n")
            for ((k, v) in extraHeaders) append("$k: $v\r\n")
            append("\r\n")
        }
        output.write(responseHeader.encodeToByteArray())
        output.flush()

        val inflater = Inflater(true)
        try {
            while (!closed.get() && !socket.isClosed) {
                val frame = readStateClientWsFrame(input, output, inflater, deflate) ?: break
                wsFrames += frame
                val idx = requestCounter.incrementAndGet()
                onWsRequest(StateWsContext(idx, socket, output), frame)
            }
        } finally {
            inflater.end()
        }
    }

    override fun close() {
        closed.set(true)
        runCatching { serverSocket.close() }
        for (s in openSockets.toList()) runCatching { s.close() }
        executor.shutdownNow()
    }
}

private fun readStateHttpRequest(input: InputStream): StateCapturedHttpRequest? {
    val out = ByteArrayOutputStream()
    var b3 = -1
    var b2 = -1
    var b1 = -1
    while (true) {
        val b = input.read()
        if (b < 0) return null
        out.write(b)
        if (b3 == '\r'.code && b2 == '\n'.code && b1 == '\r'.code && b == '\n'.code) break
        b3 = b2
        b2 = b1
        b1 = b
    }
    val lines = out.toByteArray().decodeToString().split("\r\n")
    val parts = lines.firstOrNull()?.split(' ') ?: return null
    if (parts.size < 2) return null
    val headers = linkedMapOf<String, MutableList<String>>()
    for (line in lines.drop(1)) {
        if (line.isEmpty()) break
        val sep = line.indexOf(':')
        if (sep <= 0) continue
        headers.getOrPut(line.substring(0, sep).trim().lowercase(Locale.ROOT)) { mutableListOf() }
            .add(line.substring(sep + 1).trim())
    }
    val transferEncoding = headers["transfer-encoding"]?.joinToString(",").orEmpty()
    val body = if (transferEncoding.contains("chunked", ignoreCase = true)) {
        readStateChunkedBody(input)
    } else {
        val len = headers["content-length"]?.firstOrNull()?.toIntOrNull() ?: 0
        if (len > 0) readStateExactBytes(input, len) else ByteArray(0)
    }
    return StateCapturedHttpRequest(parts[0], parts[1], headers, body)
}

private fun readStateChunkedBody(input: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    while (true) {
        val lineBuf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return out.toByteArray()
            if (prev == '\r'.code && b == '\n'.code) break
            if (prev != -1) lineBuf.write(prev)
            prev = b
        }
        val size = lineBuf.toByteArray().decodeToString().substringBefore(';').trim().toIntOrNull(16) ?: 0
        if (size == 0) {
            input.read()
            input.read()
            return out.toByteArray()
        }
        out.write(readStateExactBytes(input, size))
        input.read()
        input.read()
    }
}

private fun readStateExactBytes(input: InputStream, count: Int): ByteArray {
    val buf = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val n = input.read(buf, offset, count - offset)
        if (n < 0) break
        offset += n
    }
    return if (offset == count) buf else buf.copyOf(offset)
}

private fun readStateClientWsFrame(
    input: InputStream,
    output: OutputStream,
    inflater: Inflater,
    deflate: Boolean,
): StateCapturedWsFrame? {
    val assembled = ByteArrayOutputStream()
    var firstRsv1 = false
    var started = false
    while (true) {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val fin = (b0 and 0x80) != 0
        val rsv1 = (b0 and 0x40) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        val len7 = b1 and 0x7F
        val payloadLen: Long = when {
            len7 <= 125 -> len7.toLong()
            len7 == 126 -> {
                val hi = input.read()
                val lo = input.read()
                if (hi < 0 || lo < 0) return null
                ((hi shl 8) or lo).toLong()
            }
            else -> {
                var value = 0L
                repeat(8) {
                    val b = input.read()
                    if (b < 0) return null
                    value = (value shl 8) or (b.toLong() and 0xFFL)
                }
                value
            }
        }
        val maskKey = if (masked) readStateExactBytes(input, 4) else null
        val payload = readStateExactBytes(input, payloadLen.toInt())
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        when (opcode) {
            0x8 -> {
                runCatching { writeStateServerWsFrame(output, opcode = 0x8, payload = byteArrayOf(0x03, 0xE8.toByte())) }
                return null
            }
            0x9 -> runCatching { writeStateServerWsFrame(output, opcode = 0xA, payload = payload) }
            0xA -> Unit
            else -> {
                if (!started) {
                    started = true
                    firstRsv1 = rsv1
                }
                assembled.write(payload)
                if (fin) {
                    val raw = assembled.toByteArray()
                    val decoded = if (firstRsv1 && deflate) inflateStateRfc7692(inflater, raw) else raw
                    return StateCapturedWsFrame(decoded)
                }
            }
        }
    }
}

private fun inflateStateRfc7692(inflater: Inflater, compressed: ByteArray): ByteArray {
    val withTrailer = ByteArray(compressed.size + 4)
    compressed.copyInto(withTrailer)
    withTrailer[compressed.size] = 0x00
    withTrailer[compressed.size + 1] = 0x00
    withTrailer[compressed.size + 2] = 0xFF.toByte()
    withTrailer[compressed.size + 3] = 0xFF.toByte()
    inflater.setInput(withTrailer)
    val out = ByteArrayOutputStream()
    val buf = ByteArray(4096)
    while (!inflater.needsInput()) {
        val n = inflater.inflate(buf)
        if (n > 0) out.write(buf, 0, n) else break
    }
    return out.toByteArray()
}

private fun writeStateServerWsFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
    synchronized(output) {
        output.write(0x80 or (opcode and 0x0F))
        val len = payload.size
        when {
            len <= 125 -> output.write(len)
            len <= 65535 -> {
                output.write(126)
                output.write((len ushr 8) and 0xFF)
                output.write(len and 0xFF)
            }
            else -> {
                output.write(127)
                val len64 = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    output.write(((len64 ushr shift) and 0xFFL).toInt())
                }
            }
        }
        output.write(payload)
        output.flush()
    }
}
