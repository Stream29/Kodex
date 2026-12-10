package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.KodexAgentState as KodexAgentStateContract
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.clearPending
import io.github.stream29.kodex.agentstate.contract.forcedCompact
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableImageGenerationCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.WorkCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.codexRequestWindowId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.CodexResponsesMetadata
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.IncompleteDetails
import io.github.stream29.kodex.openai.IncompleteResponse
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponseStreamIncompleteException
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.client.test.withFixtureResponseReadTiming
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

val kodexAgentStateImplTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("ordinary retry compaction and continuation preserve request controls") {
            for (effort in listOf(ReasoningEffort.Medium, ReasoningEffort.Low)) {
                for (override in listOf(null, "explicit-key")) {
                    val storage = storage()
                    val requests = mutableListOf<ResponsesApiRequest>()
                    val agent = KodexAgentState(
                        storage = storage,
                        client = mockOpenAiClient {
                            createResponse { request ->
                                requests += request
                                if (requests.size == 1) flowOf()
                                else flowOf(ResponsesStreamEvent.Completed(Response(id = "response", endTurn = false)))
                            }
                            createRemoteCompactionV2Response { request ->
                                requests += request
                                RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "compact"), null)
                            }
                        },
                    )
                    agent.updateSettings(settings().withResponses {
                        copy(providerConfig = providerConfig.copy(reasoningEffort = effort), promptCacheKey = override)
                    })
                    agent.appendUserMessage(userMessage("Request controls.").content)
                    assertEquals(RequestFinish.Retryable, agent.requestResponseApi())
                    assertEquals(RequestFinish.Continue, agent.requestResponseApi())
                    agent.forcedCompact()
                    agent.requestResponseApi()
                    assertEquals(4, requests.size)
                    val sharedThreadId = requireNotNull(requests.first().clientMetadata?.threadId)
                    for (request in requests) {
                        val metadata = OpenAiJsonCodec.decodeFromString(
                            CodexResponsesMetadata.serializer(), requireNotNull(request.clientMetadata).turnMetadata,
                        )
                        assertEquals("user", metadata.threadSource)
                        assertEquals("user", metadata.turnTrigger)
                        assertEquals(sharedThreadId, request.clientMetadata?.threadId)
                        val expected = override ?: sharedThreadId
                        assertEquals(expected, request.promptCacheKey)
                        val json = OpenAiJsonCodec.encodeToJsonElement(ResponsesApiRequest.serializer(), request).jsonObject
                        assertEquals(JsonPrimitive(expected), json["prompt_cache_key"])
                        assertEquals(
                            JsonPrimitive(if (effort == ReasoningEffort.Medium) "medium" else "low"),
                            json["reasoning"]!!.jsonObject["effort"],
                        )
                    }
                    assertNotEquals(requests.first().clientMetadata?.windowId, requests.last().clientMetadata?.windowId)
                    agent.cancelAndJoin()
                }
            }
        }

        test("state owns a cancellable child scope") {
            val owner = supervisorChildScope()
            val agent = owner.KodexAgentState(
                client = mockOpenAiClient(),
                storage = storage(),
            )

            assertNotEquals(owner.coroutineContext.job, agent.coroutineContext.job)
            agent.cancelAndJoin()

            assertTrue(owner.coroutineContext.job.isActive)
            assertFalse(agent.coroutineContext.job.isActive)
            owner.cancelAndJoin()
        }

        test("initialization and failed external writes refresh observable clean state") {
            val storage = InMemoryKodexAgentStorage.empty()
            val agent = KodexAgentState(
                client = mockOpenAiClient(),
                storage = storage,
            )
            val settings = settings()

            assertEquals(-1, agent.latestIndex.value)
            assertEquals(KodexAgentStateValue.Empty, agent.state.value)
            assertEquals(
                0,
                agent.modify { mutable ->
                    mutable.initialize(settings)
                    mutable.latestIndex()
                },
            )

            assertFailsWith<IllegalStateException> {
                agent.modify { mutable ->
                    mutable.commit(userEvent("persisted"))
                    error("stop after write")
                }
            }

            assertEquals(1, agent.latestIndex.value)
            assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
            assertEquals(userEvent("persisted"), storage.getIndexEntryExact(1))
        }

        test("queued writes are fair and a cancelled waiter never enters its mutation") {
            val storage = storage()
            val agent = KodexAgentState(
                client = mockOpenAiClient(),
                storage = storage,
            )
            val holderStarted = CompletableDeferred<Unit>()
            val releaseHolder = CompletableDeferred<Unit>()
            val executionOrder = mutableListOf<String>()
            val holder = async(start = CoroutineStart.UNDISPATCHED) {
                agent.modify {
                    holderStarted.complete(Unit)
                    releaseHolder.await()
                }
            }
            holderStarted.await()

            val first = async(start = CoroutineStart.UNDISPATCHED) {
                agent.modify { executionOrder += "first" }
            }
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
                agent.modify {
                    executionOrder += "cancelled"
                    it.commit(userEvent("must not be written"))
                }
            }
            val last = async(start = CoroutineStart.UNDISPATCHED) {
                agent.modify { executionOrder += "last" }
            }
            assertFalse(first.isCompleted)
            assertFalse(cancelled.isCompleted)
            assertFalse(last.isCompleted)

            cancelled.cancel()
            cancelled.join()
            releaseHolder.complete(Unit)
            holder.await()
            first.await()
            last.await()

            assertTrue(cancelled.isCancelled)
            assertEquals(listOf("first", "last"), executionOrder)
            assertEquals(0, storage.countCommitsIn(0..Int.MAX_VALUE, AgentCommitType.IndexTypes))
            assertEquals(0, agent.latestIndex.value)
            assertEquals(KodexAgentStateValue.Empty, agent.state.value)
        }

        test("sparse state reconstruction skips non-state entries without enumerating timelines") {
            val source = storage().apply {
                commit(userEvent("Question"))
                commit(StableDeveloperMessage(listOf(ContentItem.InputText("Context"))))
                commit(StableContextCompaction(encryptedContent = "compact"))
            }
            var firstRangeReads = 0
            val observed = object : MutableKodexAgentStorage by source {
                override suspend fun getFirstCommitsIn(
                    range: IntRange,
                    types: Set<AgentCommitType>,
                    limit: Int,
                ): List<io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit> {
                    if (range.first != range.last) firstRangeReads++
                    return source.getFirstCommitsIn(range, types, limit)
                }
            }
            val agent = KodexAgentState(client = mockOpenAiClient(), storage = observed)
            assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
            assertEquals(0, firstRangeReads)
            agent.cancelAndJoin()
        }

        test("sparse state reconstruction compares the latest state-bearing timeline entries") {
            val source = storage().apply {
                commit(userEvent("Question"))
                commit(completedTool(functionCall("lookup", "call-1"), "done"))
                commit(StableContextCompaction(encryptedContent = "compact"))
                commit(StableDeveloperMessage(listOf(ContentItem.InputText("Context"))))
            }
            val agent = KodexAgentState(client = mockOpenAiClient(), storage = source)
            assertEquals(KodexAgentStateValue.ToolCompleted, agent.state.value)
            agent.cancelAndJoin()
        }

        test("forked clean timelines reconstruct assistant state") {
            val source = storage().apply {
                commit(listOf(LlmRequestMeta.Initialization(0L)), kotlin.time.Instant.DISTANT_PAST)
                commit(userEvent("Question"))
                commit(assistantEvent("Answer"))
            }
            val agent = KodexAgentState(
                client = mockOpenAiClient(),
                storage = source,
            )

            assertEquals(KodexAgentStateValue.AssistantMessage, agent.state.value)
            assertEquals(listOf(2, 3), source.getCommitsIn(0..3, AgentCommitType.IndexTypes).map { it.index })
            assertEquals(userEvent("Question"), source.getIndexEntryExact(2))
            assertEquals(assistantEvent("Answer"), source.getIndexEntryExact(3))
        }

        test("user append and modify write only stable history") {
            val storage = storage()
            val agent = KodexAgentState(
                client = mockOpenAiClient(),
                storage = storage,
            )
            val developer = StableDeveloperMessage(
                listOf(ContentItem.InputText("Host context.")),
            )
            val assistant = assistantEvent("Prior answer.")

            assertEquals(1, agent.appendUserMessage(userMessage("Implement.").content))
            assertEquals(
                3,
                agent.modify {
                    it.commit(developer)
                    it.commit(assistant)
                },
            )

            assertEquals(
                listOf(userEvent("Implement."), developer, assistant),
                storage.getCommitsIn(1..agent.latestIndex.value, AgentCommitType.IndexTypes).map {
                    it.commit as IndexCommit
                },
            )
            assertEquals(0, storage.countCommitsIn(0..Int.MAX_VALUE, AgentCommitType.UnstableTypes))
            assertEquals(KodexAgentStateValue.AssistantMessage, agent.state.value)
        }

        test("agent-message injection restores requestable user state") {
            val storage = storage()
            val event = StableAgentMessage(
                author = "/root",
                recipient = "/root/review",
                content = listOf(AgentMessageInputContent.InputText("Review this.")),
            )
            val agent = KodexAgentState(
                client = mockOpenAiClient(),
                storage = storage,
            )

            agent.modify { it.commit(event) }

            assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
            val reloaded = KodexAgentState(
                client = mockOpenAiClient(),
                storage = storage,
            )
            assertEquals(KodexAgentStateValue.UserMessage, reloaded.state.value)
        }

        test("response output persists reasoning and assistant as stable events") {
            val storage = storage()
            val requests = mutableListOf<ResponsesApiRequest>()
            val reasoningItem = ResponseItem.Reasoning(
                id = ResponseItemId("reasoning_1"),
                summary = listOf(ReasoningItemReasoningSummary.SummaryText("Thinking")),
            )
            val assistantItem = assistantMessage("Done.").copy(
                id = ResponseItemId("message_1"),
            )
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse { request ->
                        requests += request
                        flowOf(
                            ResponsesStreamEvent.Created(Response(id = "response_1")),
                            ResponsesStreamEvent.OutputItemDone(0, reasoningItem),
                            ResponsesStreamEvent.OutputItemDone(1, assistantItem),
                            ResponsesStreamEvent.Completed(
                                Response(
                                    id = "response_1",
                                    usage = TokenUsage(10, 2, 12),
                                    endTurn = true,
                                ),
                            ),
                        ).withFixtureResponseReadTiming(2.milliseconds)
                    }
                },
                storage = storage,
            )

            val user = userMessage("Answer.")
            agent.appendUserMessage(user.content)
            agent.requestResponseApi()

            assertEquals(listOf(user), requests.single().input.takeLast(1))
            assertEquals(StableReasoning(reasoningItem), storage.getWorkEventExact(2))
            assertEquals(
                StableAssistantMessage(
                    content = assistantItem.content,
                    id = assistantItem.id,
                    phase = assistantItem.phase,
                ),
                storage.getIndexEntryExact(3),
            )
            assertEquals(12L, checkNotNull(storage.getLlmRequestMetaAt(4)).totalTokens)
            val measurement = assertIs<LlmRequestMeta.Response>(storage.getLlmRequestMetaAt(4))
            assertEquals(2_000_000L, measurement.elapsedNanoseconds)
            assertEquals(2L, measurement.outputTokens)
            assertEquals(KodexAgentStateValue.AssistantMessage, agent.state.value)
        }

        test("response request maps retryable terminals and throws incomplete responses") {
            suspend fun requestFinishReason(
                events: List<ResponsesStreamEvent>,
            ): RequestFinish {
                val agent = KodexAgentState(
                    client = mockOpenAiClient {
                        createResponse { flowOf(*events.toTypedArray()) }
                    },
                    storage = storage(),
                )
                agent.appendUserMessage(userMessage("Finish.").content)
                return agent.requestResponseApi()
            }

            assertEquals(
                RequestFinish.Finish,
                requestFinishReason(
                    listOf(ResponsesStreamEvent.Completed(Response(id = "end", endTurn = true))),
                ),
            )
            assertEquals(
                RequestFinish.Continue,
                requestFinishReason(
                    listOf(ResponsesStreamEvent.Completed(Response(id = "continue", endTurn = false))),
                ),
            )

            val responseError = ResponseError(
                message = "Context limit exceeded.",
                code = "context_length_exceeded",
                type = "invalid_request_error",
            )
            assertEquals(
                RequestFinish.Retryable,
                requestFinishReason(
                    listOf(ResponsesStreamEvent.Failed(FailedResponse(responseError))),
                ),
            )

            val incompleteDetails = IncompleteDetails(reason = "max_output_tokens")
            val incomplete = assertFailsWith<OpenAiResponseStreamIncompleteException> {
                requestFinishReason(
                    listOf(
                        ResponsesStreamEvent.Incomplete(
                            IncompleteResponse(incompleteDetails),
                        ),
                    ),
                )
            }
            assertEquals(incompleteDetails, incomplete.incompleteDetails)
            assertEquals(
                "OpenAI response stream was incomplete (reason=max_output_tokens).",
                incomplete.message,
            )

            assertEquals(
                RequestFinish.Retryable,
                requestFinishReason(emptyList()),
            )
        }

        test("provider tool call enters unstable and completion moves it to stable") {
            val storage = storage()
            val call = functionCall("echo", "call_1", """{"path":"hello.png"}""")
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, call),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                        )
                    }
                },
                storage = storage,
            )

            agent.appendUserMessage(userMessage("Use a tool.").content)
            val finishReason = agent.requestResponseApi()

            assertEquals(
                listOf(pendingTool(call)),
                storage.getUnstableExact(2),
            )
            assertEquals(
                RequestFinish.Continue,
                finishReason,
            )
            assertEquals(KodexAgentStateValue.ToolPending(listOf(pendingTool(call))), agent.state.value)

            val completed = completedTool(call, "hello")
            val completedAt = agent.completeToolCall(completed)

            assertEquals(completed, storage.getWorkEventExact(completedAt))
            assertEquals(emptyList(), storage.getUnstableExact(completedAt))
            assertEquals(KodexAgentStateValue.ToolCompleted, agent.state.value)
        }

        test("tool completion is rejected while an active response owns state") {
            val storage = storage()
            val call = functionCall("echo", "call_queued")
            val responseReachedPending = CompletableDeferred<Unit>()
            val releaseResponse = CompletableDeferred<Unit>()
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        flow {
                            emit(ResponsesStreamEvent.OutputItemDone(0, call))
                            responseReachedPending.complete(Unit)
                            releaseResponse.await()
                            emit(ResponsesStreamEvent.Completed(Response(id = "response_queued", endTurn = false)))
                        }
                    }
                },
                storage = storage,
            )
            agent.appendUserMessage(userMessage("Queue the tool output.").content)
            val response = async(start = CoroutineStart.UNDISPATCHED) {
                agent.requestResponseApi()
            }
            responseReachedPending.await()

            val completed = completedTool(call, "queued result")
            val failure = assertFailsWith<KodexAgentStateInvalidTransitionException> {
                agent.completeToolCall(completed)
            }
            assertIs<KodexAgentStateValue.RequestResponse>(failure.currentState)
            assertIs<KodexAgentStateValue.RequestResponse>(agent.state.value)

            releaseResponse.complete(Unit)
            response.await()
            assertIs<KodexAgentStateValue.ToolPending>(agent.state.value)
            val completedAt = agent.completeToolCall(completed)

            assertEquals(completed, storage.getWorkEventExact(completedAt))
            assertEquals(emptyList(), storage.getUnstableExact(completedAt))
            assertEquals(KodexAgentStateValue.ToolCompleted, agent.state.value)
        }

        test("clear pending completes every tool call with user interrupt") {
            val storage = storage()
            val first = functionCall("first", "call_first")
            val second = functionCall("second", "call_second")
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, first),
                            ResponsesStreamEvent.OutputItemDone(1, second),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                        )
                    }
                },
                storage = storage,
            )

            agent.appendUserMessage(userMessage("Run both.").content)
            agent.requestResponseApi()

            val beforeClear = storage.latestIndex()
            val cleared = agent.clearPending()
            assertEquals(beforeClear + 2, cleared)
            assertEquals(failedTool(first, "user interrupt"), storage.getWorkEventExact(cleared - 1))
            assertEquals(listOf(pendingTool(second)), storage.getUnstableExact(cleared - 1))
            assertEquals(failedTool(second, "user interrupt"), storage.getWorkEventExact(cleared))
            assertEquals(emptyList(), storage.getUnstableExact(cleared))
            assertEquals(KodexAgentStateValue.ToolCompleted, agent.state.value)
            assertEquals(cleared, agent.clearPending())
        }

        test("tool completions may arrive out of order") {
            val storage = storage()
            val first = functionCall("first", "call_first")
            val second = functionCall("second", "call_second")
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, first),
                            ResponsesStreamEvent.OutputItemDone(1, second),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                        )
                    }
                },
                storage = storage,
            )

            agent.appendUserMessage(userMessage("Run both.").content)
            agent.requestResponseApi()

            val secondCompleted = completedTool(second, "second result")
            val secondCompletedAt = agent.completeToolCall(secondCompleted)
            assertEquals(
                listOf(first.callId),
                checkNotNull(storage.getUnstableExact(secondCompletedAt)).filterIsInstance<PendingToolCall>().map { it.callId },
            )
            assertEquals(KodexAgentStateValue.ToolPending(listOf(pendingTool(first))), agent.state.value)

            val firstCompleted = completedTool(first, "first result")
            val firstCompletedAt = agent.completeToolCall(firstCompleted)
            assertEquals(secondCompletedAt + 1, firstCompletedAt)
            assertEquals(emptyList(), storage.getUnstableExact(firstCompletedAt))
            assertEquals(secondCompleted, storage.getWorkEventExact(secondCompletedAt))
            assertEquals(firstCompleted, storage.getWorkEventExact(firstCompletedAt))
            assertEquals(KodexAgentStateValue.ToolCompleted, agent.state.value)
        }

        test("next request projects stable completion and omits obsolete unstable call") {
            val storage = storage()
            val requests = mutableListOf<ResponsesApiRequest>()
            val call = functionCall("echo", "call_1")
            var requestNumber = 0
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse { request ->
                        requests += request
                        requestNumber += 1
                        if (requestNumber == 1) {
                            flowOf(
                                ResponsesStreamEvent.OutputItemDone(0, call),
                                ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                            )
                        } else {
                            flowOf(
                                ResponsesStreamEvent.OutputItemDone(0, assistantMessage("Finished.")),
                                ResponsesStreamEvent.Completed(Response(id = "response_2", endTurn = true)),
                            )
                        }
                    }
                },
                storage = storage,
            )

            val user = userMessage("Run.")
            agent.appendUserMessage(user.content)
            agent.requestResponseApi()
            val completed = completedTool(call, "result")
            agent.completeToolCall(completed)
            agent.requestResponseApi()

            assertEquals(
                listOf(user) + completed.toResponseHistoryItems(),
                requests[1].input.takeLast(3),
            )
        }

        test("hosted server tool search is stored as one paired stable event") {
            val storage = storage()
            val call = ResponseItem.ServerToolSearchCall(
                id = ResponseItemId("search_call"),
                status = "completed",
                arguments = buildJsonObject { put("query", "tools") },
            )
            val output = ResponseItem.ServerToolSearchOutput(
                id = ResponseItemId("search_output"),
                status = "completed",
                tools = emptyList(),
            )
            val assistant = assistantMessage("No tool found.")
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, call),
                            ResponsesStreamEvent.OutputItemDone(1, output),
                            ResponsesStreamEvent.OutputItemDone(2, assistant),
                            ResponsesStreamEvent.Completed(Response(id = "response_1")),
                        )
                    }
                },
                storage = storage,
            )

            agent.appendUserMessage(userMessage("Search tools.").content)
            agent.requestResponseApi()

            assertEquals(listOf(PendingServerToolSearch(call)), storage.getUnstableAt(2))
            assertEquals(StableServerToolSearch(call, output), storage.getWorkEventAt(3))
            assertEquals(emptyList(), storage.getUnstableAt(3))
            assertEquals(assistantEvent("No tool found."), storage.getIndexEntryAt(4))
            assertEquals(KodexAgentStateValue.AssistantMessage, agent.state.value)
        }

        test("unpaired server tool search remains in unstable history") {
            val storage = storage()
            val call = ResponseItem.ServerToolSearchCall(
                arguments = buildJsonObject { put("query", "tools") },
            )
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, call),
                            ResponsesStreamEvent.Completed(Response(id = "response_1")),
                        )
                    }
                },
                storage = storage,
            )
            agent.appendUserMessage(userMessage("Search tools.").content)

            assertFailsWith<IllegalStateException> {
                agent.requestResponseApi()
            }
            assertEquals(listOf(1), storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.IndexTypes).map { it.index })
            assertEquals(listOf(PendingServerToolSearch(call)), storage.getUnstableAt(2))
        }

        test("model input excludes unstable clean events") {
            val storage = storage()
            val user = userMessage("Retry without the incomplete tool call.")
            val call = ResponseItem.ServerToolSearchCall(
                arguments = buildJsonObject { put("query", "tools") },
            )
            storage.commit(StableUserMessage(user.content))
            storage.commit(UnstableSnapshot(listOf(PendingServerToolSearch(call))))
            val requests = mutableListOf<ResponsesApiRequest>()
            val responseError = ResponseError(
                message = "Retryable failure.",
                code = "vendor_code",
                type = "vendor_type",
            )
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse { request ->
                        requests += request
                        flowOf(ResponsesStreamEvent.Failed(FailedResponse(responseError, id = "resp_failed_fixture")))
                    }
                },
                storage = storage,
            )

            assertEquals(RequestFinish.Retryable, agent.requestResponseApi())
            assertEquals(OpenAiFailureTermination.ResponseFailed, agent.lastResponseFailure?.termination)
            assertEquals(null, agent.lastResponseFailure?.reason)
            assertEquals("vendor_code", agent.lastResponseFailure?.errorCode)
            assertEquals("vendor_type", agent.lastResponseFailure?.errorType)
            assertEquals("Retryable failure.", agent.lastResponseFailure?.errorMessage)
            assertEquals("resp_failed_fixture", agent.lastResponseFailure?.responseId)
            assertEquals(user, requests.single().input.last())
            assertTrue(requests.single().input.none { item -> item is ResponseItem.ServerToolSearchCall })
        }

        test("explicit moderation failure escapes instead of requesting an agent retry") {
            val storage = storage()
            var attempts = 0
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        attempts++
                        flowOf(
                            ResponsesStreamEvent.Failed(
                                FailedResponse(ResponseError(code = "content_policy_violation", type = "vendor_type", message = "vendor message")),
                            ),
                        )
                    }
                },
                storage = storage,
            )
            agent.appendUserMessage(userMessage("test").content)
            val failure = assertFailsWith<OpenAiModerationBlockedException> { agent.requestResponseApi() }
            assertEquals("vendor_type", failure.failureDiagnostic?.errorType)
            assertEquals("vendor message", failure.failureDiagnostic?.errorMessage)
            assertEquals(1, attempts)
        }

        test("missing terminal and incomplete reasons are safely distinguished") {
            val storage = storage()
            var calls = 0
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        calls++
                        when (calls) {
                            1 -> flowOf(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "server_error"), id = "resp_previous_fixture")))
                            2 -> flowOf()
                            else -> flowOf(ResponsesStreamEvent.Incomplete(IncompleteResponse(IncompleteDetails("max_output_tokens"), id = "resp_incomplete_fixture")))
                        }
                    }
                },
                storage = storage,
            )
            agent.appendUserMessage(userMessage("example").content)
            assertEquals(RequestFinish.Retryable, agent.requestResponseApi())
            assertEquals("resp_previous_fixture", agent.lastResponseFailure?.responseId)
            assertEquals(RequestFinish.Retryable, agent.requestResponseApi())
            assertEquals(OpenAiFailureTermination.MissingTerminal, agent.lastResponseFailure?.termination)
            assertEquals(null, agent.lastResponseFailure?.requestId)
            assertEquals(null, agent.lastResponseFailure?.responseId)
            assertEquals(null, agent.lastResponseFailure?.errorCode)
            assertFailsWith<OpenAiResponseStreamIncompleteException> { agent.requestResponseApi() }
            assertEquals(OpenAiFailureTermination.ResponseIncomplete, agent.lastResponseFailure?.termination)
            assertEquals(OpenAiFailureReason.MaxOutputTokens, agent.lastResponseFailure?.reason)
            assertEquals("max_output_tokens", agent.lastResponseFailure?.incompleteReason)
            assertEquals("resp_incomplete_fixture", agent.lastResponseFailure?.responseId)
        }

        test("missing terminal retains structured fields from the latest response object") {
            val storage = storage()
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        flowOf(ResponsesStreamEvent.InProgress(Response(
                            id = "resp_partial",
                            status = "incomplete",
                            error = ResponseError(code = "vendor_code", type = "vendor_type", message = "vendor message"),
                            incompleteDetails = IncompleteDetails("vendor_reason"),
                        )))
                    }
                },
                storage = storage,
            )
            agent.appendUserMessage(userMessage("example").content)
            assertEquals(RequestFinish.Retryable, agent.requestResponseApi())
            assertEquals(OpenAiFailureTermination.MissingTerminal, agent.lastResponseFailure?.termination)
            assertEquals("resp_partial", agent.lastResponseFailure?.responseId)
            assertEquals("vendor_code", agent.lastResponseFailure?.errorCode)
            assertEquals("vendor_type", agent.lastResponseFailure?.errorType)
            assertEquals("vendor message", agent.lastResponseFailure?.errorMessage)
            assertEquals("vendor_reason", agent.lastResponseFailure?.incompleteReason)
        }

        test("forced compaction stores a point and work output and resets reported usage to zero") {
            val storage = storage()
            val compaction = ResponseItem.Compaction(encryptedContent = "compact")
            val compactRequests = mutableListOf<ResponsesApiRequest>()
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createRemoteCompactionV2Response { request ->
                        compactRequests += request
                        val threadId = requireNotNull(request.clientMetadata?.threadId)
                        assertEquals(
                            storage.getSettingsAt(0).codexRequestWindowId(threadId),
                            request.clientMetadata?.windowId,
                        )
                        RemoteCompactionV2Response(
                            compactionOutput = compaction,
                            completedResponse = Response(
                                id = "compact_response",
                                usage = TokenUsage(10, 1, 11),
                            ),
                        )
                    }
                },
                storage = storage,
            )

            val user = userMessage("Compact this context.")
            agent.appendUserMessage(user.content)
            val compactIndex = agent.forcedCompact()

            val stableCompaction = StableContextCompaction(
                id = compaction.id,
                encryptedContent = compaction.encryptedContent,
                retainedItems = listOf(StableUserMessage(user.content)),
            )
            assertEquals(
                listOf(stableCompaction),
                storage.activeMessageWindowAt(compactIndex),
            )
            assertEquals(
                listOf(user, compaction),
                storage.activeMessageWindowAt(compactIndex)
                    .flatMap { event -> event.toResponseHistoryItems() },
            )
            assertEquals(stableCompaction, storage.getIndexEntryAt(compactIndex))
            assertEquals(0L, storage.getLlmRequestMetaAt(compactIndex).totalTokens)
            assertEquals(compactIndex, storage.getCommitAtOrBefore(Int.MAX_VALUE, AgentCommitType.LlmRequestMetaTypes)?.index)
            assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
            assertEquals(
                listOf(user, ResponseItem.CompactionTrigger),
                compactRequests.single().input,
            )
        }

        test("recompaction retains prior index events and new retained events") {
            val storage = storage()
            var compactionNumber = 0
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createRemoteCompactionV2Response { _ ->
                        compactionNumber += 1
                        RemoteCompactionV2Response(
                            compactionOutput = ResponseItem.Compaction(
                                encryptedContent = "compact-$compactionNumber",
                            ),
                            completedResponse = null,
                        )
                    }
                },
                storage = storage,
            )
            val firstUser = userEvent("Retain across both compactions.")
            val planUpdate = StablePlanUpdate(
                callId = "plan-1",
                arguments = UpdatePlanArgs(
                    explanation = "Keep the active plan.",
                    plan = listOf(
                        PlanItemArg("Retain clean events.", StepStatus.InProgress),
                    ),
                ),
            )
            val askUserEvent = StableAskUserEvent(
                askId = io.github.stream29.kodex.agentstorage.cleanmodels.AskId(1),
                arguments = RequestUserInputArgs(
                    questions = listOf(
                        RequestUserInputQuestion(
                            id = "scope",
                            header = "Scope",
                            question = "Which scope should be retained?",
                        ),
                    ),
                ),
                response = RequestUserInputResponse(
                    answers = mapOf("scope" to RequestUserInputAnswer(answers = listOf("all"))),
                ),
            )

            agent.modify { it.commit(firstUser) }
            agent.forcedCompact()
            agent.modify { mutable ->
                mutable.commit(planUpdate)
                mutable.commit(askUserEvent)
            }
            val compactIndex = agent.forcedCompact()

            val expectedCompaction = StableContextCompaction(
                encryptedContent = "compact-2",
                retainedItems = listOf(firstUser, planUpdate, askUserEvent),
            )
            assertEquals(
                listOf<AgentCommit>(expectedCompaction),
                storage.activeMessageWindowAt(compactIndex),
            )
            assertEquals(
                expectedCompaction,
                storage.getIndexEntryAt(compactIndex),
            )
        }

        test("forced compaction writes zero when completed response omits usage") {
            val storage = storage()
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createRemoteCompactionV2Response { _ ->
                        RemoteCompactionV2Response(
                            compactionOutput = ResponseItem.Compaction(encryptedContent = "compact"),
                            completedResponse = Response(id = "compact_response"),
                        )
                    }
                },
                storage = storage,
            )
            agent.appendUserMessage(userMessage("Compact without usage.").content)
            storage.commit(LlmRequestMeta.Response(90L, elapsedNanoseconds = 1_000_000L, outputTokens = 0))

            val compactIndex = agent.forcedCompact()

            assertEquals(0L, storage.getLlmRequestMetaAt(compactIndex).totalTokens)
            assertEquals(compactIndex, storage.getCommitAtOrBefore(Int.MAX_VALUE, AgentCommitType.LlmRequestMetaTypes)?.index)
        }

        test("settings updates can commit while remote compaction is in flight") {
            val storage = storage()
            val compactionStarted = CompletableDeferred<Unit>()
            val releaseCompaction = CompletableDeferred<Unit>()
            val compactionItem = ResponseItem.Compaction(encryptedContent = "queued-compaction")
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createRemoteCompactionV2Response { _ ->
                        compactionStarted.complete(Unit)
                        releaseCompaction.await()
                        RemoteCompactionV2Response(compactionItem, null)
                    }
                },
                storage = storage,
            )
            val user = userMessage("Compact before updating settings.")
            agent.appendUserMessage(user.content)
            val compaction = async(start = CoroutineStart.UNDISPATCHED) {
                agent.forcedCompact()
            }
            compactionStarted.await()

            val settingsUpdate = async(start = CoroutineStart.UNDISPATCHED) {
                agent.updateSettings(settings().copy(name = "After compaction"))
            }
            val settingsAt = settingsUpdate.await()
            assertEquals(2, settingsAt)

            releaseCompaction.complete(Unit)
            val compactedAt = compaction.await()

            assertTrue(settingsAt < compactedAt)
            assertEquals(
                StableContextCompaction(
                    id = compactionItem.id,
                    encryptedContent = compactionItem.encryptedContent,
                    retainedItems = listOf(StableUserMessage(user.content)),
                ),
                storage.getIndexEntryAt(compactedAt),
            )
            assertEquals("After compaction", storage.getSettingsAt(settingsAt).name)
            assertEquals("After compaction", storage.getSettingsAt(compactedAt).name)
            assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
        }

        test("post-compaction request projects checkpoint without duplicate marker") {
            val storage = storage()
            val requests = mutableListOf<ResponsesApiRequest>()
            val compaction = ResponseItem.Compaction(encryptedContent = "compact")
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createRemoteCompactionV2Response { _ ->
                        RemoteCompactionV2Response(compaction, null)
                    }
                    createResponse { request ->
                        requests += request
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, assistantMessage("After.")),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = true)),
                        )
                    }
                },
                storage = storage,
            )

            val user = userMessage("Before.")
            agent.appendUserMessage(user.content)
            agent.forcedCompact()
            agent.requestResponseApi()

            assertEquals(listOf(user, compaction), requests.single().input.takeLast(2))
            assertEquals(assistantEvent("After."), storage.getIndexEntryAt(5))
        }

        test("user message after final assistant rotates the settings turn id") {
            val storage = storage()
            val agent = KodexAgentState(
                client = mockOpenAiClient(),
                storage = storage,
            )

            val firstTurn = storage.getSettingsAt(0).turnId
            assertEquals(1, agent.appendUserMessage(userMessage("First.").content))
            agent.modify { mutable ->
                mutable.commit(assistantEvent("Final."))
            }
            assertEquals(3, agent.appendUserMessage(userMessage("Second.").content))

            assertEquals(userEvent("First."), storage.getIndexEntryAt(1))
            assertEquals(userEvent("Second."), storage.getIndexEntryAt(3))
            assertNotEquals(firstTurn, storage.getSettingsAt(3).turnId)
            assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
        }

        test("consecutive user messages keep the turn opened by the first steer") {
            val storage = storage()
            val agent = KodexAgentState(
                client = mockOpenAiClient(),
                storage = storage,
            )

            agent.appendUserMessage(userMessage("First.").content)
            agent.modify { mutable ->
                mutable.commit(assistantEvent("Final."))
            }
            agent.appendUserMessage(userMessage("Steer one.").content)
            val steerTurn = storage.getSettingsAt(3).turnId
            agent.appendUserMessage(userMessage("Steer two.").content)

            assertEquals(steerTurn, storage.getSettingsAt(4).turnId)
            assertTrue(storage.getSettingsExact(4) == null)
        }

        test("a terminal exited steer opens one new turn and restores user state on reload") {
            val storage = storage()
            val agent = KodexAgentState(client = mockOpenAiClient(), storage = storage)
            agent.appendUserMessage(userMessage("Start.").content)
            agent.modify { it.commit(assistantEvent("Final.")) }
            val oldTurn = storage.getSettingsAt(agent.latestIndex.value).turnId
            val stop = StableTerminalExitedEvent(
                sessionId = 7,
                name = "build",
                command = "make",
                exitCode = 0,
            )
            val secondStop = stop.copy(sessionId = 8)

            agent.steer(listOf(stop, secondStop))
            assertEquals(listOf(stop, secondStop), agent.consumeSteer())
            val latest = agent.latestIndex.value
            assertEquals(stop, storage.getWorkEventExact(latest - 1))
            assertEquals(secondStop, storage.getWorkEventExact(latest))
            val newTurn = storage.getSettingsAt(latest - 1).turnId
            assertNotEquals(oldTurn, newTurn)
            assertEquals(newTurn, storage.getSettingsAt(latest).turnId)
            assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)

            val reloaded = KodexAgentState(client = mockOpenAiClient(), storage = storage)
            assertEquals(KodexAgentStateValue.UserMessage, reloaded.state.value)
        }

        test("active request publishes streaming item state before completion") {
            val storage = storage()
            val addedItem = ResponseItem.Message(
                id = ResponseItemId("message_1"),
                role = MessageRole.Assistant,
                content = emptyList(),
            )
            val added = ResponsesStreamEvent.OutputItemAdded(0, addedItem)
            val release = CompletableDeferred<Unit>()
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        flow {
                            emit(added)
                            release.await()
                            emit(
                                ResponsesStreamEvent.OutputItemDone(
                                    0,
                                    addedItem.copy(content = listOf(ContentItem.OutputText("hello"))),
                                ),
                            )
                            emit(ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = true)))
                        }
                    }
                },
                storage = storage,
            )

            agent.appendUserMessage(userMessage("Stream.").content)
            val running = async(start = CoroutineStart.UNDISPATCHED) {
                agent.requestResponseApi()
            }
            val active = agent.state.first { value ->
                value is KodexAgentStateValue.RequestResponse.Message
            }
            val message = assertIs<KodexAgentStateValue.RequestResponse.Message>(active)
            assertEquals(listOf(AgentStreamEvent.MessageStarted(role = "assistant")), message.events.replayCache)

            release.complete(Unit)
            running.await()
            assertEquals(KodexAgentStateValue.AssistantMessage, agent.state.value)
        }

        test("settings update commits during an active response and applies to the next request") {
            val storage = storage()
            val updatedModel = OpenAiModelId("updated-model")
            val requests = mutableListOf<ResponsesApiRequest>()
            val requestStarted = CompletableDeferred<Unit>()
            val releaseFirstRequest = CompletableDeferred<Unit>()
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse { request ->
                        requests += request
                        if (requests.size == 1) {
                            flow {
                                requestStarted.complete(Unit)
                                releaseFirstRequest.await()
                                emit(ResponsesStreamEvent.OutputItemDone(0, assistantMessage("First.")))
                                emit(ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = true)))
                            }
                        } else {
                            flowOf(
                                ResponsesStreamEvent.OutputItemDone(0, assistantMessage("Second.")),
                                ResponsesStreamEvent.Completed(Response(id = "response_2", endTurn = true)),
                            )
                        }
                    }
                },
                storage = storage,
            )
            agent.appendUserMessage(userMessage("Use the initial model.").content)
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                agent.requestResponseApi()
            }
            requestStarted.await()

            val settingsAt = agent.updateSettings(settings().withResponses { copy(providerConfig = providerConfig.copy(model = updatedModel)) })

            assertEquals(2, settingsAt)
            assertEquals(updatedModel, storage.getSettingsAt(settingsAt).responsesRunner.providerConfig.model)
            assertIs<KodexAgentStateValue.RequestResponse>(agent.state.value)
            assertFalse(first.isCompleted)

            releaseFirstRequest.complete(Unit)
            first.await()
            assertEquals(assistantEvent("First."), storage.getIndexEntryAt(3))

            agent.requestResponseApi()

            assertEquals(
                listOf(OpenAiModelId("test-model"), updatedModel),
                requests.map(ResponsesApiRequest::model),
            )
        }

        test("cancelled active response restores stable state after a settings update") {
            val storage = storage()
            val requestStarted = CompletableDeferred<Unit>()
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        flow {
                            requestStarted.complete(Unit)
                            awaitCancellation()
                        }
                    }
                },
                storage = storage,
            )
            agent.appendUserMessage(userMessage("Cancel this request.").content)
            val running = async(start = CoroutineStart.UNDISPATCHED) {
                agent.requestResponseApi()
            }
            requestStarted.await()

            val settingsAt = agent.updateSettings(settings().copy(name = "Updated while active"))
            running.cancel()
            running.join()

            assertTrue(running.isCancelled)
            assertEquals(settingsAt, agent.latestIndex.value)
            assertEquals("Updated while active", storage.getSettingsAt(settingsAt).name)
            assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
        }

        test("concurrent request is rejected from the active response state") {
            val storage = storage()
            val call = functionCall("echo", "call_blocks_next_request")
            val firstRequestReachedPending = CompletableDeferred<Unit>()
            val releaseFirstRequest = CompletableDeferred<Unit>()
            var requestCount = 0
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        requestCount += 1
                        flow {
                            emit(ResponsesStreamEvent.OutputItemDone(0, call))
                            firstRequestReachedPending.complete(Unit)
                            releaseFirstRequest.await()
                            emit(ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)))
                        }
                    }
                },
                storage = storage,
            )
            agent.appendUserMessage(userMessage("Run one request.").content)
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                agent.requestResponseApi()
            }
            firstRequestReachedPending.await()

            val failure = assertFailsWith<KodexAgentStateInvalidTransitionException> {
                agent.requestResponseApi()
            }
            assertIs<KodexAgentStateValue.RequestResponse>(failure.currentState)
            assertIs<KodexAgentStateValue.RequestResponse>(agent.state.value)
            assertEquals(1, requestCount)

            releaseFirstRequest.complete(Unit)
            first.await()

            assertIs<KodexAgentStateValue.ToolPending>(agent.state.value)
        }

        test("provider completed work tools reconstruct ToolCompleted state") {
            val completedEvents = listOf(
                StableServerToolSearch(
                    call = ResponseItem.ServerToolSearchCall(
                        id = ResponseItemId("search_call"),
                        status = "completed",
                        arguments = buildJsonObject { put("query", "tools") },
                    ),
                    output = ResponseItem.ServerToolSearchOutput(
                        id = ResponseItemId("search_output"),
                        status = "completed",
                        tools = emptyList(),
                    ),
                ),
                StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed")),
                StableImageGenerationCall(
                    ResponseItem.ImageGenerationCall(id = ResponseItemId("img_1"), status = "completed", result = "b64"),
                ),
            )
            for (completed in completedEvents) {
                val storage = storage()
                storage.commit(userEvent("Search or generate."))
                storage.commit(completed)
                val reopened = KodexAgentState(
                    client = mockOpenAiClient {},
                    storage = storage,
                )
                assertEquals(KodexAgentStateValue.ToolCompleted, reopened.state.value)
            }
        }
    }
}

private fun settings(): KodexAgentSettings =
    testResponsesSettings(model = OpenAiModelId("test-model"))

private fun storage(): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage(settings())

private fun userMessage(text: String): ResponseItem.Message =
    ResponseItem.Message(
        role = MessageRole.User,
        content = listOf(ContentItem.InputText(text)),
    )

private fun assistantMessage(text: String): ResponseItem.Message =
    ResponseItem.Message(
        role = MessageRole.Assistant,
        content = listOf(ContentItem.OutputText(text)),
    )

private fun userEvent(text: String): StableUserMessage =
    StableUserMessage(userMessage(text).content)

private fun assistantEvent(text: String): StableAssistantMessage =
    StableAssistantMessage(assistantMessage(text).content)

private fun functionCall(
    name: String,
    callId: String,
    arguments: String = """{"path":"$name.png"}""",
): ResponseItem.FunctionCall =
    ResponseItem.FunctionCall(
        id = ResponseItemId("item_$callId"),
        name = ReadMediaTools.Name,
        arguments = arguments,
        callId = callId,
    )

private fun completedTool(
    call: ResponseItem.FunctionCall,
    result: String,
): StableReadMedia =
    StableReadMedia(
        callId = call.callId,
        itemId = call.id,
        arguments = OpenAiJsonCodec.decodeFromString(ReadMediaToolArguments.serializer(), call.arguments),
        result = StableReadMediaResult.Success(
            ReadMediaToolOutput(
                imageUrl = "data:image/png;base64,$result",
                detail = MediaDetail.High,
            ),
        ),
    )

private fun failedTool(
    call: ResponseItem.FunctionCall,
    result: String,
): StableReadMedia =
    StableReadMedia(
        callId = call.callId,
        itemId = call.id,
        arguments = OpenAiJsonCodec.decodeFromString(ReadMediaToolArguments.serializer(), call.arguments),
        result = StableReadMediaResult.Failure(result),
    )

private fun pendingTool(call: ResponseItem.FunctionCall): PendingReadMedia =
    PendingReadMedia(
        callId = call.callId,
        itemId = call.id,
        arguments = OpenAiJsonCodec.decodeFromString(ReadMediaToolArguments.serializer(), call.arguments),
    )

private suspend fun KodexAgentStateContract.appendUserMessage(
    message: ResponseItem.Message,
): Int {
    require(message.role == MessageRole.User)
    return appendUserMessage(message.content)
}

internal suspend fun KodexAgentStorage.getIndexEntryExact(index: Int): IndexCommit? =
    getCommitExact(index, AgentCommitType.IndexTypes)?.commit as? IndexCommit

internal suspend fun KodexAgentStorage.getIndexEntryAt(index: Int): IndexCommit =
    requireNotNull(getCommitAtOrBefore(index, AgentCommitType.IndexTypes)?.commit as? IndexCommit)

internal suspend fun KodexAgentStorage.getWorkEventExact(index: Int): WorkCommit? =
    getCommitExact(index, AgentCommitType.WorkTypes)?.commit as? WorkCommit

internal suspend fun KodexAgentStorage.getWorkEventAt(index: Int): WorkCommit =
    requireNotNull(getCommitAtOrBefore(index, AgentCommitType.WorkTypes)?.commit as? WorkCommit)

internal suspend fun KodexAgentStorage.getSettingsExact(index: Int): KodexAgentSettings? =
    getCommitExact(index, AgentCommitType.SettingsTypes)?.commit as? KodexAgentSettings

internal suspend fun KodexAgentStorage.getLlmRequestMetaAt(index: Int): LlmRequestMeta =
    requireNotNull(getLlmRequestMetaAtOrNull(index))

internal suspend fun KodexAgentStorage.getUnstableExact(index: Int): List<PendingRecord>? =
    (getCommitExact(index, AgentCommitType.UnstableTypes)?.commit as? UnstableSnapshot)?.events

internal suspend fun KodexAgentStorage.getUnstableAt(index: Int): List<PendingRecord> =
    requireNotNull(getUnstableAtOrNull(index))

internal suspend fun KodexAgentStorage.getTimestampExact(index: Int): kotlin.time.Instant? =
    getCommitExact(index)?.createdAt?.takeIf { it != kotlin.time.Instant.DISTANT_PAST }

internal suspend fun KodexAgentStorage.getTimestampAt(index: Int): kotlin.time.Instant =
    requireNotNull(getCommitAtOrBefore(index)?.createdAt?.takeIf { it != kotlin.time.Instant.DISTANT_PAST })
