package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AgentResponseRetryLimitExceededException
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.KodexAgentState as AgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import io.github.stream29.kodex.tool.contract.typedTool
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.schema.json.PropertyBuilder
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val compactionSteerTest by testSuite {
    test("empty state receives ordered input and duplicates before first sampling") {
        runTest {
            withSteerRuntime {
                val input = listOf(user("first"), user("same"), user("same"))
                state.steer(input)
                val turnId = storage.getSettingsAt(storage.latestIndex()).turnId

                runtime.resume()
                runtime.resume()

                assertEquals(input, userHistory())
                assertEquals(input.map { it.toResponseHistoryItems().single() }, requests.first().input.takeLast(3))
                assertEquals(turnId, storage.getSettingsAt(storage.latestIndex()).turnId)
                assertTrue(pendingSteer().isEmpty())
            }
        }
    }

    test("assistant state accepts steer and retains the existing turn identity rule") {
        runTest {
            withSteerRuntime {
                state.modify { it.commit(StableAssistantMessage(content("finished"))) }
                val turnId = storage.getSettingsAt(storage.latestIndex()).turnId
                state.steer(listOf(user("continue")))

                runtime.resume()

                assertEquals(listOf(user("continue")), userHistory())
                assertNotEquals(turnId, storage.getSettingsAt(storage.latestIndex()).turnId)
            }
        }
    }

    test("agent-message input is persisted unchanged without becoming a user message") {
        runTest {
            withSteerRuntime {
                val input = StableAgentMessage(
                    author = "/root/worker",
                    recipient = "/root",
                    content = listOf(AgentMessageInputContent.InputText("done")),
                )
                state.steer(listOf(input))

                runtime.resume()

                assertEquals(input, storage.getCommitAtOrBefore(2, AgentCommitType.IndexTypes)?.commit)
                assertTrue(userHistory().isEmpty())
                assertTrue(pendingSteer().isEmpty())
            }
        }
    }

    test("retracted input is not injected or recreated") {
        runTest {
            withSteerRuntime {
                state.appendUserMessage(content("initial"))
                state.steer(listOf(user("retracted")))
                clearSteer()

                runtime.resume()

                assertEquals(listOf(user("initial")), userHistory())
                assertEquals(1, requests.size)
            }
        }
    }

    test("continued response receives late input inside the inner sampling loop") {
        runTest {
            withSteerRuntime(
                response = { count, _ -> completedFlow(endTurn = count != 1) },
                wrapState = { delegate ->
                    object : AgentState by delegate {
                        override suspend fun requestResponseApi(): RequestFinish =
                            delegate.requestResponseApi().also { finish ->
                                if (finish == RequestFinish.Continue) delegate.steer(listOf(user("adjust")))
                            }
                    }
                },
            ) {
                state.appendUserMessage(content("initial"))

                runtime.resume()

                assertEquals(2, requests.size)
                assertEquals(listOf("initial", "adjust"), requests[1].userTexts())
                assertEquals(listOf(user("initial"), user("adjust")), userHistory())
            }
        }
    }

    test("retryable response receives late input before retrying") {
        runTest {
            withSteerRuntime(
                response = { count, _ -> if (count == 1) emptyFlow() else completedFlow() },
                wrapState = { delegate ->
                    object : AgentState by delegate {
                        override suspend fun requestResponseApi(): RequestFinish =
                            delegate.requestResponseApi().also { finish ->
                                if (finish == RequestFinish.Retryable) delegate.steer(listOf(user("retry with this")))
                            }
                    }
                },
            ) {
                state.appendUserMessage(content("initial"))

                runtime.resume()

                assertEquals(2, requests.size)
                assertEquals(listOf("initial", "retry with this"), requests[1].userTexts())
            }
        }
    }

    test("finished response with late input samples again before returning") {
        runTest {
            withSteerRuntime(
                response = { count, _ ->
                    if (count == 1) flowOf(
                        ResponsesStreamEvent.OutputItemDone(0, assistant("first", MessagePhase.FinalAnswer)),
                        ResponsesStreamEvent.Completed(Response(id = "first", endTurn = true)),
                    ) else completedFlow()
                },
                wrapState = { delegate ->
                    object : AgentState by delegate {
                        var invocation = 0
                        override suspend fun requestResponseApi(): RequestFinish =
                            delegate.requestResponseApi().also {
                                if (++invocation == 1) delegate.steer(listOf(user("late")))
                            }
                    }
                },
            ) {
                state.appendUserMessage(content("initial"))
                val turnId = storage.getSettingsAt(storage.latestIndex()).turnId

                runtime.resume()

                assertEquals(2, requests.size)
                assertEquals(listOf("initial", "late"), requests[1].userTexts())
                assertNotEquals(turnId, storage.getSettingsAt(storage.latestIndex()).turnId)
            }
        }
    }

    test("steer preempts a multi-item request and waits for cleanup before claiming") {
        runTest {
            val generating = CompletableDeferred<Unit>()
            val cleaning = CompletableDeferred<Unit>()
            val releaseCleanup = CompletableDeferred<Unit>()
            withSteerRuntime(response = { count, _ ->
                if (count == 1) flow {
                    emit(ResponsesStreamEvent.OutputItemDone(0, assistant("committed", MessagePhase.Commentary)))
                    emit(ResponsesStreamEvent.OutputItemAdded(1, toolCall(arguments = "{")))
                    generating.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        cleaning.complete(Unit)
                        withContext(NonCancellable) { releaseCleanup.await() }
                    }
                } else completedFlow()
            }) {
                state.appendUserMessage(content("initial"))
                val turnId = storage.getSettingsAt(storage.latestIndex()).turnId
                val running = async { runtime.resume() }
                generating.await()
                state.steer(listOf(user("first")))
                cleaning.await()

                try {
                    assertEquals(1, requests.size)
                    assertEquals(listOf(user("first")), pendingSteer())
                    assertIs<KodexAgentStateValue.RequestResponse>(state.state.value)
                    state.steer(listOf(user("second"), user("second")))
                } finally {
                    releaseCleanup.complete(Unit)
                }
                running.await()

                assertEquals(2, requests.size)
                assertEquals(listOf("initial", "first", "second", "second"), requests[1].userTexts())
                assertFalse(requests[1].input.any { it is ResponseItem.ToolCall })
                assertEquals(
                    1,
                    storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.IndexTypes)
                        .count { it.commit is StableAssistantMessage },
                )
                assertEquals(turnId, storage.getSettingsAt(storage.latestIndex()).turnId)
                assertTrue(pendingSteer().isEmpty())
                assertEquals(KodexAgentStateValue.UserMessage, state.state.value)
            }
        }
    }

    test("a committed tool call winning the race leaves steer queued until completion") {
        runTest {
            val committed = CompletableDeferred<Unit>()
            withSteerRuntime(response = { count, _ ->
                if (count == 1) flow {
                    emit(ResponsesStreamEvent.OutputItemDone(0, toolCall()))
                    committed.complete(Unit)
                    awaitCancellation()
                } else completedFlow()
            }) {
                state.appendUserMessage(content("initial"))
                val running = async { runtime.resume() }
                committed.await()
                state.steer(listOf(user("after tool")))
                running.await()

                // The full runtime completes the unowned call before accepting the queued input.
                assertEquals(2, requests.size)
                assertEquals(listOf("initial", "after tool"), requests[1].userTexts())
                assertEquals(1, requests[1].input.filterIsInstance<ResponseItem.FunctionCall>().size)
                assertEquals(1, requests[1].input.filterIsInstance<ResponseItem.FunctionCallOutput>().size)
                val output = requests[1].input.indexOfFirst { it is ResponseItem.FunctionCallOutput }
                val steer = requests[1].input.indexOf(user("after tool").toResponseHistoryItems().single())
                assertTrue(output < steer)
                assertTrue(pendingSteer().isEmpty())
            }
        }
    }

    test("explicit resume heals orphaned pending calls before claiming input and sampling") {
        runTest {
            withSteerRuntime {
                state.appendUserMessage(content("initial"))
                state.modify { storage ->
                    storage.commit(
                        UnstableSnapshot(
                            listOf(
                                PendingReadMedia(
                                    callId = "pending",
                                    arguments = ReadMediaToolArguments(path = "img.png"),
                                ),
                            ),
                        ),
                    )
                }
                state.steer(listOf(user("retain")))

                runtime.resume()

                val request = requests.single()
                assertEquals(listOf("initial", "retain"), request.userTexts())
                val output = request.input.indexOfFirst { it is ResponseItem.FunctionCallOutput && it.callId == "pending" }
                val steer = request.input.indexOf(user("retain").toResponseHistoryItems().single())
                assertTrue(output in 0..<steer)
                assertTrue(pendingSteer().isEmpty())
            }
        }
    }

    test("retraction after wake causes no delivery and no repeated stale preemption") {
        runTest {
            val generating = CompletableDeferred<Unit>()
            val cleaning = CompletableDeferred<Unit>()
            val releaseCleanup = CompletableDeferred<Unit>()
            withSteerRuntime(response = { count, _ ->
                if (count == 1) flow {
                    generating.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        cleaning.complete(Unit)
                        withContext(NonCancellable) { releaseCleanup.await() }
                    }
                } else completedFlow()
            }) {
                state.appendUserMessage(content("initial"))
                val running = async { runtime.resume() }
                generating.await()
                state.steer(listOf(user("retract")))
                cleaning.await()
                try {
                    clearSteer()
                } finally {
                    releaseCleanup.complete(Unit)
                }
                running.await()

                assertEquals(2, requests.size)
                assertEquals(listOf(user("initial")), userHistory())
                assertTrue(pendingSteer().isEmpty())
            }
        }
    }

    test("stop cancels the sampling wait without consuming newly queued input") {
        runTest {
            val generating = CompletableDeferred<Unit>()
            withSteerRuntime(response = { _, _ -> flow {
                generating.complete(Unit)
                awaitCancellation()
            } }) {
                state.appendUserMessage(content("initial"))
                val running = async { runtime.resume() }
                generating.await()

                running.cancel()
                state.steer(listOf(user("keep")))
                assertFailsWith<CancellationException> { running.await() }

                assertEquals(listOf(user("keep")), pendingSteer())
                assertEquals(listOf(user("initial")), userHistory())
                assertEquals(KodexAgentStateValue.UserMessage, state.state.value)
            }
        }
    }

    test("a request cleanup failure is not swallowed as successful preemption") {
        runTest {
            val generating = CompletableDeferred<Unit>()
            val failure = IllegalStateException("cleanup failed")
            withSteerRuntime(response = { _, _ -> flow {
                generating.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    throw failure
                }
            } }) {
                state.appendUserMessage(content("initial"))
                supervisorScope {
                    val running = async { runtime.resume() }
                    generating.await()
                    state.steer(listOf(user("retain on failure")))
                    assertEquals(failure.message, assertFailsWith<IllegalStateException> { running.await() }.message)
                }

                assertEquals(1, requests.size)
                assertEquals(listOf(user("retain on failure")), pendingSteer())
                assertEquals(KodexAgentStateValue.UserMessage, state.state.value)
            }
        }
    }

    test("unrelated request cancellation remains cancellation even with pending steer") {
        runTest {
            val cancellation = CancellationException("provider cancelled")
            withSteerRuntime(response = { _, _ -> flow {
                throw cancellation
            } }) {
                state.appendUserMessage(content("initial"))

                assertEquals(
                    cancellation.message,
                    assertFailsWith<CancellationException> { runtime.resume() }.message,
                )
                assertEquals(1, requests.size)
            }
        }
    }

    test("claimed input is persisted before stop finishes and no request starts") {
        runTest {
            val claimed = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            withSteerRuntime(wrapState = { delegate ->
                object : AgentState by delegate {
                    override suspend fun consumeSteer(): List<AgentCommit.Steerable> {
                        val consumed = delegate.consumeSteer()
                        claimed.complete(Unit)
                        releaseWrite.await()
                        return consumed
                    }
                }
            }) {
                state.steer(listOf(user("claimed")))
                val running = async { runtime.resume() }
                claimed.await()
                try {
                    assertTrue(pendingSteer().isEmpty())
                    running.cancel()
                    assertFalse(running.isCompleted)
                } finally {
                    releaseWrite.complete(Unit)
                }
                assertFailsWith<CancellationException> { running.await() }

                assertEquals(listOf(user("claimed")), userHistory())
                assertTrue(requests.isEmpty())
            }
        }
    }

    test("delivery failure preserves committed prefix without replay or sampling") {
        runTest {
            val failure = IllegalStateException("write failed")
            withSteerRuntime(wrapState = { delegate ->
                object : AgentState by delegate {
                    override suspend fun consumeSteer(): List<AgentCommit.Steerable> {
                        val events = delegate.getPendingSteer()
                        (delegate.storage as InMemoryKodexAgentStorage).commit(
                            listOf(events.first()),
                        )
                        delegate.turnStore.clearControls(delegate.agentId ?: AgentId(0))
                        throw failure
                    }
                }
            }) {
                state.steer(listOf(user("committed"), user("not committed")))

                assertEquals(failure.message, assertFailsWith<IllegalStateException> { runtime.resume() }.message)

                assertEquals(listOf(user("committed")), userHistory())
                assertTrue(pendingSteer().isEmpty())
                assertTrue(requests.isEmpty())
            }
        }
    }

    test("input queued during automatic compaction is included in the next request") {
        runTest {
            val compacting = CompletableDeferred<Unit>()
            val releaseCompact = CompletableDeferred<Unit>()
            withSteerRuntime(
                settings = testResponsesSettings(model = OpenAiModelId("test-model"), autoCompactionTokenLimit = 20),
                compact = {
                    compacting.complete(Unit)
                    releaseCompact.await()
                    compactResponse()
                },
            ) {
                state.appendUserMessage(content("initial"))
                storage.commit(LlmRequestMeta.Response(20L, elapsedNanoseconds = 1_000_000L, outputTokens = 0))
                val running = async { runtime.resume() }
                compacting.await()
                state.steer(listOf(user("during compact")))

                assertEquals(listOf(user("during compact")), pendingSteer())
                assertEquals(KodexAgentStateValue.Compacting, state.state.value)
                releaseCompact.complete(Unit)
                running.await()

                assertEquals(1, compactRequests.size)
                assertEquals(1, requests.size)
                assertEquals(listOf("initial", "during compact"), requests.single().userTexts())
                assertTrue(pendingSteer().isEmpty())
            }
        }
    }

    test("input queued during mid-turn compaction is included before continuation") {
        runTest {
            val compacting = CompletableDeferred<Unit>()
            val releaseCompact = CompletableDeferred<Unit>()
            withSteerRuntime(
                settings = testResponsesSettings(model = OpenAiModelId("test-model"), autoCompactionTokenLimit = 20),
                response = { count, _ ->
                    if (count == 1) flowOf(
                        ResponsesStreamEvent.Completed(
                            Response(id = "continue", endTurn = false, usage = TokenUsage(15, 5, 20)),
                        ),
                    ) else completedFlow()
                },
                compact = {
                    compacting.complete(Unit)
                    releaseCompact.await()
                    compactResponse()
                },
            ) {
                state.appendUserMessage(content("initial"))
                val running = async { runtime.resume() }
                compacting.await()
                try {
                    state.steer(listOf(user("mid-turn")))
                    assertEquals(1, requests.size)
                    assertEquals(KodexAgentStateValue.Compacting, state.state.value)
                } finally {
                    releaseCompact.complete(Unit)
                }
                running.await()

                assertEquals(1, compactRequests.size)
                assertEquals(2, requests.size)
                assertEquals(listOf("initial", "mid-turn"), requests[1].userTexts())
                assertTrue(pendingSteer().isEmpty())
            }
        }
    }

    test("steer preemption neither spends nor resets the existing retry budget") {
        runTest {
            val generating = CompletableDeferred<Unit>()
            withSteerRuntime(response = { count, _ ->
                if (count == CompactionRetryPolicy.maxRetries + 1) flow {
                    generating.complete(Unit)
                    awaitCancellation()
                } else emptyFlow()
            }) {
                state.appendUserMessage(content("initial"))
                supervisorScope {
                    val running = async { runtime.resume() }
                    generating.await()
                    state.steer(listOf(user("adjust")))
                    assertFailsWith<AgentResponseRetryLimitExceededException> { running.await() }
                }

                assertEquals(CompactionRetryPolicy.maxRetries + 2, requests.size)
                assertEquals(listOf("initial", "adjust"), requests.last().userTexts())
                assertEquals(listOf(user("initial"), user("adjust")), userHistory())
            }
        }
    }

    test("finished response with new input begins a fresh retry budget") {
        runTest {
            val firstFinish = CompactionRetryPolicy.maxRetries + 1
            withSteerRuntime(
                response = { count, _ ->
                    if (count == firstFinish || count == firstFinish * 2) completedFlow() else emptyFlow()
                },
                wrapState = { delegate ->
                    var finishes = 0
                    object : AgentState by delegate {
                        override suspend fun requestResponseApi(): RequestFinish =
                            delegate.requestResponseApi().also { finish ->
                                if (finish == RequestFinish.Finish && ++finishes == 1) {
                                    delegate.steer(listOf(user("next")))
                                }
                            }
                    }
                },
            ) {
                state.appendUserMessage(content("initial"))

                runtime.resume()

                assertEquals(firstFinish * 2, requests.size)
                assertEquals(listOf("initial", "next"), requests.last().userTexts())
                assertTrue(pendingSteer().isEmpty())
            }
        }
    }

    test("tool runtime finishes one handler before delivering queued steer and resampling") {
        runTest {
            val handling = CompletableDeferred<Unit>()
            val releaseTool = CompletableDeferred<Unit>()
            var executions = 0
            withSteerRuntime(response = { count, _ ->
                if (count == 1) flowOf(
                    ResponsesStreamEvent.OutputItemDone(0, toolCall()),
                    ResponsesStreamEvent.Completed(Response(id = "call", endTurn = false)),
                ) else completedFlow()
            }) {
                val tool = typedTool(
                    spec = ResponsesApiTool(
                        name = ReadMediaTools.Name,
                        description = "test",
                        parameters = PropertyBuilder().obj { additionalProperties = false },
                    ),
                    select = { it as? PendingReadMedia },
                ) { pending ->
                    executions += 1
                    handling.complete(Unit)
                    releaseTool.await()
                    StableReadMedia(
                        callId = pending.callId,
                        itemId = pending.itemId,
                        arguments = pending.arguments,
                        result = StableReadMediaResult.Success(
                            ReadMediaToolOutput("data:image/png;base64,AA==", MediaDetail.High),
                        ),
                    )
                }
                try {
                    val composed = state.composeTestRuntime(modelCatalog, KotlinLogging.logger {}, listOf(tool))
                    state.appendUserMessage(content("initial"))
                    val running = async { composed.resume() }
                    handling.await()
                    try {
                        state.steer(listOf(user("after execution")))
                        assertEquals(1, requests.size)
                        assertIs<KodexAgentStateValue.ToolPending>(state.state.value)
                        assertEquals(listOf(user("after execution")), pendingSteer())
                    } finally {
                        releaseTool.complete(Unit)
                    }
                    running.await()

                    assertEquals(1, executions)
                    assertEquals(2, requests.size)
                    val input = requests[1].input
                    val callIndex = input.indexOfFirst { it is ResponseItem.FunctionCall }
                    val outputIndex = input.indexOfFirst { it is ResponseItem.FunctionCallOutput }
                    val steerIndex = input.indexOf(user("after execution").toResponseHistoryItems().single())
                    assertEquals(1, input.filterIsInstance<ResponseItem.FunctionCall>().size)
                    assertEquals(1, input.filterIsInstance<ResponseItem.FunctionCallOutput>().size)
                    assertTrue(callIndex >= 0 && callIndex < outputIndex && outputIndex < steerIndex)
                    assertEquals(listOf("initial", "after execution"), requests[1].userTexts())
                    assertTrue(pendingSteer().isEmpty())
                } finally {
                    tool.close()
                }
            }
        }
    }

    for (wholeTarget in listOf(false, true)) {
        test("reconfigure with ${if (wholeTarget) "Target" else "independent patches"} waits for stream and tool safepoint") {
            runTest {
                val streaming = CompletableDeferred<Unit>()
                val releaseStream = CompletableDeferred<Unit>()
                val handling = CompletableDeferred<Unit>()
                val releaseTool = CompletableDeferred<Unit>()
                var executions = 0
                val start = testResponsesSettings(autoCompactionTokenLimit = null)
                val original = start.runner as AgentRunnerSettings.Responses
                val config = original.providerConfig.copy(reasoningEffort = ReasoningEffort.High)
                val initial = start.copy(runner = original.copy(providerConfig = config), windowNumber = 4)
                val thought = ResponseItem.Reasoning(encryptedContent = "encrypted-history")
                val reply = assistant("Prior assistant reply", MessagePhase.Commentary)
                withSteerRuntime(settings = initial, response = { count, _ ->
                    if (count == 1) flow {
                        streaming.complete(Unit)
                        releaseStream.await()
                        emit(ResponsesStreamEvent.OutputItemDone(0, reply))
                        emit(ResponsesStreamEvent.OutputItemDone(1, thought))
                        emit(ResponsesStreamEvent.OutputItemDone(2, toolCall()))
                        emit(ResponsesStreamEvent.Completed(Response(id = "first", endTurn = false)))
                    } else completedFlow()
                }) {
                    val tool = typedTool(
                        spec = ResponsesApiTool(
                            name = ReadMediaTools.Name,
                            description = "test",
                            parameters = PropertyBuilder().obj { additionalProperties = false },
                        ),
                        select = { it as? PendingReadMedia },
                    ) { pending ->
                        executions++
                        handling.complete(Unit)
                        releaseTool.await()
                        StableReadMedia(
                            callId = pending.callId,
                            itemId = pending.itemId,
                            arguments = pending.arguments,
                            result = StableReadMediaResult.Success(ReadMediaToolOutput("data:image/png;base64,AA==", MediaDetail.High)),
                        )
                    }
                    try {
                        val composed = state.composeTestRuntime(
                            modelCatalog, KotlinLogging.logger {}, listOf(tool), state as AgentLlmProvider,
                        )
                        val currentProviderId = config.providerId
                        val model = if (wholeTarget) OpenAiModelId("different-model") else config.model
                        val expected = config.copy(model = model, reasoningEffort = ReasoningEffort.XHigh, serviceTier = ServiceTier.Fast)
                        // Production's host resolves these user intents, then calls switchLlm
                        // inside the runtime's claimed control and storage fence.
                        composed.configureControlExecutor { command ->
                            val current = storage.getSettingsAt(storage.latestIndex())
                            val old = (current.runner as AgentRunnerSettings.Responses).providerConfig
                            val next = when (val intent = command.intent) {
                                is ExecutionConfigurationIntent.Patch.ReasoningOptions -> old.copy(reasoningEffort = intent.value.effort)
                                is ExecutionConfigurationIntent.Patch.Tier -> old.copy(serviceTier = intent.value)
                                is ExecutionConfigurationIntent.Target -> {
                                    val target = intent.runner as ExecutionRunnerTarget.Responses
                                    assertEquals(current.cwd, intent.cwd)
                                    old.copy(model = target.model, reasoningEffort = target.reasoning.effort, serviceTier = target.serviceTier)
                                }
                                else -> error("Unexpected intent: $intent")
                            }
                            assertEquals(currentProviderId, next.providerId)
                            val result = assertIs<SwitchLlmResult.Applied>(composed.switchLlm(
                                SwitchLlmRequest(current.cwd, next, command.expectedEpoch),
                            ))
                            ControlResult.Applied(storage.currentFrontier().epoch, result.commitIndex)
                        }
                        state.modify {
                            val seeded = storage.getSettingsAt(storage.latestIndex()).copy(windowNumber = initial.windowNumber)
                            storage.commit(listOf(seeded))
                        }
                        state.steer(listOf(user("initial")))
                        val turn = async { composed.drainControls() }
                        val epoch = storage.currentFrontier().epoch
                        val id = state.agentId ?: AgentId(0)
                        val reason = Reasoning(effort = ReasoningEffort.XHigh)
                        val changes = if (wholeTarget) listOf(ExecutionConfigurationIntent.Target(
                            initial.cwd, ExecutionRunnerTarget.Responses(model, currentProviderId, reason, ServiceTier.Fast),
                        )) else listOf(ExecutionConfigurationIntent.Patch.ReasoningOptions(reason), ExecutionConfigurationIntent.Patch.Tier(ServiceTier.Fast))
                        try {
                            streaming.await()
                            changes.forEachIndexed { index, intent ->
                                state.turnStore.submitControl(id, TurnControl.ReconfigureExecution("change-$index", epoch, intent))
                            }
                            assertNull(storage.getControlResult("change-0"))
                            releaseStream.complete(Unit)
                            handling.await()
                            assertNull(storage.getControlResult("change-0"))
                            assertEquals(config, storage.getSettingsAt(storage.latestIndex()).runner.providerConfig)
                        } finally {
                            releaseStream.complete(Unit)
                            releaseTool.complete(Unit)
                        }
                        turn.await()
                        val receipts = changes.indices.map { assertIs<ControlResult.Applied>(storage.getControlResult("change-$it")) }
                        assertTrue(receipts.zipWithNext().all { (first, second) -> first.commitIndex < second.commitIndex })
                        if (!wholeTarget) assertEquals(
                            config.copy(reasoningEffort = ReasoningEffort.XHigh),
                            storage.getSettingsAt(receipts.first().commitIndex).runner.providerConfig,
                        )
                        val final = storage.getSettingsAt(storage.latestIndex())
                        assertEquals(expected, final.runner.providerConfig)
                        assertEquals(initial.windowNumber, final.windowNumber)
                        assertTrue(storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.CompactionCheckpointTypes).isEmpty())
                        assertEquals(1, executions)
                        assertTrue(compactRequests.isEmpty())
                        assertEquals(2, requests.size)
                        assertEquals(ReasoningEffort.High, requests.first().reasoning.effort)
                        val next = requests.last()
                        assertEquals(ReasoningEffort.XHigh, next.reasoning.effort)
                        assertEquals(ServiceTier.Fast, next.serviceTier)
                        assertEquals(model, next.model)
                        assertTrue(next.input.any { it is ResponseItem.Message && it.content == reply.content })
                        assertTrue(thought in next.input)
                        assertEquals(listOf("initial"), next.userTexts())
                        assertEquals("test-call", next.input.filterIsInstance<ResponseItem.FunctionCall>().single().callId)
                        assertEquals("test-call", next.input.filterIsInstance<ResponseItem.FunctionCallOutput>().single().callId)
                    } finally {
                        tool.close()
                    }
                }
            }
        }
    }

    test("manual compaction neither waits for nor consumes pending steer") {
        runTest {
            withSteerRuntime {
                state.appendUserMessage(content("initial"))
                state.steer(listOf(user("retain")))

                runtime.compact(
                    trigger = CompactionTrigger.Manual,
                    reason = CompactionReason.UserRequested,
                    phase = CompactionPhase.StandaloneTurn,
                )

                assertEquals(listOf(user("retain")), pendingSteer())
                assertEquals(1, compactRequests.size)
                assertTrue(requests.isEmpty())
            }
        }
    }

}

private class SteerFixture(
    val state: AgentState,
    val storage: InMemoryKodexAgentStorage,
    val runtime: io.github.stream29.kodex.agentruntime.contract.AgentRuntime,
    val requests: List<ResponsesApiRequest>,
    val compactRequests: List<ResponsesApiRequest>,
    val modelCatalog: io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore,
) {
    suspend fun pendingSteer(): List<AgentCommit.Steerable> =
        state.getPendingSteer()

    suspend fun clearSteer() {
        state.turnStore.clearControls(state.agentId ?: AgentId(0))
    }

    suspend fun userHistory(): List<StableUserMessage> =
        storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.IndexTypes)
            .mapNotNull { it.commit as? StableUserMessage }
}

private suspend fun CoroutineScope.withSteerRuntime(
    settings: KodexAgentSettings = testResponsesSettings(),
    response: suspend (Int, ResponsesApiRequest) -> Flow<ResponsesStreamEvent> = { _, _ -> completedFlow() },
    compact: suspend (ResponsesApiRequest) -> RemoteCompactionV2Response = { compactResponse() },
    wrapState: (AgentState) -> AgentState = { state -> state },
    block: suspend SteerFixture.() -> Unit,
) {
    val storage = InMemoryKodexAgentStorage(settings)
    val requests = mutableListOf<ResponsesApiRequest>()
    val compactRequests = mutableListOf<ResponsesApiRequest>()
    val state = KodexAgentState(
        client = mockOpenAiClient {
            createResponse { request ->
                requests += request
                response(requests.size, request)
            }
            createRemoteCompactionV2Response { request ->
                compactRequests += request
                compact(request)
            }
        },
        storage = storage,
        contextSettings = TestAgentContextSettings,
    )
    val modelCatalog = ownedOpenAiModelCatalog(
        client = mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse()) } },
    )
    try {
        val wrappedState = wrapState(state)
        val runtime = wrappedState.composeTestRuntime(
            modelCatalog = modelCatalog,
            logger = KotlinLogging.logger {},
        )
        SteerFixture(wrappedState, storage, runtime, requests, compactRequests, modelCatalog).block()
    } finally {
        modelCatalog.close()
        state.cancelAndJoin()
    }
}

private fun completedFlow(endTurn: Boolean = true): Flow<ResponsesStreamEvent> =
    flowOf(ResponsesStreamEvent.Completed(Response(id = "test-response", endTurn = endTurn)))

private fun compactResponse(): RemoteCompactionV2Response =
    RemoteCompactionV2Response(
        compactionOutput = ResponseItem.Compaction(encryptedContent = "test-compaction"),
        completedResponse = null,
    )

private fun content(text: String): List<ContentItem> = listOf(ContentItem.InputText(text))

private fun user(text: String): StableUserMessage = StableUserMessage(content(text))

private fun assistant(text: String, phase: MessagePhase): ResponseItem.Message =
    ResponseItem.Message(
        role = MessageRole.Assistant,
        content = listOf(ContentItem.OutputText(text)),
        phase = phase,
    )

private fun toolCall(arguments: String = """{"path":"img.png"}"""): ResponseItem.FunctionCall =
    ResponseItem.FunctionCall(name = ReadMediaTools.Name, callId = "test-call", arguments = arguments)

private fun ResponsesApiRequest.userTexts(): List<String> =
    input.filterIsInstance<ResponseItem.Message>().filter { it.role == MessageRole.User }
        .flatMap { it.content.filterIsInstance<ContentItem.InputText>().map(ContentItem.InputText::text) }
        // Request assembly includes a separate generated environment message.
        .filterNot { it.startsWith("<environment_context>") }
