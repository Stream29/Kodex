package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeout
import kotlin.test.*

private val providerConfig = AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))
private val providerSettings = KodexAgentSettings(
    cwd = AgentCwd("env", "/project"),
    runner = AgentRunnerSettings.Responses(providerConfig),
    threadId = "test-thread",
)
private val user = StableUserMessage(listOf(ContentItem.InputText("question")))
private val answer = ResponseItem.Message(
    role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("answer")), phase = MessagePhase.FinalAnswer,
)
private val toolCall = ResponseItem.FunctionCall(callId = "call", name = "unknown", arguments = "{}")

val responsesLlmProviderTest by testSuite {
    test("a missing remote cursor immediately replays the active window without a retry observation") {
        val host = ResponsesTestHost.open()
        val beforeUser = host.append(
            StableAssistantMessage(answer.content, phase = MessagePhase.Commentary),
            host.continuation("expired", "turn-state"),
        )
        host.append(user)
        host.append(StableMessageCommit("internal progress note"))
        val requests = mutableListOf<ResponsesApiRequest>()
        val prefix = ResponseItem.Message(role = MessageRole.Developer, content = listOf(ContentItem.InputText("prefix")))
        mockOpenAiClient {
            createResponse { request, headers ->
                requests += request
                if (requests.size == 1) {
                    flowOf(ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(code = "previous_response_not_found"))))
                } else {
                    headers(OpenAiResponseHeaders("new-state", "request"))
                    flowOf(ResponsesStreamEvent.OutputItemDone(0, answer), ResponsesStreamEvent.Completed(Response(id = "fresh")))
                }
            }
        }.use { client ->
            assertEquals(RequestFinish.Finish, ResponsesLlmProvider(client, storeResponses = true).requestLlm(
                host, ProviderTurn(listOf(user), beforeUser),
            ) { listOf(prefix) })
        }
        assertTrue(requests.all { it.store })
        assertEquals(listOf("expired", null), requests.map { it.previousResponseId })
        assertEquals(user.toResponseHistoryItems(), requests[0].input)
        assertEquals(listOf(prefix) + StableAssistantMessage(answer.content, phase = MessagePhase.Commentary)
            .toResponseHistoryItems() + user.toResponseHistoryItems(), requests[1].input)
        for (request in requests) {
            assertEquals("test-thread", request.promptCacheKey)
            assertEquals("test-thread", request.clientMetadata?.threadId)
            assertEquals("test-thread:7", request.clientMetadata?.windowId)
        }
        assertEquals(listOf(StableContinuationInvalid("previous_response_not_found")), host.records(AgentCommitType.ContinuationInvalid))
        assertEquals(emptyList(), host.records(AgentCommitType.Retry, AgentCommitType.Error))
        val cursor = assertIs<ContinuationCursor.Responses>(host.activeContinuation()?.cursor)
        assertEquals("fresh", cursor.previousResponseId)
        assertEquals("new-state", cursor.turnState)
        assertEquals(2, host.streams.size)
        assertTrue(host.streams.last().any { it is AgentStreamEvent.MessageStarted && it.phase == MessagePhase.FinalAnswer })
    }

    for (reconfigure in listOf(false, true)) {
        val controlKind = if (reconfigure) "ReconfigureExecution" else "Steer"
        test("a leading $controlKind cancels the in-flight stream without committing its output") {
            withTimeout(5_000) {
                val host = ResponsesTestHost.open()
                host.append(user)
                val before = host.storage.currentHead()
                val streaming = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                mockOpenAiClient {
                    createResponse { _ ->
                        flow {
                            try {
                                emit(ResponsesStreamEvent.OutputItemDone(0, answer))
                                streaming.complete(Unit)
                                awaitCancellation()
                            } finally {
                                cancelled.complete(Unit)
                            }
                        }
                    }
                }.use { client ->
                    val provider = ResponsesLlmProvider(client)
                    val result = async { provider.requestLlm(host, host.turn()) { emptyList() } }
                    streaming.await()
                    val control = if (reconfigure) {
                        TurnControl.ReconfigureExecution(
                            "reconfigure", before.revertClock, ExecutionConfigurationIntent.Patch.WorkingDirectory("/new"),
                        )
                    } else {
                        TurnControl.Steer("steer", events = listOf(user))
                    }
                    host.leadingControl.value = control
                    assertEquals(!reconfigure, host.hasValidLeadingSteer())
                    assertEquals(RequestFinish.Continue, result.await())
                    assertTrue(cancelled.isCompleted, "requestLlm must join the cancelled stream")
                    assertEquals(control, host.leadingControl.value, "preemption does not consume the control")
                }
                assertEquals(before, host.storage.currentHead())
                assertNull(host.activeContinuation())
            }
        }
    }

    test("a valid leading reconfigure skips sampling before opening an HTTP stream") {
        val host = ResponsesTestHost.open()
        host.append(user)
        host.leadingControl.value = TurnControl.ReconfigureExecution(
            "reconfigure", null, ExecutionConfigurationIntent.Patch.WorkingDirectory("/new"),
        )
        mockOpenAiClient {
            createResponse { _ -> error("Must not open an HTTP stream when reconfiguration is already pending") }
        }.use { client ->
            assertEquals(RequestFinish.Continue, ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() })
        }
        assertTrue(host.streams.isEmpty())
    }

    test("watchdog cleanup clears ordinary calls but preserves both kinds of wait") {
        val host = ResponsesTestHost.open()
        val await = oraclePendingAwait(1)
        val spawnAwait = oracleSpawnAwait(2)
        val spawn = PendingCommandExecution(
            spawnAwait.callId, spawnAwait.itemId, PendingCommandExecutionAction.SpawnTerminal(spawnAwait.arguments),
        )
        val ordinary = oraclePendingReadMedia(3)
        host.append(UnstableSnapshot(listOf(await, spawn, ordinary)))
        host.replacePending(spawn, spawnAwait)
        val commits = mutableListOf<Int>()

        mockOpenAiClient {}.use { client ->
            val provider = ResponsesLlmProvider(client)
            val retained = provider.clearPending(host, "interrupted", includeAwaits = false, onCommitted = commits::add)
            assertEquals(listOf(retained), commits)
            assertEquals(listOf(await, spawnAwait), host.storage.getUnstableAtOrNull(retained))
            assertEquals(AgentState.AwaitPending(listOf(await, spawnAwait)), host.storage.testState())
            assertEquals(listOf(ordinary.toFailedToolEvent("interrupted")), host.records(AgentCommitType.ToolReadMedia))

            val completed = spawnAwait.toFailedToolEvent("terminal disconnected")
            val settled = provider.completeToolCall(host, completed)
            assertEquals(listOf(await), host.storage.getUnstableAtOrNull(settled))
            assertEquals(listOf(completed), host.records(AgentCommitType.ToolCommandExecution))
        }
    }

    test("an invalid sentinel or later model output prevents reuse; missing new IDs invalidate the cursor") {
        for (invalidate in listOf<AgentCommit>(
            StableContinuationInvalid("fork"), StableAssistantMessage(answer.content, phase = MessagePhase.Commentary),
        )) {
            val host = ResponsesTestHost.open()
            host.append(user, host.continuation("stale"))
            host.append(invalidate)
            mockOpenAiClient {
                createResponse { request ->
                    assertNull(request.previousResponseId)
                    assertEquals(user.toResponseHistoryItems().first(), request.input.first())
                    flowOf(ResponsesStreamEvent.Completed(Response(id = "")))
                }
            }.use { client ->
                assertEquals(RequestFinish.Finish, ResponsesLlmProvider(client, storeResponses = true).requestLlm(host, host.turn()) { emptyList() })
            }
            assertNull(host.activeContinuation())
            assertEquals(StableContinuationInvalid("missing_response_id"), host.records(AgentCommitType.ContinuationInvalid).last())
        }
    }

    test("stateless default (store=false) sends full prefix and history after tool call without persisting previousResponseId") {
        val host = ResponsesTestHost.open()
        host.append(user)
        val prefix = ResponseItem.Message(role = MessageRole.Developer, content = listOf(ContentItem.InputText("prefix")))
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            createResponse { request ->
                requests += request
                if (requests.size == 1) {
                    flowOf(
                        ResponsesStreamEvent.OutputItemAdded(0, toolCall),
                        ResponsesStreamEvent.OutputItemDone(0, toolCall),
                        ResponsesStreamEvent.Completed(Response(id = "tool-response")),
                    )
                } else {
                    flowOf(ResponsesStreamEvent.Completed(Response(id = "after-tool", output = listOf(answer))))
                }
            }
        }.use { client ->
            val provider = ResponsesLlmProvider(client)
            assertEquals(RequestFinish.Continue, provider.requestLlm(host, host.turn()) { listOf(prefix) })
            assertNull(host.activeContinuation())
            val failed = StableInvalidToolCall(
                callId = toolCall.callId,
                invocation = InvalidToolInvocation.Function(toolCall.name, arguments = toolCall.arguments),
                message = "unknown tool",
            )
            provider.completeToolCall(host, failed)
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, host.turn()) { listOf(prefix) })
            assertEquals(2, requests.size)
            assertTrue(requests.all { !it.store })
            assertEquals(listOf(null, null), requests.map { it.previousResponseId })
            assertEquals(listOf(prefix) + user.toResponseHistoryItems(), requests[0].input)
            assertEquals(
                listOf(prefix) + user.toResponseHistoryItems() + failed.toResponseHistoryItems(),
                requests[1].input,
            )
            assertNull(host.activeContinuation())
        }
    }

    test("stateless default (store=false) ignores stored previousResponseId while preserving same-turn turnState") {
        val host = ResponsesTestHost.open()
        host.append(
            StableAssistantMessage(answer.content, phase = MessagePhase.Commentary),
            host.continuation("stale-v0133-response-id", "sticky-turn"),
        )
        host.append(user)
        val prefix = ResponseItem.Message(role = MessageRole.Developer, content = listOf(ContentItem.InputText("prefix")))
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            createResponse { request ->
                requests += request
                flowOf(ResponsesStreamEvent.Completed(Response(id = "fresh", output = listOf(answer))))
            }
        }.use { client ->
            assertEquals(RequestFinish.Finish, ResponsesLlmProvider(client).requestLlm(host, host.turn()) { listOf(prefix) })
        }
        val req = requests.single()
        assertFalse(req.store)
        assertNull(req.previousResponseId)
        assertEquals(
            listOf(prefix) + StableAssistantMessage(answer.content, phase = MessagePhase.Commentary)
                .toResponseHistoryItems() + user.toResponseHistoryItems(),
            req.input,
        )
        val cursor = assertIs<ContinuationCursor.Responses>(host.activeContinuation()?.cursor)
        assertEquals("sticky-turn", cursor.turnState)
        assertNull(cursor.previousResponseId)
    }

    test("retry observations neither persist failed output nor enter the model window; exhaustion writes Error") {
        val host = ResponsesTestHost.open()
        host.append(user)
        val uncommitted = answer.copy(content = listOf(ContentItem.OutputText("not durable")))
        mockOpenAiClient {
            createResponse { request ->
                assertEquals(user.toResponseHistoryItems(), request.input)
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(0, uncommitted),
                    ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(code = "server_error"))),
                )
            }
        }.use { client ->
            assertFailsWith<IllegalStateException> { ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() } }
        }
        assertEquals(listOf(1, 2, 3), host.records(AgentCommitType.Retry).filterIsInstance<StableRetry>().map { it.attempt })
        assertIs<StableError>(host.records(AgentCommitType.Error).single())
        val frontier = host.currentFrontier()
        assertEquals(listOf(user), host.storage.activeMessageWindowAt(frontier.mainTrackIndex, frontier.revertClock))
        assertEquals(AgentState.UserMessage, host.storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex))
        assertNull(host.activeContinuation())
        assertEquals(4, host.streams.size)
    }

    test("a nonretryable failure records a single error and preserves the input state") {
        val host = ResponsesTestHost.open()
        host.append(user)
        mockOpenAiClient {
            createResponse { _ ->
                flowOf(ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(code = "invalid_request_error"))))
            }
        }.use { client ->
            assertFailsWith<IllegalStateException> { ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() } }
        }
        assertEquals(emptyList(), host.records(AgentCommitType.Retry))
        assertIs<StableError>(host.records(AgentCommitType.Error).single())
        assertEquals(1, host.streams.size)
    }

    test("pending tool call is handed off only on completion and chained sampling sends just the new result") {
        val host = ResponsesTestHost.open()
        host.append(user)
        var attempts = 0
        mockOpenAiClient {
            createResponse { request ->
                if (++attempts == 1) {
                    assertEquals(listOf<ResponseItem>(user.toResponseHistoryItems().single()), request.input)
                    flowOf(
                        ResponsesStreamEvent.OutputItemAdded(0, toolCall),
                        ResponsesStreamEvent.OutputItemDone(0, toolCall),
                        ResponsesStreamEvent.Completed(Response(id = "tool-response")),
                    )
                } else {
                    assertEquals("tool-response", request.previousResponseId)
                    assertEquals(toolCall.callId, assertIs<ResponseItem.ToolCallOutput>(request.input.single()).callId)
                    flowOf(ResponsesStreamEvent.Completed(Response(id = "after-tool", output = listOf(answer))))
                }
            }
        }.use { client ->
            val provider = ResponsesLlmProvider(client, storeResponses = true)
            assertEquals(RequestFinish.Continue, provider.requestLlm(host, host.turn()) { emptyList() })
            val beforeSettlement = host.currentFrontier()
            assertIs<AgentState.ToolPending>(host.storage.getStateAt(beforeSettlement.revertClock, beforeSettlement.mainTrackIndex))
            val failed = StableInvalidToolCall(
                callId = toolCall.callId,
                invocation = InvalidToolInvocation.Function(toolCall.name, arguments = toolCall.arguments),
                message = "unsupported",
            )
            val settled = provider.completeToolCall(host, failed)
            assertTrue(host.storage.getUnstableAtOrNull(settled).orEmpty().isEmpty())
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, host.turn()) { emptyList() })
        }
        assertEquals(2, attempts)
    }

    test("manual remote compaction advances the cache window and invalidates continuation atomically") {
        val host = ResponsesTestHost.open()
        host.append(user, host.continuation("old"))
        val native = ResponseItem.Compaction(encryptedContent = "checkpoint")
        mockOpenAiClient {
            createRemoteCompactionV2Response { request ->
                assertEquals("test-thread:7", request.clientMetadata?.windowId)
                assertNull(request.previousResponseId)
                assertEquals(ResponseItem.CompactionTrigger, request.input.last())
                RemoteCompactionV2Response(native, null)
            }
        }.use { client ->
            ResponsesLlmProvider(client).compact(host, host.turn(), CompactionTrigger.Manual,
                CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
        }
        val checkpoint = assertIs<StableContextCompaction>(host.records(AgentCommitType.CompactionReplay).single())
        assertEquals(native.encryptedContent, checkpoint.encryptedContent)
        assertEquals(8L, host.records(AgentCommitType.SettingsSnapshot).filterIsInstance<KodexAgentSettings>().last().windowNumber)
        assertNull(host.activeContinuation())
    }
}

private class ResponsesTestHost(
    override val storage: InMemoryKodexAgentStorage,
    private val owned: MainTrackFrontier,
) : ProviderHost {
    val streams = mutableListOf<List<AgentStreamEvent>>()
    val leadingControl = MutableStateFlow<TurnControl?>(null)

    override suspend fun currentFrontier() = storage.currentMainTrackFrontier()
    override suspend fun requireActiveTurn() {
        val current = currentFrontier()
        check(current.revertClock == owned.revertClock && current.turnClock == owned.turnClock)
    }
    override fun observeLeadingSteer() = leadingControl.filter { it is TurnControl.Steer && it.canPreempt() }.map { Unit }
    override suspend fun hasValidLeadingSteer() = leadingControl.value.let { it is TurnControl.Steer && it.canPreempt() }
    override fun observePreemptingControl() = leadingControl.filter { it.canPreempt() }.map { Unit }
    override suspend fun hasValidPreemptingControl() = leadingControl.value.canPreempt()

    private fun TurnControl?.canPreempt(): Boolean {
        if (this?.targetEpoch?.let { it != owned.revertClock } == true) return false
        return when (this) {
            is TurnControl.Steer -> events.isNotEmpty()
            is TurnControl.ReconfigureExecution -> true
            else -> false
        }
    }
    override suspend fun <T> withStreamingOutput(expected: MainTrackFrontier, block: suspend ProviderStreamSink.() -> T): T {
        requireActiveTurn()
        check(expected == currentFrontier())
        val events = mutableListOf<AgentStreamEvent>()
        streams.add(events)
        return block(ProviderStreamSink { event -> events.add(event) })
    }
    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int =
        storage.commitIfAt(expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits)

    override suspend fun settlePending(pending: PendingRecord, completed: AgentCommit.CompletedTool?): Int {
        requireActiveTurn()
        return storage.settlePendingIfAt(owned.revertClock, owned.turnClock, pending, completed)
    }

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Int {
        requireActiveTurn()
        return storage.replacePendingIfAt(owned.revertClock, owned.turnClock, oldPending, newPending, OracleTimestamp)
    }

    override suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode): AskUserEntry =
        error("Unexpected question")

    suspend fun append(vararg commits: AgentCommit): Int = commit(currentFrontier(), commits.toList())
    fun continuation(id: String, turnState: String? = null) = StableContinuation(
        ContinuationCursor.Responses(providerConfig.providerId, providerConfig.model, providerSettings.cwd, turnState, id),
        owned.revertClock.value,
    )
    suspend fun turn() = ProviderTurn(emptyList(), currentFrontier().mainTrackIndex)
    suspend fun activeContinuation() = storage.latestActiveContinuation(owned.revertClock.value, currentFrontier().mainTrackIndex)
    suspend fun records(vararg types: AgentCommitType): List<AgentCommit> =
        storage.getCommitsIn(0..currentFrontier().mainTrackIndex, types.toSet(), owned.revertClock).map { it.commit }

    companion object {
        suspend fun open(): ResponsesTestHost {
            val storage = InMemoryKodexAgentStorage(providerSettings)
            val host = ResponsesTestHost(storage, storage.beginTurn().second)
            // New storage starts at window zero; these requests exercise a later persisted window.
            host.append(storage.getSettingsAt(0).copy(windowNumber = 7))
            return host
        }
    }
}
