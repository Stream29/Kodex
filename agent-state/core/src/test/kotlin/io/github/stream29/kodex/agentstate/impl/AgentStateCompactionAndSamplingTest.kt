package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.client.test.withFixtureResponseReadTiming
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.requestuserinput.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.*
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds

val agentStateCompactionAndSamplingTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("compaction lifecycle: context-limit retry, manual group atomicity, recompaction retention, and post-compaction replay") {
        val limitStorage = testStateStorage()
        val limitReqs = mutableListOf<ResponsesApiRequest>()
        val autoCompact = ResponseItem.Compaction(encryptedContent = "auto")
        val limitQ = testUserMessage("Finish.")
        val prior = testAssistantMessage("Earlier work that can be compacted.")
        limitStorage.appendTestCommits(prior)
        withTestExecution(limitStorage, mock = {
            createResponse { req ->
                limitReqs += req
                if (limitReqs.size == 1) flowOf(ResponsesStreamEvent.Failed(FailedResponse(ResponseError("Context limit exceeded.", "context_length_exceeded", "invalid_request_error"))))
                else flowOf(ResponsesStreamEvent.Completed(Response(id = "end", endTurn = true)))
            }
            createRemoteCompactionV2Response { req -> limitReqs += req; RemoteCompactionV2Response(autoCompact, null) }
        }) {
            state.consumeSteer(listOf(limitQ))
            assertEquals(RequestFinish.Finish, request())
        }
        val limitInput = limitQ.toResponseHistoryItems()
        assertEquals(3, limitReqs.size)
        val before = prior.toResponseHistoryItems() + limitInput
        assertEquals(before, limitReqs[0].input.withoutRenderedPrefix())
        assertEquals(before + ResponseItem.CompactionTrigger, limitReqs[1].input)
        assertEquals(limitInput + autoCompact, limitReqs[2].input.withoutRenderedPrefix())
        val limitRetry = assertIs<StableRetry>(limitStorage.recordsOf(AgentCommitType.Retry).single())
        assertEquals(1, limitRetry.attempt)
        assertContains(limitRetry.message, "Context limit exceeded.")
        assertEquals(emptyList(), limitStorage.recordsOf(AgentCommitType.Error))

        for (usage in listOf(null, TokenUsage(10, 1, 11))) {
            val s = testStateStorage()
            val native = ResponseItem.Compaction(encryptedContent = "compact")
            val q = testUserMessage("Compact this context.")
            s.appendTestCommits(LlmRequestMeta.Usage(90L))
            withTestExecution(s, mock = {
                createRemoteCompactionV2Response { req ->
                    val cur = s.getSettingsAt(s.currentHead().headIndex)
                    assertEquals(cur.codexRequestWindowId(requireNotNull(req.clientMetadata?.threadId)), req.clientMetadata?.windowId)
                    assertEquals(q.toResponseHistoryItems() + ResponseItem.CompactionTrigger, req.input)
                    RemoteCompactionV2Response(native, Response(id = "compact_response", usage = usage))
                }
            }) {
                val userAt = state.consumeSteer(listOf(q))
                val prev = s.getSettingsAt(userAt)
                val compactAt = manualCompact()
                val compact = StableContextCompaction(native.id, native.encryptedContent, listOf(q))
                val next = s.getSettingsAt(compactAt)
                assertEquals(userAt + 1, compactAt)
                assertEquals(listOf(compact, next, LlmRequestMeta.Compaction(0), StableContinuationInvalid("compaction")), s.groupAt(compactAt))
                assertEquals(prev.windowId, next.previousWindowId)
                assertEquals(prev.windowNumber + 1, next.windowNumber)
                assertNotEquals(prev.windowId, next.windowId)
                assertEquals(q.toResponseHistoryItems() + native, s.activeMessageWindowAt(compactAt).flatMap { it.toResponseHistoryItems() })
                assertEquals(AgentState.Resuming, s.testState())
            }
        }

        val reStorage = testStateStorage()
        val reQ = testUserMessage("Retain across both compactions.")
        val plan = StablePlanUpdate("plan-1", arguments = UpdatePlanArgs("Keep the active plan.", listOf(PlanItemArg("Retain clean events.", StepStatus.InProgress))))
        val ask = StableAskUserEvent(AskId(1), RequestUserInputArgs(listOf(RequestUserInputQuestion("scope", "Scope", "Which scope?"))), RequestUserInputResponse(mapOf("scope" to RequestUserInputAnswer(answers = listOf("all")))))
        var compactions = 0
        withTestExecution(reStorage, mock = {
            createRemoteCompactionV2Response { RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "compact-${++compactions}"), null) }
        }) {
            state.consumeSteer(listOf(reQ))
            manualCompact()
            reStorage.appendTestCommits(plan, ask)
            val at = manualCompact()
            val expected = StableContextCompaction(encryptedContent = "compact-2", retainedItems = listOf(reQ, plan, ask))
            assertEquals(expected, reStorage.groupAt(at).first())
            assertEquals(listOf(expected), reStorage.activeMessageWindowAt(at))
        }

        val replayStorage = testStateStorage()
        val beforeQ = testUserMessage("Before.")
        val afterA = testAssistantMessage("After.")
        val cp = ResponseItem.Compaction(encryptedContent = "compact")
        withTestExecution(replayStorage, mock = {
            createRemoteCompactionV2Response { RemoteCompactionV2Response(cp, null) }
            createResponse { req ->
                assertNull(req.previousResponseId)
                assertEquals(beforeQ.toResponseHistoryItems() + cp, req.input.withoutRenderedPrefix())
                flowOf(ResponsesStreamEvent.Completed(Response(id = "r1", output = afterA.toResponseHistoryItems(), endTurn = true)))
            }
        }) {
            val at = state.consumeSteer(listOf(beforeQ))
            val s = replayStorage.getSettingsAt(at)
            replayStorage.appendTestCommits(StableContinuation(ContinuationCursor.Responses(s.responsesRunner.providerConfig.providerId, s.responsesRunner.providerConfig.model, s.cwd, null, "old"), replayStorage.currentHead().revertClock.value))
            val compactAt = manualCompact()
            assertEquals(RequestFinish.Finish, request())
            assertEquals(afterA, replayStorage.groupAt(compactAt + 1).first())
        }
    }

    test("proactive auto-compaction delta estimation: below budget, over budget, and missing-usage delta accumulation") {
        for ((text, expectedEvents) in listOf("short follow-up" to listOf("sample"), "x".repeat(1_200) to listOf("compact", "sample"))) {
            val s = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = 500L))
            s.appendTestCommits(LlmRequestMeta.Response(300L, 1_000_000L, 10L, TokenUsage(290L, 10L, 300L)))
            val events = mutableListOf<String>()
            withTestExecution(s, mock = {
                createRemoteCompactionV2Response { events += "compact"; RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "proactive"), null) }
                createResponse { events += "sample"; flowOf(ResponsesStreamEvent.Completed(Response(id = "ok", endTurn = true))) }
            }) {
                state.consumeSteer(listOf(testUserMessage(text)))
                assertEquals(RequestFinish.Finish, request())
            }
            assertEquals(expectedEvents, events)
        }

        val s = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = 400L))
        s.appendTestCommits(LlmRequestMeta.Response(150L, 1_000_000L, 10L, TokenUsage(140L, 10L, 150L)))
        val events = mutableListOf<String>()
        val bigAssistant = testAssistantMessage("a".repeat(600))
        withTestExecution(s, mock = {
            createRemoteCompactionV2Response { events += "compact"; RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "after-missing-usage"), null) }
            createResponse {
                events += "sample"
                if (events.count { it == "sample" } == 1) {
                    flowOf(
                        ObservedResponseEvent(ResponsesStreamEvent.Created(Response(id = "no_usage"))),
                        ObservedResponseEvent(ResponsesStreamEvent.Completed(Response(id = "no_usage", output = bigAssistant.toResponseHistoryItems(), usage = null, endTurn = true)), ObservedResponseCompletion(500.microseconds, null, null)),
                    ).asObservedWireFlow()
                } else flowOf(ResponsesStreamEvent.Completed(Response(id = "after_compact", endTurn = true)))
            }
        }) {
            state.consumeSteer(listOf(testUserMessage("u".repeat(600))))
            assertEquals(RequestFinish.Finish, request())
            assertEquals(listOf("sample"), events)
            val meta = assertIs<LlmRequestMeta.Response>(s.recordsOf(AgentCommitType.LlmRequestMetaResponse).last())
            assertEquals(150L, meta.totalTokens)
            assertNull(meta.usage)
            state.consumeSteer(listOf(testUserMessage("v".repeat(200))))
            assertEquals(RequestFinish.Finish, request())
            assertEquals(listOf("sample", "compact", "sample"), events)
        }
    }

    test("request controls table and single-group reasoning + answer + timing persistence") {
        for (effort in listOf(ReasoningEffort.Medium, ReasoningEffort.Low)) {
            for (key in listOf(null, "explicit-key")) {
                val storage = InMemoryKodexAgentStorage(testResponsesSettings().withResponses {
                    copy(providerConfig = providerConfig.copy(reasoningEffort = effort), promptCacheKey = key)
                })
                val requests = mutableListOf<ResponsesApiRequest>()
                withTestExecution(storage, mock = {
                    createResponse { req ->
                        requests += req
                        if (requests.size == 1) emptyFlow() else flowOf(ResponsesStreamEvent.Completed(Response(id = "r-${requests.size}", endTurn = false)))
                    }
                    createRemoteCompactionV2Response { req -> requests += req; RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "compact"), null) }
                }) {
                    state.consumeSteer(listOf(testUserMessage("Request controls.")))
                    assertEquals(RequestFinish.Continue, request())
                    assertEquals(RequestFinish.Continue, request())
                    manualCompact()
                    assertEquals(RequestFinish.Continue, request())
                }
                assertEquals(List(5) { null }, requests.map { it.previousResponseId })
                assertTrue(requests.all { !it.store })
                assertEquals(listOf(1), storage.recordsOf(AgentCommitType.Retry).filterIsInstance<StableRetry>().map { it.attempt })
                val thread = requireNotNull(requests.first().clientMetadata?.threadId)
                for (req in requests) {
                    val cm = requireNotNull(req.clientMetadata)
                    val meta = OpenAiJsonCodec.decodeFromString(CodexResponsesMetadata.serializer(), cm.turnMetadata)
                    assertEquals("user", meta.threadSource)
                    assertEquals("user", meta.turnTrigger)
                    assertEquals(thread, cm.threadId)
                    val expectedKey = key ?: thread
                    assertEquals(expectedKey, req.promptCacheKey)
                    val json = OpenAiJsonCodec.encodeToJsonElement(ResponsesApiRequest.serializer(), req).jsonObject
                    assertEquals(JsonPrimitive(expectedKey), json["prompt_cache_key"])
                    assertEquals(JsonPrimitive(if (effort == ReasoningEffort.Medium) "medium" else "low"), json.getValue("reasoning").jsonObject["effort"])
                }
                assertEquals(1, requests.dropLast(1).map { it.clientMetadata?.windowId }.distinct().size)
                assertNotEquals(requests.first().clientMetadata?.windowId, requests.last().clientMetadata?.windowId)
            }
        }

        val s = testStateStorage()
        val q = testUserMessage("Answer.")
        val reasoning = ResponseItem.Reasoning(ResponseItemId("reasoning_1"), summary = listOf(ReasoningItemReasoningSummary.SummaryText("Thinking")))
        val answer = testAssistantMessage("Done.").copy(id = ResponseItemId("message_1"))
        withTestExecution(s, mock = {
            createResponse { req ->
                assertEquals(q.toResponseHistoryItems(), req.input.withoutRenderedPrefix())
                flowOf(
                    ResponsesStreamEvent.Created(Response(id = "r1")),
                    ResponsesStreamEvent.OutputItemDone(0, reasoning),
                    ResponsesStreamEvent.OutputItemDone(1, answer.toResponseHistoryItems().single()),
                    ResponsesStreamEvent.Completed(Response(id = "r1", usage = TokenUsage(10, 2, 12), endTurn = true)),
                ).withFixtureResponseReadTiming(2.milliseconds)
            }
        }) {
            val before = s.currentMainTrackFrontier().mainTrackIndex
            val at = state.consumeSteer(listOf(q))
            assertEquals(RequestFinish.Finish, request(ProviderTurn(beforeInputsIndex = before)))
            val group = s.groupAt(at + 1)
            assertEquals(listOf(StableReasoning(reasoning), answer), group.take(2))
            val m = assertIs<LlmRequestMeta.Response>(group[2])
            assertEquals(12L, m.totalTokens)
            assertEquals(2_000_000L, m.elapsedNanoseconds)
            assertEquals(2L, m.outputTokens)
            assertEquals(3, group.size)
            assertNull(s.latestActiveContinuation(s.currentHead().revertClock.value, at + 1))
        }
        assertEquals(AgentState.Completed.Success, s.testState())
    }

    test("active sampling stream preview, in-flight CAS + safe-point switch, cancellation, and superseded turn fence") {
        withTimeout(5_000) {
            coroutineScope {
                val s = testStateStorage()
                val ans = testAssistantMessage("hello").copy(id = ResponseItemId("message_1"))
                val item = assertIs<ResponseItem.Message>(ans.toResponseHistoryItems().single())
                val emitted = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                withTestExecution(s, mock = {
                    createResponse {
                        flow {
                            emit(ResponsesStreamEvent.OutputItemAdded(0, item.copy(content = emptyList())))
                            emitted.complete(Unit)
                            release.await()
                            emit(ResponsesStreamEvent.OutputItemDone(0, item))
                            emit(ResponsesStreamEvent.Completed(Response(id = "r1", endTurn = true)))
                        }
                    }
                }) {
                    val at = state.consumeSteer(listOf(testUserMessage("Stream.")))
                    val running = async { request() }
                    try {
                        emitted.await()
                        assertEquals(listOf(AgentStreamEvent.MessageStarted("assistant", phase = MessagePhase.FinalAnswer)), host.streams.single())
                        assertEquals(at, s.currentHead().headIndex)
                    } finally { release.complete(Unit) }
                    assertEquals(RequestFinish.Finish, running.await())
                    assertEquals(AgentStreamEvent.TextReplace("0", "hello"), host.streams.single().last())
                    assertEquals(ans, s.groupAt(at + 1).first())
                }
            }
        }

        withTimeout(5_000) {
            coroutineScope {
                val s = testStateStorage()
                val updatedModel = OpenAiModelId("updated-model")
                val models = mutableListOf<OpenAiModelId>()
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val secondAns = testAssistantMessage("Second.")
                withTestExecution(s, mock = {
                    createResponse { req ->
                        models += req.model
                        if (models.size == 1) flow {
                            started.complete(Unit); release.await()
                            emit(ResponsesStreamEvent.OutputItemDone(0, testAssistantMessage("Stale.").toResponseHistoryItems().single()))
                            emit(ResponsesStreamEvent.Completed(Response(id = "r1", endTurn = true)))
                        } else flowOf(ResponsesStreamEvent.Completed(Response(id = "r2", output = secondAns.toResponseHistoryItems())))
                    }
                }) {
                    val at = state.consumeSteer(listOf(testUserMessage("Initial model.")))
                    val initial = s.getSettingsAt(at)
                    val updated = initial.copy(name = "Updated while active")
                    val first = async { runCatching { request() } }
                    try {
                        started.await()
                        assertTrue(state.compareAndSetSettings(initial, updated))
                        assertFalse(first.isCompleted)
                    } finally { release.complete(Unit) }
                    assertEquals(RequestFinish.Finish, first.await().getOrThrow())
                    val binding = updated.responsesRunner.providerConfig.copy(model = updatedModel)
                    val switched = assertIs<SwitchLlmResult.Applied>(state.switchLlm(SwitchLlmRequest(updated.cwd, binding, s.currentHead().revertClock), provider.switchCodec))
                    assertEquals(RequestFinish.Finish, request())
                    assertEquals(secondAns, s.groupAt(switched.commitIndex + 1).first())
                }
                assertEquals(listOf(OpenAiModelId("test-model"), updatedModel), models)
            }
        }

        withTimeout(5_000) {
            coroutineScope {
                val s = testStateStorage()
                val emitted = CompletableDeferred<Unit>()
                withTestExecution(s, mock = {
                    createResponse { flow { emit(ResponsesStreamEvent.OutputItemDone(0, testAssistantMessage("Not durable.").toResponseHistoryItems().single())); emitted.complete(Unit); awaitCancellation() } }
                }) {
                    val at = state.consumeSteer(listOf(testUserMessage("Cancel.")))
                    val running = async { request() }
                    emitted.await()
                    val initial = s.getSettingsAt(at)
                    val updated = initial.copy(name = "Updated while active")
                    try { assertTrue(state.compareAndSetSettings(initial, updated)) } finally { running.cancelAndJoin() }
                    assertTrue(running.isCancelled)
                    assertEquals(at + 1, s.currentHead().headIndex)
                    assertEquals(listOf(updated), s.groupAt(at + 1))
                }
            }
        }

        withTimeout(5_000) {
            coroutineScope {
                val s = testStateStorage()
                val call = testFunctionCall("echo", "call_blocks_next_request")
                val emitted = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                var reqCount = 0
                mockOpenAiClient {
                    createResponse {
                        if (++reqCount == 1) flow { emit(ResponsesStreamEvent.OutputItemDone(0, call)); emitted.complete(Unit); release.await(); emit(ResponsesStreamEvent.Completed(Response(id = "old", endTurn = false))) }
                        else flowOf(ResponsesStreamEvent.Completed(Response(id = "new", endTurn = true)))
                    }
                }.use { client ->
                    val old = testResponsesExecution(client, s)
                    val at = old.state.consumeSteer(listOf(testUserMessage("Run one request.")))
                    val first = async { runCatching { old.request() } }
                    val replacement = try {
                        emitted.await()
                        testResponsesExecution(client, s).also { assertFailsWith<IllegalStateException> { old.request() }; assertEquals(1, reqCount) }
                    } finally { release.complete(Unit) }
                    assertIs<IllegalStateException>(first.await().exceptionOrNull())
                    assertEquals(at, s.currentHead().headIndex)
                    assertEquals(RequestFinish.Finish, replacement.request())
                    assertEquals(2, reqCount)
                    assertEquals(emptyList(), s.recordsOf(AgentCommitType.UnstableSnapshot))
                }
            }
        }
    }

    test("failure and retry classification table: pending exclusion, moderation, 6-retry exhaustion, incomplete, and partial missing terminal") {
        // 1. Model input excludes pending records; nonretryable Failed preserves diagnostic without Retry/Error.
        val s1 = testStateStorage()
        val q1 = testUserMessage("Retry without incomplete tool call.")
        val pending = PendingServerToolSearch(testSearchCall())
        s1.appendTestCommits(q1, UnstableSnapshot(listOf(pending)))
        val failedEv = ResponsesStreamEvent.Failed(FailedResponse(ResponseError("vendor message", "vendor_code", "vendor_type"), id = "resp_failed_fixture"))
        val f1 = withTestExecution(s1, mock = { createResponse { req -> assertEquals(q1.toResponseHistoryItems(), req.input.withoutRenderedPrefix()); flowOf(failedEv) } }) {
            assertFailsWith<IllegalStateException> { request() }
        }
        assertEquals(emptyList(), s1.recordsOf(AgentCommitType.Retry, AgentCommitType.Error))
        for (detail in listOf("ResponseFailed", "vendor_code", "vendor_type", "vendor message", "resp_failed_fixture")) assertContains(requireNotNull(f1.message), detail)
        assertEquals(AgentState.ToolPending(listOf(pending)), s1.testState())
        val d1 = requireNotNull(failedEv.toFailureDiagnostic())
        assertEquals(OpenAiFailureTermination.ResponseFailed, d1.termination)
        assertNull(d1.reason)
        assertEquals("vendor_code", d1.errorCode)

        // 2. Explicit moderation escapes immediately with diagnostic.
        val s2 = testStateStorage()
        var modAttempts = 0
        withTestExecution(s2, mock = {
            createResponse { modAttempts++; flowOf(ResponsesStreamEvent.Failed(FailedResponse(ResponseError("vendor message", "content_policy_violation", "vendor_type")))) }
        }) {
            state.consumeSteer(listOf(testUserMessage("test")))
            val err = assertFailsWith<OpenAiModerationBlockedException> { request() }
            assertEquals("vendor_type", err.failureDiagnostic?.errorType)
            assertEquals("vendor message", err.failureDiagnostic?.errorMessage)
        }
        assertEquals(1, modAttempts)
        assertEquals(emptyList(), s2.recordsOf(AgentCommitType.Retry, AgentCommitType.Error))

        // 3. Retry exhaustion retains last diagnostic, nested transport cause, 1..6 StableRetry, 7 streams, zero partial output, and 6 positive delays.
        val s3 = testStateStorage()
        var retryAttempts = 0
        val recordedDelays = mutableListOf<Long>()
        val root = java.io.EOFException("peer closed during read")
        val diag3 = OpenAiFailureDiagnostic(OpenAiFailureTermination.TransportError, requestId = "request-last", errorMessage = "provider transport detail")
        val transport = OpenAiRetryableStreamException(diag3, root)
        val q3 = testUserMessage("test retry")
        val f3 = withTestExecution(s3, retryDelay = { recordedDelays += it }, mock = {
            createResponse {
                flow {
                    retryAttempts++
                    emit(ResponsesStreamEvent.OutputItemDone(0, testAssistantMessage("not durable").toResponseHistoryItems().single()))
                    throw transport
                }
            }
        }) {
            state.consumeSteer(listOf(q3))
            val err = assertFailsWith<IllegalStateException> { request() }
            val carrier = assertIs<OpenAiFailureDiagnosticCarrier>(err)
            assertEquals(6, carrier.retries)
            assertEquals(diag3, carrier.failureDiagnostic)
            assertSame(transport, err.cause?.cause)
            assertSame(root, transport.cause)
            assertEquals(7, host.streams.size)
            err
        }
        assertEquals(7, retryAttempts)
        assertEquals(6, recordedDelays.size)
        assertTrue(recordedDelays.all { it > 0L })
        assertEquals((1..6).toList(), s3.recordsOf(AgentCommitType.Retry).filterIsInstance<StableRetry>().map { it.attempt })
        assertEquals(listOf(q3), s3.activeMessageWindowAt(s3.latestIndex()))
        assertEquals(AgentState.UserMessage, s3.testState())
        for (detail in listOf("retries exhausted", "request-last", "provider transport detail", "EOFException", "peer closed")) assertContains(requireNotNull(f3.message), detail)

        // 4. Server error + empty flow retry, then Incomplete propagates OpenAiResponseStreamIncompleteException + diagnostic.
        val s4 = testStateStorage()
        val incDetails = IncompleteDetails("max_output_tokens")
        val incEv = ResponsesStreamEvent.Incomplete(IncompleteResponse(incDetails, id = "resp_incomplete_fixture"))
        var a4 = 0
        withTestExecution(s4, mock = {
            createResponse {
                when (++a4) {
                    1 -> flowOf(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "server_error"), id = "resp_previous_fixture")))
                    2 -> emptyFlow()
                    else -> flowOf(incEv)
                }
            }
        }) {
            state.consumeSteer(listOf(testUserMessage("example")))
            val err = assertFailsWith<OpenAiResponseStreamIncompleteException> { request() }
            assertEquals(incDetails, err.incompleteDetails)
            assertEquals("OpenAI response stream was incomplete (reason=max_output_tokens).", err.message)
        }
        assertEquals(3, a4)
        val retries4 = s4.recordsOf(AgentCommitType.Retry).filterIsInstance<StableRetry>()
        assertEquals(listOf(1, 2), retries4.map { it.attempt })
        assertContains(retries4[0].message, "ServerError")
        assertContains(retries4[1].message, "without a terminal response")
        val d4 = requireNotNull(incEv.toFailureDiagnostic())
        assertEquals(OpenAiFailureTermination.ResponseIncomplete, d4.termination)
        assertEquals(OpenAiFailureReason.MaxOutputTokens, d4.reason)

        // 5. Partial InProgress missing terminal keeps diagnostic fields and retries safely.
        val s5 = testStateStorage()
        val partial = ResponsesStreamEvent.InProgress(
            Response(id = "resp_partial", status = "incomplete", error = ResponseError("vendor message", "vendor_code", "vendor_type"), incompleteDetails = IncompleteDetails("vendor_reason")),
        )
        var a5 = 0
        withTestExecution(s5, mock = {
            createResponse { if (++a5 == 1) flowOf(partial) else flowOf(ResponsesStreamEvent.Completed(Response(id = "r", endTurn = true))) }
        }) {
            state.consumeSteer(listOf(testUserMessage("example")))
            assertEquals(RequestFinish.Finish, request())
        }
        assertEquals(2, a5)
        val r5 = assertIs<StableRetry>(s5.recordsOf(AgentCommitType.Retry).single())
        assertContains(r5.message, "MissingTerminal")
        assertContains(r5.message, "vendor message")
        assertEquals(OpenAiFailureTermination.MissingTerminal, requireNotNull(partial.toFailureDiagnostic()).termination)
    }
}

/** Remains in `Default` (virtual-time `TestScope`) to verify production default `retryDelay = { delay(it) }` completes without real sleep. */
val responsesDefaultRetryScheduleTest by testSuite {
    test("default ResponsesLlmProvider retryDelay advances virtual time across transient retries") {
        val storage = testStateStorage()
        val host = TestProviderHost(storage).also { it.acquire() }
        host.appendCommits(testUserMessage("virtual backoff"))
        var attempts = 0
        mockOpenAiClient {
            createResponse {
                if (++attempts <= 2) flowOf(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "server_error"))))
                else flowOf(ResponsesStreamEvent.Completed(Response(id = "ok", endTurn = true)))
            }
        }.use { client ->
            assertEquals(RequestFinish.Finish, ResponsesLlmProvider(client, providerResolver = { id -> ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.RemoteV2) }).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
        }
        assertEquals(3, attempts)
        assertEquals(listOf(1, 2), storage.recordsOf(AgentCommitType.Retry).filterIsInstance<StableRetry>().map { it.attempt })
    }
}
