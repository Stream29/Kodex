package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.client.test.withFixtureResponseReadTiming
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

val agentStateSamplingAndFailureTest by testSuite {
    test("sampling, retry, continuation and compaction preserve request controls") {
        for (effort in listOf(ReasoningEffort.Medium, ReasoningEffort.Low)) {
            for (key in listOf(null, "explicit-key")) {
                val storage = InMemoryKodexAgentStorage(
                    testResponsesSettings().withResponses {
                        copy(providerConfig = providerConfig.copy(reasoningEffort = effort), promptCacheKey = key)
                    },
                )
                val requests = mutableListOf<ResponsesApiRequest>()
                mockOpenAiClient {
                    createResponse { request ->
                        requests += request
                        if (requests.size == 1) emptyFlow()
                        else flowOf(ResponsesStreamEvent.Completed(Response(id = "response-${requests.size}", endTurn = false)))
                    }
                    createRemoteCompactionV2Response { request ->
                        requests += request
                        RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "compact"), null)
                    }
                }.use { client ->
                    val execution = testResponsesExecution(client, storage)
                    execution.state.consumeSteer(listOf(testUserMessage("Request controls.")))
                    assertEquals(RequestFinish.Continue, execution.request())
                    assertEquals(RequestFinish.Continue, execution.request())
                    execution.manualCompact()
                    assertEquals(RequestFinish.Continue, execution.request())
                }

                assertEquals(listOf(null, null, null, null, null), requests.map { it.previousResponseId })
                assertTrue(requests.all { !it.store })
                assertEquals(listOf(1), storage.recordsOf(AgentCommitType.Retry).filterIsInstance<StableRetry>().map { it.attempt })
                val thread = requireNotNull(requests.first().clientMetadata?.threadId)
                for (request in requests) {
                    val clientMetadata = requireNotNull(request.clientMetadata)
                    val metadata = OpenAiJsonCodec.decodeFromString(CodexResponsesMetadata.serializer(), clientMetadata.turnMetadata)
                    assertEquals("user", metadata.threadSource)
                    assertEquals("user", metadata.turnTrigger)
                    assertEquals(thread, clientMetadata.threadId)
                    val expectedKey = key ?: thread
                    assertEquals(expectedKey, request.promptCacheKey)
                    val json = OpenAiJsonCodec.encodeToJsonElement(ResponsesApiRequest.serializer(), request).jsonObject
                    assertEquals(JsonPrimitive(expectedKey), json["prompt_cache_key"])
                    assertEquals(
                        JsonPrimitive(if (effort == ReasoningEffort.Medium) "medium" else "low"),
                        json.getValue("reasoning").jsonObject["effort"],
                    )
                }
                assertEquals(1, requests.dropLast(1).map { it.clientMetadata?.windowId }.distinct().size)
                assertNotEquals(requests.first().clientMetadata?.windowId, requests.last().clientMetadata?.windowId)
            }
        }
    }

    test("reasoning, final answer and response measurements persist in one response group") {
        val storage = testStateStorage()
        val question = testUserMessage("Answer.")
        val reasoning = ResponseItem.Reasoning(
            ResponseItemId("reasoning_1"),
            summary = listOf(ReasoningItemReasoningSummary.SummaryText("Thinking")),
        )
        val answer = testAssistantMessage("Done.").copy(id = ResponseItemId("message_1"))
        mockOpenAiClient {
            createResponse { request ->
                assertEquals(question.toResponseHistoryItems(), request.input)
                flowOf(
                    ResponsesStreamEvent.Created(Response(id = "response_1")),
                    ResponsesStreamEvent.OutputItemDone(0, reasoning),
                    ResponsesStreamEvent.OutputItemDone(1, answer.toResponseHistoryItems().single()),
                    ResponsesStreamEvent.Completed(Response(id = "response_1", usage = TokenUsage(10, 2, 12), endTurn = true)),
                ).withFixtureResponseReadTiming(2.milliseconds)
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            val before = storage.currentMainTrackFrontier().mainTrackIndex
            val at = execution.state.consumeSteer(listOf(question))
            assertEquals(RequestFinish.Finish, execution.request(ProviderTurn(listOf(question), before)))
            assertEquals(at + 1, storage.currentHead().headIndex)
            val group = storage.groupAt(at + 1)
            assertEquals(listOf(StableReasoning(reasoning), answer), group.take(2))
            val measurement = assertIs<LlmRequestMeta.Response>(group[2])
            assertEquals(12L, measurement.totalTokens)
            assertEquals(2_000_000L, measurement.elapsedNanoseconds)
            assertEquals(2L, measurement.outputTokens)
            assertEquals(3, group.size)
            assertNull(storage.latestActiveContinuation(storage.currentHead().revertClock.value, at + 1))
        }
        assertEquals(AgentState.AssistantFinal, storage.testState())
    }

    test("active sampling publishes typed single-stream output without advancing the durable phase") {
        coroutineScope {
            val storage = testStateStorage()
            val answer = testAssistantMessage("hello").copy(id = ResponseItemId("message_1"))
            val item = assertIs<ResponseItem.Message>(answer.toResponseHistoryItems().single())
            val emitted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            mockOpenAiClient {
                createResponse { _ ->
                    flow {
                        emit(ResponsesStreamEvent.OutputItemAdded(0, item.copy(content = emptyList())))
                        emitted.complete(Unit)
                        release.await()
                        emit(ResponsesStreamEvent.OutputItemDone(0, item))
                        emit(ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = true)))
                    }
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val at = execution.state.consumeSteer(listOf(testUserMessage("Stream.")))
                val running = async { execution.request() }
                try {
                    emitted.await()
                    assertEquals(
                        listOf(AgentStreamEvent.MessageStarted("assistant", phase = MessagePhase.FinalAnswer)),
                        execution.host.streams.single(),
                    )
                    assertEquals(at, storage.currentHead().headIndex)
                    assertEquals(AgentState.UserMessage, storage.testState())
                } finally {
                    release.complete(Unit)
                }
                assertEquals(RequestFinish.Finish, running.await())
                assertEquals(AgentStreamEvent.TextReplace("0", "hello"), execution.host.streams.single().last())
                assertEquals(answer, storage.groupAt(at + 1).first())
                assertEquals(AgentState.AssistantFinal, storage.testState())
            }
        }
    }

    test("settings CAS fences in-flight sampling and a safe-point switch applies to the next request") {
        coroutineScope {
            val storage = testStateStorage()
            val model = OpenAiModelId("updated-model")
            val models = mutableListOf<OpenAiModelId>()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val answer = testAssistantMessage("Second.")
            mockOpenAiClient {
                createResponse { request ->
                    models += request.model
                    if (models.size == 1) {
                        flow {
                            started.complete(Unit)
                            release.await()
                            emit(ResponsesStreamEvent.OutputItemDone(0, testAssistantMessage("Stale.").toResponseHistoryItems().single()))
                            emit(ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = true)))
                        }
                    } else {
                        flowOf(ResponsesStreamEvent.Completed(Response(id = "response_2", output = answer.toResponseHistoryItems())))
                    }
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val at = execution.state.consumeSteer(listOf(testUserMessage("Use the initial model.")))
                val initial = storage.getSettingsAt(at)
                val updated = initial.copy(name = "Updated while active")
                val first = async { runCatching { execution.request() } }
                try {
                    started.await()
                    assertTrue(execution.state.compareAndSetSettings(initial, updated))
                    assertEquals(listOf(updated), storage.groupAt(at + 1))
                    assertFalse(first.isCompleted)
                } finally {
                    release.complete(Unit)
                }
                assertIs<MainTrackFrontierMismatchException>(first.await().exceptionOrNull())
                assertEquals(at + 1, storage.currentHead().headIndex)
                assertEquals(AgentState.UserMessage, storage.testState())

                val binding = updated.responsesRunner.providerConfig.copy(model = model)
                val switched = assertIs<SwitchLlmResult.Applied>(
                    execution.state.switchLlm(
                        SwitchLlmRequest(updated.cwd, binding, storage.currentHead().revertClock),
                        execution.provider.switchCodec,
                    ),
                )
                assertEquals(binding, storage.getSettingsAt(switched.commitIndex).runner.providerConfig)
                assertEquals(RequestFinish.Finish, execution.request())
                assertEquals(answer, storage.groupAt(switched.commitIndex + 1).first())
            }
            assertEquals(listOf(OpenAiModelId("test-model"), model), models)
        }
    }

    test("cancelling a sampling coroutine preserves committed settings and leaves no partial output") {
        coroutineScope {
            val storage = testStateStorage()
            val emitted = CompletableDeferred<Unit>()
            mockOpenAiClient {
                createResponse { _ ->
                    flow {
                        emit(ResponsesStreamEvent.OutputItemDone(0, testAssistantMessage("Not durable.").toResponseHistoryItems().single()))
                        emitted.complete(Unit)
                        awaitCancellation()
                    }
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val at = execution.state.consumeSteer(listOf(testUserMessage("Cancel this request.")))
                val running = async { execution.request() }
                emitted.await()
                val initial = storage.getSettingsAt(at)
                val updated = initial.copy(name = "Updated while active")
                try {
                    assertTrue(execution.state.compareAndSetSettings(initial, updated))
                } finally {
                    running.cancelAndJoin()
                }
                assertTrue(running.isCancelled)
                assertEquals(at + 1, storage.currentHead().headIndex)
                assertEquals(listOf(updated), storage.groupAt(at + 1))
                assertEquals(AgentState.UserMessage, storage.testState())
            }
        }
    }

    test("a superseded turn cannot start another request or publish its in-flight output") {
        coroutineScope {
            val storage = testStateStorage()
            val call = testFunctionCall("echo", "call_blocks_next_request")
            val emitted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var requests = 0
            mockOpenAiClient {
                createResponse { _ ->
                    if (++requests == 1) {
                        flow {
                            emit(ResponsesStreamEvent.OutputItemDone(0, call))
                            emitted.complete(Unit)
                            release.await()
                            emit(ResponsesStreamEvent.Completed(Response(id = "old", endTurn = false)))
                        }
                    } else {
                        flowOf(ResponsesStreamEvent.Completed(Response(id = "new", endTurn = true)))
                    }
                }
            }.use { client ->
                val old = testResponsesExecution(client, storage)
                val at = old.state.consumeSteer(listOf(testUserMessage("Run one request.")))
                val first = async { runCatching { old.request() } }
                val replacement = try {
                    emitted.await()
                    testResponsesExecution(client, storage).also {
                        assertFailsWith<IllegalStateException> { old.request() }
                        assertEquals(1, requests)
                    }
                } finally {
                    release.complete(Unit)
                }
                assertIs<IllegalStateException>(first.await().exceptionOrNull())
                assertEquals(at, storage.currentHead().headIndex)
                assertEquals(AgentState.UserMessage, storage.testState())
                assertEquals(RequestFinish.Finish, replacement.request())
                assertEquals(2, requests)
                assertEquals(emptyList(), storage.recordsOf(AgentCommitType.UnstableSnapshot))
            }
        }
    }

    test("model input excludes pending records and nonretryable failures are durable but not replayed") {
        val storage = testStateStorage()
        val question = testUserMessage("Retry without the incomplete tool call.")
        val pending = PendingServerToolSearch(testSearchCall())
        storage.appendTestCommits(question, UnstableSnapshot(listOf(pending)))
        val event = ResponsesStreamEvent.Failed(
            FailedResponse(
                ResponseError(message = "vendor message", code = "vendor_code", type = "vendor_type"),
                id = "resp_failed_fixture",
            ),
        )
        mockOpenAiClient {
            createResponse { request ->
                assertEquals(question.toResponseHistoryItems(), request.input)
                flowOf(event)
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            assertFailsWith<IllegalStateException> { execution.request() }
        }
        assertEquals(emptyList(), storage.recordsOf(AgentCommitType.Retry))
        val saved = assertIs<StableError>(storage.recordsOf(AgentCommitType.Error).single())
        for (detail in listOf("ResponseFailed", "vendor_code", "vendor_type", "vendor message", "resp_failed_fixture")) {
            assertContains(saved.message, detail)
        }
        assertEquals(AgentState.ToolPending(listOf(pending)), storage.testState())
        val diagnostic = requireNotNull(event.toFailureDiagnostic())
        assertEquals(OpenAiFailureTermination.ResponseFailed, diagnostic.termination)
        assertNull(diagnostic.reason)
        assertEquals("vendor_code", diagnostic.errorCode)
        assertEquals("vendor_type", diagnostic.errorType)
        assertEquals("vendor message", diagnostic.errorMessage)
        assertEquals("resp_failed_fixture", diagnostic.responseId)
    }

    test("explicit moderation failure escapes without a provider retry and preserves its diagnostic") {
        val storage = testStateStorage()
        var attempts = 0
        mockOpenAiClient {
            createResponse { _ ->
                attempts++
                flowOf(
                    ResponsesStreamEvent.Failed(
                        FailedResponse(
                            ResponseError(code = "content_policy_violation", type = "vendor_type", message = "vendor message"),
                        ),
                    ),
                )
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(testUserMessage("test")))
            val failure = assertFailsWith<OpenAiModerationBlockedException> { execution.request() }
            assertEquals("vendor_type", failure.failureDiagnostic?.errorType)
            assertEquals("vendor message", failure.failureDiagnostic?.errorMessage)
        }
        assertEquals(1, attempts)
        assertEquals(emptyList(), storage.recordsOf(AgentCommitType.Retry))
        val saved = assertIs<StableError>(storage.recordsOf(AgentCommitType.Error).single())
        assertContains(saved.message, "vendor message")
        assertContains(saved.message, "content_policy_violation")
    }

    test("retry exhaustion retains the last Responses diagnostic and nested transport cause") {
        val storage = testStateStorage()
        var attempts = 0
        val root = java.io.EOFException("peer closed during read")
        val diagnostic = OpenAiFailureDiagnostic(
            OpenAiFailureTermination.TransportError,
            requestId = "request-last",
            errorMessage = "provider transport detail",
        )
        val transport = OpenAiRetryableStreamException(diagnostic, root)
        mockOpenAiClient {
            createResponse { _ ->
                flow {
                    attempts++
                    throw transport
                }
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(testUserMessage("test retry")))
            val failure = assertFailsWith<IllegalStateException> { execution.request() }
            val carrier = assertIs<OpenAiFailureDiagnosticCarrier>(failure)
            assertEquals(3, carrier.retries)
            assertEquals(diagnostic, carrier.failureDiagnostic)
            assertSame(transport, failure.cause?.cause)
            assertSame(root, transport.cause)
        }
        assertEquals(4, attempts)
        val saved = assertIs<StableError>(storage.recordsOf(AgentCommitType.Error).single())
        for (detail in listOf("retries exhausted", "request-last", "provider transport detail", "EOFException", "peer closed")) {
            assertContains(saved.message, detail)
        }
    }

    test("provider retries server failures and missing terminals but propagates an incomplete response") {
        val storage = testStateStorage()
        val incompleteDetails = IncompleteDetails(reason = "max_output_tokens")
        val incomplete = ResponsesStreamEvent.Incomplete(IncompleteResponse(incompleteDetails, id = "resp_incomplete_fixture"))
        var attempts = 0
        mockOpenAiClient {
            createResponse { _ ->
                when (++attempts) {
                    1 -> flowOf(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "server_error"), id = "resp_previous_fixture")))
                    2 -> emptyFlow()
                    else -> flowOf(incomplete)
                }
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(testUserMessage("example")))
            val failure = assertFailsWith<OpenAiResponseStreamIncompleteException> { execution.request() }
            assertEquals(incompleteDetails, failure.incompleteDetails)
            assertEquals("OpenAI response stream was incomplete (reason=max_output_tokens).", failure.message)
        }
        assertEquals(3, attempts)
        val retries = storage.recordsOf(AgentCommitType.Retry).filterIsInstance<StableRetry>()
        assertEquals(listOf(1, 2), retries.map { it.attempt })
        assertContains(retries[0].message, "ServerError")
        assertContains(retries[1].message, "without a terminal response")
        assertContains(assertIs<StableError>(storage.recordsOf(AgentCommitType.Error).single()).message, "max_output_tokens")
        val diagnostic = requireNotNull(incomplete.toFailureDiagnostic())
        assertEquals(OpenAiFailureTermination.ResponseIncomplete, diagnostic.termination)
        assertEquals(OpenAiFailureReason.MaxOutputTokens, diagnostic.reason)
        assertEquals("max_output_tokens", diagnostic.incompleteReason)
        assertEquals("resp_incomplete_fixture", diagnostic.responseId)
    }

    test("a missing terminal with a partial response keeps diagnostic fields and retries safely") {
        val storage = testStateStorage()
        val partial = ResponsesStreamEvent.InProgress(
            Response(
                id = "resp_partial",
                status = "incomplete",
                error = ResponseError(code = "vendor_code", type = "vendor_type", message = "vendor message"),
                incompleteDetails = IncompleteDetails("vendor_reason"),
            ),
        )
        var attempts = 0
        mockOpenAiClient {
            createResponse { _ ->
                if (++attempts == 1) flowOf(partial)
                else flowOf(ResponsesStreamEvent.Completed(Response(id = "response", endTurn = true)))
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(testUserMessage("example")))
            assertEquals(RequestFinish.Finish, execution.request())
        }
        assertEquals(2, attempts)
        val retry = assertIs<StableRetry>(storage.recordsOf(AgentCommitType.Retry).single())
        assertEquals(1, retry.attempt)
        assertContains(retry.message, "MissingTerminal")
        assertContains(retry.message, "vendor message")
        assertEquals(emptyList(), storage.recordsOf(AgentCommitType.Error))
        val diagnostic = requireNotNull(partial.toFailureDiagnostic())
        assertEquals(OpenAiFailureTermination.MissingTerminal, diagnostic.termination)
        assertEquals("resp_partial", diagnostic.responseId)
        assertEquals("vendor_code", diagnostic.errorCode)
        assertEquals("vendor_type", diagnostic.errorType)
        assertEquals("vendor message", diagnostic.errorMessage)
        assertEquals("vendor_reason", diagnostic.incompleteReason)
    }
}
