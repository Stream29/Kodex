package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.client.test.withFixtureResponseReadTiming
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

val kodexAgentStateImplTest by testSuite {
    test("sampling, retry, continuation and compaction preserve request controls") {
        for (effort in listOf(ReasoningEffort.Medium, ReasoningEffort.Low)) {
            for (key in listOf(null, "explicit-key")) {
                val storage = InMemoryKodexAgentStorage(testResponsesSettings().withResponses {
                    copy(providerConfig = providerConfig.copy(reasoningEffort = effort), promptCacheKey = key)
                })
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
                    execution.state.consumeSteer(listOf(user("Request controls.")))
                    assertEquals(RequestFinish.Continue, execution.request())
                    assertEquals(RequestFinish.Continue, execution.request())
                    execution.manualCompact()
                    assertEquals(RequestFinish.Continue, execution.request())
                }

                assertEquals(listOf(null, null, "response-2", null, null), requests.map { it.previousResponseId })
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
                    assertEquals(JsonPrimitive(if (effort == ReasoningEffort.Medium) "medium" else "low"),
                        json.getValue("reasoning").jsonObject["effort"])
                }
                assertEquals(1, requests.dropLast(1).map { it.clientMetadata?.windowId }.distinct().size)
                assertNotEquals(requests.first().clientMetadata?.windowId, requests.last().clientMetadata?.windowId)
            }
        }
    }

    test("state does not start a turn or permit turn transitions without ownership") {
        val storage = storage()
        val before = storage.currentMainTrackFrontier()
        val state = KodexAgentState(storage, { _, _ -> error("Unexpected answer") })

        assertEquals(before, storage.currentMainTrackFrontier())
        assertFailsWith<IllegalStateException> { state.consumeSteer(listOf(user("Unowned."))) }
        assertFailsWith<IllegalStateException> { state.clearPending(includeAwaits = true) }
        assertEquals(before, storage.currentMainTrackFrontier())
        assertEquals(AgentState.Empty, state.storage.testState())
    }

    test("initialization and later failed batches preserve the durable phase and committed history") {
        val storage = InMemoryKodexAgentStorage.empty()
        assertEquals(-1, storage.currentHead().headIndex)
        assertEquals(AgentState.Empty, storage.testState())

        storage.initialize(testResponsesSettings())
        assertEquals(0, storage.currentHead().headIndex)
        assertEquals(AgentState.Empty, storage.testState())
        val saved = user("persisted")
        val at = storage.appendTestCommits(saved)
        val settings = storage.getSettingsAt(at)
        assertFailsWith<IllegalArgumentException> {
            storage.appendTestCommits(user("not persisted"), settings, settings)
        }

        assertEquals(at, storage.currentHead().headIndex)
        assertEquals(AgentState.UserMessage, storage.testState())
        assertEquals(listOf(saved), storage.groupAt(at))
    }

    test("competing fenced writes cannot publish a stale batch") {
        val storage = storage()
        val captured = storage.currentMainTrackFrontier()
        val first = user("wins")
        val at = storage.appendTestCommits(first)

        assertFailsWith<MainTrackFrontierMismatchException> {
            storage.commitIfAt(captured.revertClock, captured.turnClock, captured.mainTrackIndex,
                listOf(user("must not be written"), assistant("must not be written")))
        }
        assertEquals(at, storage.currentHead().headIndex)
        assertEquals(listOf(first), storage.groupAt(at))
        assertEquals(AgentState.UserMessage, storage.testState())
    }

    test("sparse phase projection skips observational entries without enumerating history") {
        val source = storage()
        val userAt = source.appendTestCommits(user("Question"))
        source.appendTestCommits(StableRetry(1, "retry"), LlmRequestMeta.Usage(42))
        val observed = object : MutableKodexAgentStorage by source {
            override suspend fun getFirstCommitsIn(
                range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> = error("Phase projection must not scan from the start")

            override suspend fun getLastCommitsIn(
                range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> {
                assertEquals(1, limit)
                return source.getLastCommitsIn(range, types, limit, expectedRevertClock)
            }
        }
        assertEquals(AgentState.UserMessage, observed.testState())
        val compacted = source.appendTestCommits(StableContextCompaction(encryptedContent = "compact"))
        source.appendTestCommits(StableError("observation"))
        assertEquals(AgentState.Compacted, observed.testState())
        assertEquals(AgentState.UserMessage, observed.getStateAt(source.currentHead().revertClock, userAt))
        assertEquals(AgentState.Compacted, observed.getStateAt(source.currentHead().revertClock, compacted))
    }

    test("phase projection uses the latest state-bearing row, including ordinal ties") {
        val storage = storage()
        val question = storage.appendTestCommits(user("Question"))
        val tool = completedTool(functionCall("lookup", "call-1"), "done")
        val toolAt = storage.appendTestCommits(StableDeveloperMessage(listOf(ContentItem.InputText("Context"))), tool)
        val compactAt = storage.appendTestCommits(StableContextCompaction(encryptedContent = "compact"), StableError("observation"))
        val clock = storage.currentHead().revertClock

        assertEquals(AgentState.UserMessage, storage.getStateAt(clock, question))
        assertEquals(AgentState.ToolCompleted, storage.getStateAt(clock, toolAt))
        assertEquals(AgentState.Compacted, storage.getStateAt(clock, compactAt))
    }

    test("imported fork history reconstructs final assistant state with sparse indexes") {
        val storage = storage()
        val question = user("Question")
        val answer = assistant("Answer")
        val fork = InMemoryKodexAgentStorage.importCommits(null, storage.getCommitExact(0) + listOf(
            IndexedAgentCommit(2, question, Instant.DISTANT_PAST),
            IndexedAgentCommit(3, answer, Instant.DISTANT_PAST),
        ))

        assertEquals(AgentState.AssistantFinal, fork.testState())
        val rows = fork.getCommitsIn(0..3, AgentCommitType.IndexTypes)
        assertEquals(listOf(2, 3), rows.map { it.index })
        assertEquals(listOf(question, answer), rows.map { it.commit })
    }

    test("claimed user, developer and assistant inputs are stable and preserve batch order") {
        val storage = storage()
        val question = user("Implement.")
        val developer = StableDeveloperMessage(listOf(ContentItem.InputText("Host context.")))
        val answer = assistant("Prior answer.")
        mockOpenAiClient().use { client ->
            val execution = testResponsesExecution(client, storage)
            val firstAt = execution.state.consumeSteer(listOf(question))
            val nextAt = execution.state.consumeSteer(listOf(developer, answer))
            assertEquals(firstAt + 1, nextAt)
            assertEquals(listOf(question), storage.groupAt(firstAt))
            assertEquals(listOf(developer, answer), storage.groupAt(nextAt))
        }
        assertEquals(emptyList(), storage.recordsOf(AgentCommitType.UnstableSnapshot))
        assertEquals(AgentState.AssistantFinal, storage.testState())
    }

    test("claimed agent messages restore requestable user phase on the live and imported history") {
        val storage = storage()
        val event = StableAgentMessage("/root", "/root/review", listOf(AgentMessageInputContent.InputText("Review this.")))
        mockOpenAiClient().use { client ->
            val execution = testResponsesExecution(client, storage)
            assertEquals(listOf(event), storage.groupAt(execution.state.consumeSteer(listOf(event))))
        }
        assertEquals(AgentState.UserMessage, storage.testState())
        assertEquals(AgentState.UserMessage, storage.reopen().testState())
    }

    test("reasoning, final answer and response measurements persist in one response group") {
        val storage = storage()
        val question = user("Answer.")
        val reasoning = ResponseItem.Reasoning(ResponseItemId("reasoning_1"),
            summary = listOf(ReasoningItemReasoningSummary.SummaryText("Thinking")))
        val answer = assistant("Done.").copy(id = ResponseItemId("message_1"))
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
            val cursor = assertIs<ContinuationCursor.Responses>(assertIs<StableContinuation>(group[3]).cursor)
            assertEquals("response_1", cursor.previousResponseId)
        }
        assertEquals(AgentState.AssistantFinal, storage.testState())
    }

    test("context-limit terminal compacts and retries inside the provider; explicit end-turn finishes") {
        val storage = storage()
        val requests = mutableListOf<ResponsesApiRequest>()
        val compact = ResponseItem.Compaction(encryptedContent = "auto")
        val question = user("Finish.")
        mockOpenAiClient {
            createResponse { request ->
                requests += request
                if (requests.size == 1) flowOf(ResponsesStreamEvent.Failed(FailedResponse(
                    ResponseError(message = "Context limit exceeded.", code = "context_length_exceeded", type = "invalid_request_error"),
                ))) else flowOf(ResponsesStreamEvent.Completed(Response(id = "end", endTurn = true)))
            }
            createRemoteCompactionV2Response { request ->
                requests += request
                RemoteCompactionV2Response(compact, null)
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(question))
            assertEquals(RequestFinish.Finish, execution.request())
        }
        val input = question.toResponseHistoryItems()
        assertEquals(listOf(input, input + ResponseItem.CompactionTrigger, input + compact), requests.map { it.input })
        val retry = assertIs<StableRetry>(storage.recordsOf(AgentCommitType.Retry).single())
        assertEquals(1, retry.attempt)
        assertContains(retry.message, "Context limit exceeded.")
        assertEquals(emptyList(), storage.recordsOf(AgentCommitType.Error))
    }

    test("a provider hands off closed pending calls and completion writes the result with the new snapshot") {
        val storage = storage()
        val call = functionCall("echo", "call_1", """{"path":"hello.png"}""")
        mockOpenAiClient {
            createResponse { _ -> toolResponse(call) }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            val at = execution.state.consumeSteer(listOf(user("Use a tool.")))
            assertEquals(RequestFinish.Continue, execution.request())
            assertEquals(listOf(pendingTool(call)), storage.getUnstableAtOrNull(at + 1))
            assertEquals(AgentState.ToolPending(listOf(pendingTool(call))), storage.testState())

            val completed = completedTool(call, "hello")
            val completedAt = execution.state.completeToolCall(completed)
            assertEquals(at + 2, completedAt)
            assertEquals(listOf(UnstableSnapshot(emptyList()), completed), storage.groupAt(completedAt))
            assertEquals(AgentState.ToolCompleted, storage.testState())
        }
    }

    test("tools cannot complete before a streaming response closes its call set") {
        coroutineScope {
            val storage = storage()
            val call = functionCall("echo", "call_queued")
            val emitted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            mockOpenAiClient {
                createResponse { _ ->
                    flow {
                        emit(ResponsesStreamEvent.OutputItemDone(0, call))
                        emitted.complete(Unit)
                        release.await()
                        emit(ResponsesStreamEvent.Completed(Response(id = "response_queued", endTurn = false)))
                    }
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val at = execution.state.consumeSteer(listOf(user("Queue the tool output.")))
                val response = async { execution.request() }
                val completed = completedTool(call, "queued result")
                try {
                    emitted.await()
                    assertFailsWith<IllegalArgumentException> { execution.state.completeToolCall(completed) }
                    assertEquals(at, storage.currentHead().headIndex)
                    assertEquals(AgentState.UserMessage, storage.testState())
                } finally {
                    release.complete(Unit)
                }
                assertEquals(RequestFinish.Continue, response.await())
                assertEquals(AgentState.ToolPending(listOf(pendingTool(call))), storage.testState())
                assertEquals(listOf(UnstableSnapshot(emptyList()), completed),
                    storage.groupAt(execution.state.completeToolCall(completed)))
                assertEquals(AgentState.ToolCompleted, storage.testState())
            }
        }
    }

    test("clear pending durably interrupts every call in order and reports each group once") {
        val storage = storage()
        val first = functionCall("first", "call_first")
        val second = functionCall("second", "call_second")
        mockOpenAiClient {
            createResponse { _ -> toolResponse(first, second) }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(user("Run both.")))
            execution.request()
            val before = storage.currentHead().headIndex
            val callbacks = mutableListOf<Int>()
            val cleared = execution.state.clearPending(includeAwaits = true) { callbacks += it }
            val interrupted = "tool execution interrupted before completion"

            assertEquals(before + 2, cleared)
            assertEquals(listOf(cleared - 1, cleared), callbacks)
            assertEquals(
                listOf(UnstableSnapshot(listOf(pendingTool(second))), toolResult(first, StableReadMediaResult.Failure(interrupted))),
                storage.groupAt(cleared - 1),
            )
            assertEquals(
                listOf(UnstableSnapshot(emptyList()), toolResult(second, StableReadMediaResult.Failure(interrupted))),
                storage.groupAt(cleared),
            )
            assertEquals(AgentState.ToolCompleted, storage.testState())
            assertEquals(cleared, execution.state.clearPending(includeAwaits = true) { error("Already cleared") })
        }
    }

    test("tool completions may arrive out of order without losing another pending call") {
        val storage = storage()
        val first = functionCall("first", "call_first")
        val second = functionCall("second", "call_second")
        mockOpenAiClient {
            createResponse { _ -> toolResponse(first, second) }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(user("Run both.")))
            execution.request()
            val secondCompleted = completedTool(second, "second result")
            val secondAt = execution.state.completeToolCall(secondCompleted)
            assertEquals(AgentState.ToolPending(listOf(pendingTool(first))), storage.testState())
            assertEquals(listOf(UnstableSnapshot(listOf(pendingTool(first))), secondCompleted), storage.groupAt(secondAt))

            val firstCompleted = completedTool(first, "first result")
            val firstAt = execution.state.completeToolCall(firstCompleted)
            assertEquals(secondAt + 1, firstAt)
            assertEquals(listOf(UnstableSnapshot(emptyList()), firstCompleted), storage.groupAt(firstAt))
            assertEquals(AgentState.ToolCompleted, storage.testState())
        }
    }

    test("continuation sends only stable tool output, while full replay sends the completed pair once") {
        for (responseId in listOf("response_1", "")) {
            val storage = storage()
            val call = functionCall("echo", "call_1")
            val completed = completedTool(call, "result")
            val question = user("Run.")
            val requests = mutableListOf<ResponsesApiRequest>()
            mockOpenAiClient {
                createResponse { request ->
                    requests += request
                    if (requests.size == 1) flowOf(
                        ResponsesStreamEvent.OutputItemDone(0, call),
                        ResponsesStreamEvent.Completed(Response(id = responseId, endTurn = false)),
                    ) else flowOf(ResponsesStreamEvent.Completed(Response(
                        id = "response_2", output = assistant("Finished.").toResponseHistoryItems(), endTurn = true,
                    )))
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                execution.state.consumeSteer(listOf(question))
                assertEquals(RequestFinish.Continue, execution.request())
                execution.state.completeToolCall(completed)
                assertEquals(RequestFinish.Finish, execution.request())
            }
            val replay = requests[1]
            assertEquals(responseId.takeIf(String::isNotEmpty), replay.previousResponseId)
            val completion = completed.toResponseHistoryItems()
            assertEquals(if (responseId.isEmpty()) question.toResponseHistoryItems() + completion
                else completion.filterIsInstance<ResponseItem.ToolCallOutput>(), replay.input)
        }
    }

    test("hosted server tool search is stored as one paired stable event in the response group") {
        val storage = storage()
        val call = searchCall().copy(id = ResponseItemId("search_call"), status = "completed")
        val output = searchOutput()
        val answer = assistant("No tool found.")
        mockOpenAiClient {
            createResponse { _ -> flowOf(
                ResponsesStreamEvent.OutputItemDone(0, call),
                ResponsesStreamEvent.OutputItemDone(1, output),
                ResponsesStreamEvent.OutputItemDone(2, answer.toResponseHistoryItems().single()),
                ResponsesStreamEvent.Completed(Response(id = "response_1")),
            ) }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            val at = execution.state.consumeSteer(listOf(user("Search tools.")))
            assertEquals(RequestFinish.Finish, execution.request())
            assertEquals(listOf(StableServerToolSearch(call, output), answer), storage.groupAt(at + 1).take(2))
        }
        assertEquals(emptyList(), storage.recordsOf(AgentCommitType.UnstableSnapshot))
        assertEquals(AgentState.AssistantFinal, storage.testState())
    }

    test("unpaired hosted search fails without publishing partial history or pending work") {
        val storage = storage()
        mockOpenAiClient {
            createResponse { _ -> flowOf(
                ResponsesStreamEvent.OutputItemDone(0, assistant("Do not publish me.").toResponseHistoryItems().single()),
                ResponsesStreamEvent.OutputItemDone(1, searchCall()),
                ResponsesStreamEvent.Completed(Response(id = "response_1")),
            ) }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            val question = user("Search tools.")
            val at = execution.state.consumeSteer(listOf(question))
            val failure = assertFailsWith<IllegalStateException> { execution.request() }
            assertEquals("Server tool-search call completed without an output.", failure.message)
            assertIs<StableError>(storage.groupAt(at + 1).single())
            assertEquals(listOf(question), storage.activeMessageWindowAt(storage.currentHead().headIndex))
            assertEquals(emptyList(), storage.recordsOf(AgentCommitType.UnstableSnapshot))
        }
        assertEquals(AgentState.UserMessage, storage.testState())
    }

    test("model input excludes pending records and nonretryable failures are durable but not replayed") {
        val storage = storage()
        val question = user("Retry without the incomplete tool call.")
        val pending = PendingServerToolSearch(searchCall())
        storage.appendTestCommits(question, UnstableSnapshot(listOf(pending)))
        val event = ResponsesStreamEvent.Failed(FailedResponse(
            ResponseError(message = "vendor message", code = "vendor_code", type = "vendor_type"),
            id = "resp_failed_fixture",
        ))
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
        val storage = storage()
        var attempts = 0
        mockOpenAiClient {
            createResponse { _ ->
                attempts++
                flowOf(ResponsesStreamEvent.Failed(FailedResponse(
                    ResponseError(code = "content_policy_violation", type = "vendor_type", message = "vendor message"),
                )))
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(user("test")))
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
        val storage = storage()
        var attempts = 0
        val root = java.io.EOFException("peer closed during read")
        val diagnostic = OpenAiFailureDiagnostic(
            OpenAiFailureTermination.TransportError,
            requestId = "request-last",
            errorMessage = "provider transport detail",
        )
        val transport = OpenAiRetryableStreamException(diagnostic, root)
        mockOpenAiClient {
            createResponse { _ -> flow {
                attempts++
                throw transport
            } }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(user("test retry")))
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
        val storage = storage()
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
            execution.state.consumeSteer(listOf(user("example")))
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
        val storage = storage()
        val partial = ResponsesStreamEvent.InProgress(Response(
            id = "resp_partial",
            status = "incomplete",
            error = ResponseError(code = "vendor_code", type = "vendor_type", message = "vendor message"),
            incompleteDetails = IncompleteDetails("vendor_reason"),
        ))
        var attempts = 0
        mockOpenAiClient {
            createResponse { _ ->
                if (++attempts == 1) flowOf(partial)
                else flowOf(ResponsesStreamEvent.Completed(Response(id = "response", endTurn = true)))
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(user("example")))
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

    test("manual compaction commits checkpoint, window, zero usage and cursor invalidation as a group") {
        for (usage in listOf(null, TokenUsage(10, 1, 11))) {
            val storage = storage()
            val native = ResponseItem.Compaction(encryptedContent = "compact")
            val question = user("Compact this context.")
            storage.appendTestCommits(LlmRequestMeta.Usage(90L))
            mockOpenAiClient {
                createRemoteCompactionV2Response { request ->
                    val settings = storage.getSettingsAt(storage.currentHead().headIndex)
                    val thread = requireNotNull(request.clientMetadata?.threadId)
                    assertEquals(settings.codexRequestWindowId(thread), request.clientMetadata?.windowId)
                    assertEquals(question.toResponseHistoryItems() + ResponseItem.CompactionTrigger, request.input)
                    RemoteCompactionV2Response(native, Response(id = "compact_response", usage = usage))
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val userAt = execution.state.consumeSteer(listOf(question))
                val previous = storage.getSettingsAt(userAt)
                val compactAt = execution.manualCompact()
                val compact = StableContextCompaction(native.id, native.encryptedContent, listOf(question))
                val next = storage.getSettingsAt(compactAt)

                assertEquals(userAt + 1, compactAt)
                assertEquals(listOf(compact, next, LlmRequestMeta.Compaction(0), StableContinuationInvalid("compaction")),
                    storage.groupAt(compactAt))
                assertEquals(previous.windowId, next.previousWindowId)
                assertEquals(previous.windowNumber + 1, next.windowNumber)
                assertNotEquals(previous.windowId, next.windowId)
                assertEquals(listOf(compact), storage.activeMessageWindowAt(compactAt))
                assertEquals(question.toResponseHistoryItems() + native,
                    storage.activeMessageWindowAt(compactAt).flatMap { it.toResponseHistoryItems() })
                assertEquals(AgentState.Compacted, storage.testState())
            }
        }
    }

    test("recompaction retains prior and new retained events in order") {
        val storage = storage()
        val question = user("Retain across both compactions.")
        val plan = StablePlanUpdate(callId = "plan-1", arguments = UpdatePlanArgs(
            explanation = "Keep the active plan.", plan = listOf(PlanItemArg("Retain clean events.", StepStatus.InProgress)),
        ))
        val ask = StableAskUserEvent(
            askId = AskId(1),
            arguments = RequestUserInputArgs(listOf(RequestUserInputQuestion("scope", "Scope", "Which scope should be retained?"))),
            response = RequestUserInputResponse(mapOf("scope" to RequestUserInputAnswer(answers = listOf("all")))),
        )
        var compactions = 0
        mockOpenAiClient {
            createRemoteCompactionV2Response { _ ->
                RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "compact-${++compactions}"), null)
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(question))
            execution.manualCompact()
            storage.appendTestCommits(plan, ask)
            val at = execution.manualCompact()

            val expected = StableContextCompaction(encryptedContent = "compact-2", retainedItems = listOf(question, plan, ask))
            assertEquals(expected, storage.groupAt(at).first())
            assertEquals(listOf(expected), storage.activeMessageWindowAt(at))
        }
    }

    test("settings CAS wins over in-flight compaction and a fresh compaction retains the update") {
        coroutineScope {
            val storage = storage()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val question = user("Compact before updating settings.")
            val native = ResponseItem.Compaction(encryptedContent = "queued-compaction")
            mockOpenAiClient {
                createRemoteCompactionV2Response { _ ->
                    started.complete(Unit)
                    release.await()
                    RemoteCompactionV2Response(native, null)
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val at = execution.state.consumeSteer(listOf(question))
                val previous = storage.getSettingsAt(at)
                val updated = previous.copy(name = "After compaction")
                val compaction = async { runCatching { execution.manualCompact() } }
                try {
                    started.await()
                    assertTrue(execution.state.compareAndSetSettings(previous, updated))
                    assertEquals(listOf(updated), storage.groupAt(at + 1))
                } finally {
                    release.complete(Unit)
                }
                assertIs<MainTrackFrontierMismatchException>(compaction.await().exceptionOrNull())
                assertEquals(at + 1, storage.currentHead().headIndex)
                assertEquals(AgentState.UserMessage, storage.testState())
                val compactedAt = execution.manualCompact()
                assertEquals(StableContextCompaction(native.id, native.encryptedContent, listOf(question)),
                    storage.groupAt(compactedAt).first())
                assertEquals(updated.name, storage.getSettingsAt(compactedAt).name)
                assertEquals(AgentState.Compacted, storage.testState())
            }
        }
    }

    test("post-compaction sampling replays the checkpoint without a duplicate or old cursor") {
        val storage = storage()
        val question = user("Before.")
        val answer = assistant("After.")
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")
        mockOpenAiClient {
            createRemoteCompactionV2Response { _ -> RemoteCompactionV2Response(compaction, null) }
            createResponse { request ->
                assertNull(request.previousResponseId)
                assertEquals(question.toResponseHistoryItems() + compaction, request.input)
                flowOf(ResponsesStreamEvent.Completed(Response(id = "response_1", output = answer.toResponseHistoryItems(), endTurn = true)))
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            val at = execution.state.consumeSteer(listOf(question))
            val runner = storage.getSettingsAt(at).responsesRunner
            storage.appendTestCommits(StableContinuation(
                ContinuationCursor.Responses(runner.providerConfig.providerId, runner.providerConfig.model,
                    storage.getSettingsAt(at).cwd, null, "old"),
                storage.currentHead().revertClock.value,
            ))
            val compactAt = execution.manualCompact()
            assertEquals(RequestFinish.Finish, execution.request())
            assertEquals(answer, storage.groupAt(compactAt + 1).first())
        }
    }

    test("a user message after a final assistant rotates request turn identity only once") {
        val storage = storage()
        mockOpenAiClient().use { client ->
            val execution = testResponsesExecution(client, storage)
            val first = user("First.")
            val second = user("Second.")
            val firstAt = execution.state.consumeSteer(listOf(first))
            val finalAt = storage.appendTestCommits(assistant("Final."))
            val initial = storage.getSettingsAt(firstAt)
            val turnClock = storage.currentMainTrackFrontier().turnClock
            val secondAt = execution.state.consumeSteer(listOf(second))
            val rotated = storage.getSettingsAt(secondAt)

            assertEquals(finalAt + 1, secondAt)
            assertEquals(listOf(first), storage.groupAt(firstAt))
            assertEquals(listOf(rotated, second), storage.groupAt(secondAt))
            assertNotEquals(initial.turnId, rotated.turnId)
            assertEquals(initial.copy(turnId = rotated.turnId), rotated)
            assertEquals(turnClock, storage.currentMainTrackFrontier().turnClock)
            assertEquals(AgentState.UserMessage, storage.testState())

            val third = user("Third.")
            val thirdAt = execution.state.consumeSteer(listOf(third))
            assertEquals(rotated, storage.getSettingsAt(thirdAt))
            assertEquals(listOf(third), storage.groupAt(thirdAt))
        }
    }

    test("a terminal-exit steer batch opens one request turn and restores user phase on reload") {
        val storage = storage()
        mockOpenAiClient().use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(user("Start.")))
            val finalAt = storage.appendTestCommits(assistant("Final."))
            assertEquals(AgentState.AssistantFinal, storage.testState())
            val before = storage.getSettingsAt(finalAt)
            val first = StableTerminalExitedEvent(sessionId = 7, name = "build", command = "make", exitCode = 0)
            val second = first.copy(sessionId = 8)

            val at = execution.state.consumeSteer(listOf(first, second))
            val after = storage.getSettingsAt(at)
            assertEquals(finalAt + 1, at)
            assertEquals(listOf(after, first, second), storage.groupAt(at))
            assertNotEquals(before.turnId, after.turnId)
            assertEquals(before.copy(turnId = after.turnId), after)
            assertEquals(AgentState.UserMessage, storage.testState())
            assertEquals(AgentState.UserMessage, storage.reopen().testState())
        }
    }

    test("active sampling publishes typed single-stream output without advancing the durable phase") {
        coroutineScope {
            val storage = storage()
            val answer = assistant("hello").copy(id = ResponseItemId("message_1"))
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
                val at = execution.state.consumeSteer(listOf(user("Stream.")))
                val running = async { execution.request() }
                try {
                    emitted.await()
                    assertEquals(listOf(AgentStreamEvent.MessageStarted("assistant", phase = MessagePhase.FinalAnswer)),
                        execution.host.streams.single())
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
            val storage = storage()
            val model = OpenAiModelId("updated-model")
            val models = mutableListOf<OpenAiModelId>()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val answer = assistant("Second.")
            mockOpenAiClient {
                createResponse { request ->
                    models += request.model
                    if (models.size == 1) flow {
                        started.complete(Unit)
                        release.await()
                        emit(ResponsesStreamEvent.OutputItemDone(0, assistant("Stale.").toResponseHistoryItems().single()))
                        emit(ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = true)))
                    } else flowOf(ResponsesStreamEvent.Completed(Response(id = "response_2", output = answer.toResponseHistoryItems())))
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val at = execution.state.consumeSteer(listOf(user("Use the initial model.")))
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
                val switched = assertIs<SwitchLlmResult.Applied>(execution.state.switchLlm(
                    SwitchLlmRequest(updated.cwd, binding, storage.currentHead().revertClock), execution.provider.switchCodec,
                ))
                assertEquals(binding, storage.getSettingsAt(switched.commitIndex).runner.providerConfig)
                assertEquals(RequestFinish.Finish, execution.request())
                assertEquals(answer, storage.groupAt(switched.commitIndex + 1).first())
            }
            assertEquals(listOf(OpenAiModelId("test-model"), model), models)
        }
    }

    test("cancelling a sampling coroutine preserves committed settings and leaves no partial output") {
        coroutineScope {
            val storage = storage()
            val emitted = CompletableDeferred<Unit>()
            mockOpenAiClient {
                createResponse { _ ->
                    flow {
                        emit(ResponsesStreamEvent.OutputItemDone(0, assistant("Not durable.").toResponseHistoryItems().single()))
                        emitted.complete(Unit)
                        awaitCancellation()
                    }
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val at = execution.state.consumeSteer(listOf(user("Cancel this request.")))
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
            val storage = storage()
            val call = functionCall("echo", "call_blocks_next_request")
            val emitted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var requests = 0
            mockOpenAiClient {
                createResponse { _ ->
                    if (++requests == 1) flow {
                        emit(ResponsesStreamEvent.OutputItemDone(0, call))
                        emitted.complete(Unit)
                        release.await()
                        emit(ResponsesStreamEvent.Completed(Response(id = "old", endTurn = false)))
                    } else flowOf(ResponsesStreamEvent.Completed(Response(id = "new", endTurn = true)))
                }
            }.use { client ->
                val old = testResponsesExecution(client, storage)
                val at = old.state.consumeSteer(listOf(user("Run one request.")))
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

    test("completed hosted tools reconstruct the requestable ToolCompleted phase") {
        val completed = listOf(
            StableServerToolSearch(searchCall().copy(id = ResponseItemId("search_call"), status = "completed"), searchOutput()),
            StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed")),
            StableImageGenerationCall(ResponseItem.ImageGenerationCall(id = ResponseItemId("img_1"), status = "completed", result = "b64")),
        )
        for (event in completed) {
            val storage = storage()
            storage.appendTestCommits(user("Search or generate."))
            storage.appendTestCommits(event)
            assertEquals(AgentState.ToolCompleted, storage.reopen().testState())
        }
    }
}

private fun storage() = InMemoryKodexAgentStorage(testResponsesSettings())

private fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private fun assistant(text: String) =
    StableAssistantMessage(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)

private fun functionCall(name: String, callId: String, arguments: String = """{"path":"$name.png"}""") =
    ResponseItem.FunctionCall(id = ResponseItemId("item_$callId"), name = ReadMediaTools.Name, arguments = arguments, callId = callId)

private fun toolResponse(vararg calls: ResponseItem.FunctionCall) = flow {
    calls.forEachIndexed { index, call -> emit(ResponsesStreamEvent.OutputItemDone(index.toLong(), call)) }
    emit(ResponsesStreamEvent.Completed(Response(id = "tool-response", endTurn = false)))
}

private fun completedTool(call: ResponseItem.FunctionCall, result: String) = toolResult(
    call,
    StableReadMediaResult.Success(ReadMediaToolOutput(imageUrl = "data:image/png;base64,$result", detail = MediaDetail.High)),
)

private fun toolResult(call: ResponseItem.FunctionCall, result: StableReadMediaResult) = StableReadMedia(
    callId = call.callId,
    itemId = call.id,
    arguments = OpenAiJsonCodec.decodeFromString(ReadMediaToolArguments.serializer(), call.arguments),
    result = result,
)

private fun pendingTool(call: ResponseItem.FunctionCall) = PendingReadMedia(
    callId = call.callId,
    itemId = call.id,
    arguments = OpenAiJsonCodec.decodeFromString(ReadMediaToolArguments.serializer(), call.arguments),
)

private fun searchCall() = ResponseItem.ServerToolSearchCall(arguments = buildJsonObject { put("query", "tools") })

private fun searchOutput() =
    ResponseItem.ServerToolSearchOutput(id = ResponseItemId("search_output"), status = "completed", tools = emptyList())

private suspend fun TestResponsesExecution.manualCompact(): Int =
    state.compact(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)

private suspend fun KodexAgentStorage.groupAt(index: Int): List<AgentCommit> =
    getCommitExact(index).map { it.commit }

private suspend fun KodexAgentStorage.recordsOf(vararg types: AgentCommitType): List<AgentCommit> =
    getCommitsIn(0..currentHead().headIndex, types.toSet()).map { it.commit }

private suspend fun InMemoryKodexAgentStorage.reopen(): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage.importCommits(agentId, getCommitsIn(0..currentHead().headIndex))
