package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.renderSubagentCompletionRequiredPrompt
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiClientConfig
import io.github.stream29.kodex.openai.client.OpenAiClientRetryConfig
import io.github.stream29.kodex.openai.client.OpenAiHttpStreamException
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseObservationSource
import io.github.stream29.kodex.openai.client.test.InMemoryOpenAiAuthStore
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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
    test("a rename, settings CAS and subagent creation can land during Responses streaming") {
        withTimeout(5_000) {
            val host = ResponsesTestHost.open()
            host.append(user)
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val created = StableSubagentCreatedEvent(AgentId(42), "worker")
            val state = KodexAgentState(host.storage, { _, _ -> error("unexpected ask") })
            mockOpenAiClient {
                createResponse { _ -> flow {
                    emit(ResponsesStreamEvent.OutputItemDone(0, answer))
                    entered.complete(Unit)
                    finish.await()
                    emit(ResponsesStreamEvent.Completed(Response(id = "complete")))
                } }
            }.use { client ->
                val request = async { ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() } }
                entered.await()
                // Same storage primitive as BackendAgentService.renameSession.
                val epoch = host.storage.currentHead().revertClock
                host.storage.patchSettingsIfAt(epoch, timestamp = OracleTimestamp) { it.copy(name = "renamed") }
                val renamed = host.storage.getSettingsAt(host.storage.latestIndex())
                assertTrue(state.compareAndSetSettings(renamed, renamed.copy(instructions = "new instructions")))
                val beforeCreate = host.currentFrontier()
                state.recordSubagentCreation(created)
                assertEquals(beforeCreate, host.currentFrontier())
                finish.complete(Unit)
                assertEquals(RequestFinish.Finish, request.await())
            }
            val latest = host.storage.getSettingsAt(host.storage.latestIndex())
            assertEquals("renamed", latest.name)
            assertEquals("new instructions", latest.instructions)
            assertEquals(listOf(created), host.records(AgentCommitType.EventSubagentCreated))
            assertEquals(answer.content, assertIs<StableAssistantMessage>(
                host.records(AgentCommitType.AssistantMessageFinal).single(),
            ).content)
            assertTrue(host.records(AgentCommitType.Error).isEmpty())
        }
    }

    test("a trailing subagent event is visible to replay suffix, compaction, and switch preflight") {
        val host = ResponsesTestHost.open()
        host.append(user, host.continuation("previous"))
        val event = StableSubagentCreatedEvent(AgentId(42))
        val state = KodexAgentState(host.storage, { _, _ -> error("unexpected ask") })
        state.recordSubagentCreation(event)
        assertTrue(host.storage.latestIndex() > host.currentFrontier().mainTrackIndex)
        val native = ResponseItem.Compaction(encryptedContent = "checkpoint")
        mockOpenAiClient {
            createResponse { request ->
                assertEquals("previous", request.previousResponseId)
                assertEquals(event.toResponseHistoryItems(), request.input)
                flowOf(ResponsesStreamEvent.Completed(Response(id = "empty")))
            }
            createRemoteCompactionV2Response { request ->
                assertTrue(request.input.containsAll(event.toResponseHistoryItems()))
                RemoteCompactionV2Response(native, null)
            }
        }.use { client ->
            val provider = ResponsesLlmProvider(client)
            assertEquals(RequestFinish.Finish, ResponsesLlmProvider(client, storeResponses = true)
                .requestLlm(host, host.turn()) { emptyList() })

            val tail = StableSubagentCreatedEvent(AgentId(43))
            state.recordSubagentCreation(tail)
            assertTrue(host.storage.latestIndex() > host.currentFrontier().mainTrackIndex)
            provider.compact(host, CompactionTrigger.Manual,
                CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
            val checkpoint = assertIs<StableContextCompaction>(host.records(AgentCommitType.CompactionReplay).single())
            assertEquals(listOf(event, tail), checkpoint.retainedItems.filterIsInstance<StableSubagentCreatedEvent>())

            val switchTail = StableSubagentCreatedEvent(AgentId(44))
            state.recordSubagentCreation(switchTail)
            assertTrue(host.storage.latestIndex() > host.currentFrontier().mainTrackIndex)
            val execution = KodexAgentState(host.storage, { _, _ -> error("unexpected ask") }, AgentStateExecution(provider, host))
            var checked = false
            val codec = object : SwitchCodec by provider.switchCodec {
                override suspend fun validateReplay(
                    window: List<AgentCommit>,
                    target: SwitchLlmRequest,
                    targetSettings: KodexAgentSettings,
                    nativeCheckpointProviderId: String?,
                ): io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection? {
                    assertTrue(switchTail in window)
                    checked = true
                    return null
                }
            }
            assertIs<SwitchLlmResult.Applied>(execution.switchLlm(
                SwitchLlmRequest(providerSettings.cwd, providerConfig.copy(model = OpenAiModelId("other"))), codec,
            ))
            assertTrue(checked)
        }
    }

    test("frontier conflicts and recoverable interruptions are passed through to the runner") {
        val host = ResponsesTestHost.open()
        host.append(user)
        val expected = host.currentFrontier()
        val failureCases = listOf(
            MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex,
                expected.copy(mainTrackIndex = expected.mainTrackIndex + 1)),
            MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex,
                expected.copy(turnClock = TurnClock(expected.turnClock.value + 1))),
            RevertClockMismatchException(expected.revertClock, RevertClock(expected.revertClock.value + 1)),
            RecoverableTurnInterruptionException("disconnected"),
        )
        mockOpenAiClient {}.use { client ->
            for (failure in failureCases) {
                val failingHost = object : ProviderHost by host {
                    override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T =
                        throw failure
                }
                val thrown = assertFailsWith<IllegalStateException> {
                    ResponsesLlmProvider(client).requestLlm(failingHost, host.turn()) { emptyList() }
                }
                assertEquals(failure::class, thrown::class)
                assertEquals(failure.message, thrown.message)
                assertTrue(host.records(AgentCommitType.Error).isEmpty())
            }
        }
    }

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
                host, ProviderTurn(beforeInputsIndex = beforeUser),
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

    for (controlKind in listOf("Steer", "ReconfigureExecution", "Revert")) {
        test("a leading $controlKind cancels the in-flight stream without committing its output and returns Continue") {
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
                    val control = when (controlKind) {
                        "ReconfigureExecution" -> TurnControl.ReconfigureExecution(
                            "reconfigure", before.revertClock, ExecutionConfigurationIntent.Patch.WorkingDirectory("/new"),
                        )
                        "Revert" -> TurnControl.Revert("revert", before.revertClock, 0)
                        else -> TurnControl.Steer("steer", events = listOf(user))
                    }
                    host.leadingControl.value = control
                    assertTrue(host.hasValidPreemptingControl())
                    assertEquals(RequestFinish.Continue, result.await())
                    assertTrue(cancelled.isCompleted, "requestLlm must join the cancelled stream")
                    assertEquals(control, host.leadingControl.value, "preemption does not consume the control")
                }
                assertEquals(before, host.storage.currentHead())
                assertNull(host.activeContinuation())
            }
        }
    }

    test("a valid leading reconfigure skips sampling before opening an HTTP stream and returns Deferred") {
        val host = ResponsesTestHost.open()
        host.append(user)
        host.leadingControl.value = TurnControl.ReconfigureExecution(
            "reconfigure", null, ExecutionConfigurationIntent.Patch.WorkingDirectory("/new"),
        )
        mockOpenAiClient {
            createResponse { _ -> error("Must not open an HTTP stream when reconfiguration is already pending") }
        }.use { client ->
            assertEquals(RequestFinish.Deferred, ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() })
        }
        assertTrue(host.streams.isEmpty())
    }

    test("preemption arriving at the tight pre-createResponse check returns Deferred with zero HTTP attempts") {
        val host = ResponsesTestHost.open()
        host.append(user)
        val streamingHost = object : ProviderHost by host {
            override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T {
                host.leadingControl.value = TurnControl.Steer("late-steer", events = listOf(user))
                return host.withStreamingOutput(block)
            }
        }
        mockOpenAiClient {
            createResponse { _ -> error("Must not call createResponse after tight pre-send preemption check") }
        }.use { client ->
            assertEquals(RequestFinish.Deferred, ResponsesLlmProvider(client).requestLlm(streamingHost, host.turn()) { emptyList() })
        }
    }

    test("preemption arriving after the response batch entered host.append cannot abort the committed finish") {
        withTimeout(5_000) {
            val host = ResponsesTestHost.open()
            host.append(user)
            val appendEntered = CompletableDeferred<Unit>()
            val releaseAppend = CompletableDeferred<Unit>()
            val gatingHost = object : ProviderHost by host {
                override suspend fun append(
                    commits: List<AgentCommit>,
                    patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
                ): Int {
                    appendEntered.complete(Unit)
                    releaseAppend.await()
                    return host.append(commits, patchSettings)
                }
            }
            mockOpenAiClient {
                createResponse { _ ->
                    flowOf(
                        ResponsesStreamEvent.OutputItemDone(0, answer),
                        ResponsesStreamEvent.Completed(Response(id = "commit-win")),
                    )
                }
            }.use { client ->
                val result = async { ResponsesLlmProvider(client).requestLlm(gatingHost, host.turn()) { emptyList() } }
                appendEntered.await()
                host.leadingControl.value = TurnControl.Steer("after-commit-gate", events = listOf(user))
                releaseAppend.complete(Unit)
                assertEquals(RequestFinish.Finish, result.await())
            }
            assertEquals(1, host.records(AgentCommitType.AssistantMessageFinal).size)
        }
    }

    test("proactive auto-compaction preparation cancels on preemption and returns Deferred before any createResponse") {
        withTimeout(5_000) {
            // Case 1: Preemption during remote compaction call cancels it and leaves no checkpoint.
            run {
                val host = ResponsesTestHost.open()
                host.append(user, LlmRequestMeta.Usage(totalTokens = 2_000))
                val compactEntered = CompletableDeferred<Unit>()
                val compactCancelled = CompletableDeferred<Unit>()
                mockOpenAiClient {
                    createRemoteCompactionV2Response { _ ->
                        compactEntered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            compactCancelled.complete(Unit)
                        }
                    }
                    createResponse { _ -> error("Must not open sampling stream after compaction preemption") }
                }.use { client ->
                    val provider = ResponsesLlmProvider(client, contextBudgetTokens = { _, _ -> 1_000L })
                    val result = async { provider.requestLlm(host, host.turn()) { emptyList() } }
                    compactEntered.await()
                    host.leadingControl.value = TurnControl.Steer("steer-during-compact", events = listOf(user))
                    assertEquals(RequestFinish.Deferred, result.await())
                    assertTrue(compactCancelled.isCompleted)
                }
                assertTrue(host.records(AgentCommitType.CompactionReplay).isEmpty())
            }

            // Case 2: Preemption right after checkpoint commit preserves the checkpoint and yields Deferred without sampling.
            run {
                val host = ResponsesTestHost.open()
                host.append(user, LlmRequestMeta.Usage(totalTokens = 2_000))
                val checkpoint = ResponseItem.Compaction(encryptedContent = "preserved-checkpoint")
                val postCompactHost = object : ProviderHost by host {
                    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int {
                        val idx = host.commit(expected, commits)
                        if (commits.any { it is StableContextCompaction }) {
                            host.leadingControl.value = TurnControl.Steer("steer-after-compact", events = listOf(user))
                        }
                        return idx
                    }
                }
                mockOpenAiClient {
                    createRemoteCompactionV2Response { _ -> RemoteCompactionV2Response(checkpoint, null) }
                    createResponse { _ -> error("Must not open sampling stream when preempted after checkpoint commit") }
                }.use { client ->
                    val provider = ResponsesLlmProvider(client, contextBudgetTokens = { _, _ -> 1_000L })
                    assertEquals(RequestFinish.Deferred, provider.requestLlm(postCompactHost, host.turn()) { emptyList() })
                }
                assertEquals(1, host.records(AgentCommitType.CompactionReplay).size)
            }
        }
    }

    test("preemption during retry backoff after a failed first attempt returns Continue without a second attempt") {
        withTimeout(5_000) {
            val host = ResponsesTestHost.open()
            host.append(user)
            val backoffEntered = CompletableDeferred<Unit>()
            var attempts = 0
            mockOpenAiClient {
                createResponse { _ ->
                    attempts++
                    flowOf(ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(code = "server_error"))))
                }
            }.use { client ->
                val provider = ResponsesLlmProvider(client, retryDelay = {
                    backoffEntered.complete(Unit)
                    awaitCancellation()
                })
                val result = async { provider.requestLlm(host, host.turn()) { emptyList() } }
                backoffEntered.await()
                host.leadingControl.value = TurnControl.Steer("steer-in-backoff", events = listOf(user))
                assertEquals(RequestFinish.Continue, result.await())
            }
            assertEquals(1, attempts)
            assertEquals(1, host.records(AgentCommitType.Retry).size)
        }
    }

    test("watchdog cleanup clears ordinary calls but preserves both kinds of wait") {
        val host = ResponsesTestHost.open()
        val await = oraclePendingAwait(1)
        val spawnAwait = oracleSpawnAwait(2)
        val spawn = PendingSpawnTerminal(
            spawnAwait.callId, spawnAwait.itemId, spawnAwait.arguments,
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
            assertEquals(listOf(completed), host.records(AgentCommitType.ToolSpawnTerminal))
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

    test("a stateless completion with no output or metadata does not write an empty commit") {
        val host = ResponsesTestHost.open()
        host.append(user)
        val before = host.currentFrontier()
        mockOpenAiClient {
            createResponse { _ -> flowOf(ResponsesStreamEvent.Completed(Response(id = "empty"))) }
        }.use { client ->
            assertEquals(RequestFinish.Finish, ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() })
        }
        assertEquals(before, host.currentFrontier())
    }

    for (store in listOf(false, true)) {
        val reasoning = ResponseItem.Reasoning(
            summary = listOf(ReasoningItemReasoningSummary.SummaryText("Prior reasoning")),
            encryptedContent = "opaque-reasoning",
        )
        val promptText = renderSubagentCompletionRequiredPrompt(isAcp = false)
        val completionPrompt = ResponseItem.Message(
            role = MessageRole.User,
            content = listOf(ContentItem.InputText(promptText)),
        )
        val prefix = ResponseItem.Message(role = MessageRole.Developer, content = listOf(ContentItem.InputText("prefix")))

        for ((scenario, output, phase) in listOf(
            Triple("a final answer", listOf(answer), AgentState.AssistantFinal),
            Triple("reasoning only", listOf(reasoning), AgentState.AssistantCommentary),
            Triple("empty output", emptyList(), AgentState.UserMessage),
        )) {
            test("completion recovery after $scenario appends sampling-only input (store=$store)") {
                assertContains(promptText, "`await_event`")
                assertFalse("`kodex event await`" in promptText)
                val host = ResponsesTestHost.open()
                host.append(user)
                val requests = mutableListOf<ResponsesApiRequest>()
                mockOpenAiClient {
                    createResponse { request ->
                        requests += request
                        val response = when (requests.size) {
                            1 -> Response(id = "initial", output = output)
                            2 -> Response(id = "recovered")
                            3 -> Response(id = "follow-up", endTurn = false)
                            else -> error("Unexpected sample")
                        }
                        flowOf(ResponsesStreamEvent.Completed(response))
                    }
                }.use { client ->
                    val provider = ResponsesLlmProvider(client, storeResponses = store)
                    assertEquals(RequestFinish.Finish, provider.requestLlm(host, host.turn()) { listOf(prefix) })
                    val frontier = host.currentFrontier()
                    assertEquals(phase, host.storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex))
                    val recovery = host.turn().copy(resumeReason = ResumeReason.SubagentCompletionRequired)
                    assertEquals(RequestFinish.Finish, provider.requestLlm(host, recovery) { listOf(prefix) })
                    assertEquals(listOf(user), host.records(AgentCommitType.UserMessage))

                    val followUp = StableUserMessage(listOf(ContentItem.InputText("Fresh input")))
                    val beforeFollowUp = host.currentFrontier().mainTrackIndex
                    host.append(followUp)
                    val freshTurn = ProviderTurn(
                        resumeReason = recovery.resumeReason,
                        beforeInputsIndex = beforeFollowUp,
                    )
                    assertEquals(
                        RequestFinish.Continue,
                        provider.requestLlm(host, freshTurn) { listOf(prefix) },
                    )
                    assertEquals(listOf(user, followUp), host.records(AgentCommitType.UserMessage))

                    val (initial, recovered, fresh) = requests
                    val fullHistory = listOf(prefix) + user.toResponseHistoryItems() + output
                    assertEquals(listOf(prefix) + user.toResponseHistoryItems(), initial.input)
                    assertEquals(if (store) "initial" else null, recovered.previousResponseId)
                    assertEquals((if (store) emptyList() else fullHistory) + completionPrompt, recovered.input)
                    // Stored upstream responses can retain the prompt in their chain, but it is never replayed locally.
                    assertEquals(if (store) "recovered" else null, fresh.previousResponseId)
                    assertEquals(
                        (if (store) emptyList() else fullHistory) + followUp.toResponseHistoryItems(),
                        fresh.input,
                    )
                    assertTrue(requests.all { it.store == store })
                }
            }
        }

        test("completion recovery leaves proactive auto-compaction input free of the prompt (store=$store)") {
            val host = ResponsesTestHost.open()
            host.append(user, StableAssistantMessage(answer.content, phase = MessagePhase.FinalAnswer))
            host.append(LlmRequestMeta.Usage(totalTokens = 2_000), host.continuation("prior"))
            val checkpoint = ResponseItem.Compaction(encryptedContent = "checkpoint")
            val calls = mutableListOf<String>()
            mockOpenAiClient {
                createRemoteCompactionV2Response { request ->
                    calls += "compact"
                    assertNull(request.previousResponseId)
                    assertEquals(user.toResponseHistoryItems() + answer + ResponseItem.CompactionTrigger, request.input)
                    RemoteCompactionV2Response(checkpoint, null)
                }
                createResponse { request ->
                    calls += "sample"
                    assertEquals(store, request.store)
                    assertNull(request.previousResponseId)
                    assertEquals(listOf(checkpoint, completionPrompt), request.input.takeLast(2))
                    assertEquals(1, request.input.count { it == completionPrompt })
                    flowOf(ResponsesStreamEvent.Completed(Response(id = "recovered")))
                }
            }.use { client ->
                val provider = ResponsesLlmProvider(
                    client, storeResponses = store, contextBudgetTokens = { _, _ -> 1_000L },
                )
                val recovery = host.turn().copy(resumeReason = ResumeReason.SubagentCompletionRequired)
                assertEquals(RequestFinish.Finish, provider.requestLlm(host, recovery) { listOf(prefix) })
            }
            assertEquals(listOf("compact", "sample"), calls)
            assertEquals(listOf(user), host.records(AgentCommitType.UserMessage))
            val recorded = assertIs<StableContextCompaction>(host.records(AgentCommitType.CompactionReplay).single())
            assertEquals(listOf(user), recorded.retainedItems.filterIsInstance<StableUserMessage>())
        }
    }

    test("response metadata stores measured TTFT separately from elapsed time and preserves unknown TTFT") {
        for (ttft in listOf(50_000_000L, null)) {
            val host = ResponsesTestHost.open()
            host.append(user)
            val completed = ResponsesStreamEvent.Completed(Response(id = "finished"))
            mockOpenAiClient {
                createResponse { _ ->
                    val wire = flowOf<ResponsesStreamEvent>(completed)
                    object : Flow<ResponsesStreamEvent> by wire, OpenAiResponseObservationSource {
                        override val eventsWithObservations = flowOf(ObservedResponseEvent(
                            completed, ObservedResponseCompletion(20.milliseconds, 2, 12, ttftNanoseconds = ttft),
                        ))
                    }
                }
            }.use { client ->
                assertEquals(RequestFinish.Finish, ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() })
            }
            val meta = assertIs<LlmRequestMeta.Response>(host.records(AgentCommitType.LlmRequestMetaResponse).single())
            assertEquals(ttft, meta.ttftNanoseconds)
            assertEquals(20_000_000L, meta.elapsedNanoseconds)
        }
    }

    test("retry backoff jitters around its exponential base and honors a capped Retry-After") {
        val clock = kotlin.time.Clock.System
        val random = kotlin.random.Random(12)
        val retryAfter = io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter.Delay(45.seconds)
        assertTrue(responsesRetryDelayMillis(1, null, clock, random) in 900L..1100L)
        assertTrue(responsesRetryDelayMillis(4, null, clock, random) in 7200L..8800L)
        assertEquals(30_000L, responsesRetryDelayMillis(6, retryAfter, clock, random))
    }

    test("six retry observations preserve the last failure for the runner and exclude partial output") {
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
            val failure = assertFailsWith<IllegalStateException> {
                ResponsesLlmProvider(client, retryDelay = {}).requestLlm(host, host.turn()) { emptyList() }
            }
            assertContains(failure.message.orEmpty(), "exhausted after 6 retries")
            assertContains(failure.message.orEmpty(), "server_error")
        }
        assertEquals((1..6).toList(), host.records(AgentCommitType.Retry).filterIsInstance<StableRetry>().map { it.attempt })
        assertTrue(host.records(AgentCommitType.Error).isEmpty())
        val frontier = host.currentFrontier()
        assertEquals(listOf(user), host.storage.activeMessageWindowAt(frontier.mainTrackIndex, frontier.revertClock))
        assertEquals(AgentState.UserMessage, host.storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex))
        assertNull(host.activeContinuation())
        assertEquals(7, host.streams.size)
    }

    test("a nonretryable failure escapes without writing a second terminal record") {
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
        assertTrue(host.records(AgentCommitType.Error).isEmpty())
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
            ResponsesLlmProvider(client).compact(host, CompactionTrigger.Manual,
                CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
        }
        val checkpoint = assertIs<StableContextCompaction>(host.records(AgentCommitType.CompactionReplay).single())
        assertEquals(native.encryptedContent, checkpoint.encryptedContent)
        assertEquals(8L, host.records(AgentCommitType.SettingsSnapshot).filterIsInstance<KodexAgentSettings>().last().windowNumber)
        assertNull(host.activeContinuation())
    }
}

val responsesLlmProviderTransportTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("an idle partial stream retries at the provider and commits only the successful attempt and its timing") {
        val successPreview = CompletableDeferred<Unit>()
        val releaseStalledBody = CompletableDeferred<Unit>()
        val host = ResponsesTestHost.open { event ->
            if (event is AgentStreamEvent.TextReplace && event.text == "answer") successPreview.complete(Unit)
        }
        host.append(user)
        val partial = answer.copy(content = listOf(ContentItem.OutputText("discard this partial response")))
        val requests = ConcurrentLinkedQueue<ResponsesApiRequest>()
        val firstEventDelayMillis = 50L
        val streamDelayMillis = 20L
        withResponsesEndpoint(
            respond = { attempt ->
                requests += OpenAiJsonCodec.decodeFromString(ResponsesApiRequest.serializer(), receiveText())
                response.header("x-request-id", "req-$attempt")
                when (attempt) {
                    1 -> {
                        response.header("x-codex-turn-state", "discard-this-turn-state")
                        respondBytesWriter(ContentType.Text.EventStream) {
                            writeStringUtf8(
                                sseFrame(ResponsesStreamEvent.Created(Response(id = "stalled"))) +
                                    sseFrame(ResponsesStreamEvent.OutputItemDone(0, partial)) +
                                    sseFrame(ResponsesStreamEvent.OutputItemDone(1, toolCall)),
                            )
                            flush()
                            // The first response never ends until the provider request has returned.
                            releaseStalledBody.await()
                        }
                    }
                    2 -> respondBytesWriter(ContentType.Text.EventStream) {
                        delay(firstEventDelayMillis)
                        writeStringUtf8(
                            sseFrame(ResponsesStreamEvent.Created(Response(id = "finished"))) +
                                sseFrame(ResponsesStreamEvent.OutputItemDone(0, answer)),
                        )
                        flush()
                        successPreview.await()
                        delay(streamDelayMillis)
                        writeStringUtf8(
                            sseFrame(ResponsesStreamEvent.Completed(Response(
                                id = "finished", usage = TokenUsage(inputTokens = 10, outputTokens = 2, totalTokens = 12),
                            ))),
                        )
                        flush()
                    }
                    else -> error("Unexpected HTTP attempt $attempt")
                }
            },
            onExit = {
                releaseStalledBody.complete(Unit)
                successPreview.complete(Unit)
            },
        ) { client, attempts ->
            assertEquals(RequestFinish.Finish, ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() })
            assertEquals(2, attempts.get())
        }
        assertEquals(2, requests.size)
        assertTrue(requests.all { !it.store && it.previousResponseId == null && it.input == user.toResponseHistoryItems() })
        assertEquals(2, host.streams.size)
        assertTrue(host.streams.first().any { it is AgentStreamEvent.TextReplace && it.text == "discard this partial response" })
        assertTrue(host.streams.first().any { it is AgentStreamEvent.ToolCallStarted && it.callId == toolCall.callId })
        val retry = assertIs<StableRetry>(host.records(AgentCommitType.Retry).single())
        assertEquals(1, retry.attempt)
        assertContains(retry.message, "req-1")
        assertContains(retry.message, "stalled")
        assertEquals(emptyList(), host.records(
            AgentCommitType.Error, AgentCommitType.UnstableSnapshot, AgentCommitType.AssistantMessageCommentary,
        ))
        assertNull(host.activeContinuation())
        assertEquals(
            listOf(StableAssistantMessage(answer.content, answer.id, answer.phase)),
            host.records(AgentCommitType.AssistantMessageFinal),
        )
        val meta = assertIs<LlmRequestMeta.Response>(host.records(AgentCommitType.LlmRequestMetaResponse).single())
        assertEquals(1, meta.retries)
        assertEquals(2L, meta.outputTokens)
        assertEquals("finished", meta.diagnostics?.responseId)
        assertEquals("req-2", meta.diagnostics?.requestId)
        assertTrue(assertNotNull(meta.ttftNanoseconds) >= firstEventDelayMillis * 1_000_000)
        assertTrue(meta.elapsedNanoseconds >= streamDelayMillis * 1_000_000)
    }

    test("quota beats a stale-continuation hint and fails without either layer retrying") {
        val host = ResponsesTestHost.open()
        val previous = host.continuation("usable-cursor")
        host.append(user, previous)
        val sentCursor = CompletableDeferred<String?>()
        withResponsesEndpoint(respond = {
            sentCursor.complete(OpenAiJsonCodec.decodeFromString(ResponsesApiRequest.serializer(), receiveText()).previousResponseId)
            response.header("x-request-id", "req-quota")
            respondText(
                """{"error":{"code":"previous_response_not_found","type":"usage_limit_reached","message":"Monthly quota exhausted"}}""",
                ContentType.Application.Json,
                HttpStatusCode.TooManyRequests,
            )
        }) { client, attempts ->
            val failure = assertFailsWith<IllegalStateException> {
                ResponsesLlmProvider(client, storeResponses = true).requestLlm(host, host.turn()) { emptyList() }
            }
            val diagnostic = assertNotNull((failure as io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier).failureDiagnostic)
            assertEquals(429, diagnostic.httpStatus)
            assertEquals(OpenAiFailureReason.InsufficientQuota, diagnostic.reason)
            assertEquals("usage_limit_reached", diagnostic.errorType)
            assertEquals("Monthly quota exhausted", diagnostic.errorMessage)
            assertEquals("req-quota", diagnostic.requestId)
            assertEquals(1, attempts.get())
            assertEquals("usable-cursor", sentCursor.await())
        }
        assertEquals(emptyList(), host.records(AgentCommitType.Retry, AgentCommitType.ContinuationInvalid, AgentCommitType.CompactionReplay))
        assertEquals(previous, host.activeContinuation())
        assertTrue(host.records(AgentCommitType.Error).isEmpty())
    }

    test("spend limit 429 and terminal stream failures do not retry while stream capacity errors retry") {
        // 1. HTTP 429 api_key_spend_limit_exceeded -> zero retries
        run {
            val host = ResponsesTestHost.open()
            host.append(user)
            withResponsesEndpoint(respond = {
                respondText(
                    """{"error":{"type":"insufficient_quota","code":"api_key_spend_limit_exceeded","message":"Spend limit reached"}}""",
                    ContentType.Application.Json,
                    HttpStatusCode.TooManyRequests,
                )
            }) { client, attempts ->
                val failure = assertFailsWith<IllegalStateException> {
                    ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() }
                }
                val diagnostic = assertNotNull((failure as io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier).failureDiagnostic)
                assertEquals(OpenAiFailureReason.SpendLimitExceeded, diagnostic.reason)
                assertEquals(1, attempts.get())
            }
            assertEquals(emptyList(), host.records(AgentCommitType.Retry))
        }

        // 2. SSE response.failed with model_not_found / inference_hook_denied -> zero retries
        for ((code, expectedReason) in listOf(
            "model_not_found" to OpenAiFailureReason.ModelNotFound,
            "inference_hook_denied" to OpenAiFailureReason.InferenceHookDenied,
        )) {
            val host = ResponsesTestHost.open()
            host.append(user)
            var attempts = 0
            val client = mockOpenAiClient {
                createResponse { _ ->
                    attempts++
                    flowOf(
                        ResponsesStreamEvent.Failed(
                            FailedResponse(ResponseError(code = code, message = "Denied: $code"), id = "resp_fail"),
                        ),
                    )
                }
            }
            val failure = assertFailsWith<IllegalStateException> {
                ResponsesLlmProvider(client, retryDelay = {}).requestLlm(host, host.turn()) { emptyList() }
            }
            val diagnostic = assertNotNull((failure as io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier).failureDiagnostic)
            assertEquals(expectedReason, diagnostic.reason)
            assertEquals(1, attempts, "Expected no retries for $code")
        }

        // 3. SSE response.failed with server_is_overloaded / policy_capacity_unavailable / slow_down -> retries and recovers
        for (code in listOf("server_is_overloaded", "policy_capacity_unavailable", "slow_down")) {
            val host = ResponsesTestHost.open()
            host.append(user)
            var attempts = 0
            val client = mockOpenAiClient {
                createResponse { _ ->
                    attempts++
                    if (attempts == 1) {
                        flowOf(
                            ResponsesStreamEvent.Failed(
                                FailedResponse(ResponseError(code = code, message = "Temporary: $code"), id = "resp_retry"),
                            ),
                        )
                    } else {
                        flowOf(ResponsesStreamEvent.Completed(Response(id = "resp_ok", output = listOf(answer))))
                    }
                }
            }
            assertEquals(
                RequestFinish.Finish,
                ResponsesLlmProvider(client, retryDelay = {}).requestLlm(host, host.turn()) { emptyList() },
            )
            assertEquals(2, attempts, "Expected stream retry for $code")
            assertEquals(1, host.records(AgentCommitType.Retry).size)
        }
    }

    test("unclassified transient 429 uses the HTTP budget before a provider retry") {
        val host = ResponsesTestHost.open()
        host.append(user)
        withResponsesEndpoint(respond = { attempt ->
            if (attempt <= 2) {
                respondText("""{"error":{"code":"vendor_throttle","message":"Slow down"}}""",
                    ContentType.Application.Json, HttpStatusCode.TooManyRequests)
            } else {
                respondText(sseFrame(ResponsesStreamEvent.Completed(Response(id = "ok", output = listOf(answer)))),
                    ContentType.Text.EventStream)
            }
        }) { client, attempts ->
            assertEquals(RequestFinish.Finish, ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() })
            assertEquals(3, attempts.get())
        }
        assertEquals(2, host.streams.size, "Two sends share the first provider attempt")
        assertContains(assertIs<StableRetry>(host.records(AgentCommitType.Retry).single()).message, "vendor_throttle")
        assertEquals(emptyList(), host.records(AgentCommitType.Error))
    }

    test("invalid_encrypted_content on a normal turn heals an active encrypted compaction checkpoint to plaintext summary and continues") {
        val host = ResponsesTestHost.open()
        host.append(
            StableUserMessage(listOf(ContentItem.InputText("early requirement"))),
            StableAssistantMessage(listOf(ContentItem.OutputText("confirmed decision")), phase = MessagePhase.FinalAnswer),
            StableContextCompaction(id = ResponseItemId("cmp_old"), encryptedContent = "undecryptable-blob"),
            host.continuation("stale-cursor"),
            user,
        )
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            createResponse { request ->
                requests += request
                when (requests.size) {
                    1 -> flowOf(
                        ResponsesStreamEvent.Failed(
                            FailedResponse(
                                error = ResponseError(
                                    code = "invalid_encrypted_content",
                                    type = "invalid_request_error",
                                    message = "The encrypted content for item cmp_old could not be verified.",
                                ),
                            ),
                        ),
                    )
                    2 -> flowOf(
                        ResponsesStreamEvent.OutputTextDelta("sum", 0, 0, "Healed plaintext summary."),
                        ResponsesStreamEvent.Completed(Response(id = "summary-resp")),
                    )
                    else -> flowOf(
                        ResponsesStreamEvent.OutputItemDone(0, answer),
                        ResponsesStreamEvent.Completed(Response(id = "final-resp")),
                    )
                }
            }
        }.use { client ->
            val result = ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() }
            assertEquals(RequestFinish.Finish, result)
        }
        assertEquals(3, requests.size)
        assertTrue(requests[0].input.any { it is ResponseItem.Compaction })
        assertTrue(requests[1].input.none { it is ResponseItem.Compaction })
        assertTrue(requests[2].input.none { it is ResponseItem.Compaction })
        val summary = assertIs<StableSummaryCompaction>(host.records(AgentCommitType.SummaryCompaction).single())
        assertEquals("Healed plaintext summary.", summary.summary)
        val latestSettings = host.storage.getSettingsAt(host.storage.latestIndex())
        assertEquals(8, latestSettings.windowNumber)
        assertEquals(StableContinuationInvalid("compaction_summary"), host.records(AgentCommitType.ContinuationInvalid).single())
        assertEquals(emptyList(), host.records(AgentCommitType.Error))
    }

    test("invalid_encrypted_content self-heal runs at most once per turn and does not loop") {
        val host = ResponsesTestHost.open()
        host.append(
            StableUserMessage(listOf(ContentItem.InputText("early requirement"))),
            StableContextCompaction(id = ResponseItemId("cmp_old"), encryptedContent = "undecryptable-blob"),
            user,
        )
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            createResponse { request ->
                requests += request
                if (requests.size == 2) {
                    flowOf(
                        ResponsesStreamEvent.OutputTextDelta("sum", 0, 0, "Healed once."),
                        ResponsesStreamEvent.Completed(Response(id = "summary-resp")),
                    )
                } else {
                    flowOf(
                        ResponsesStreamEvent.Failed(
                            FailedResponse(
                                error = ResponseError(
                                    code = "invalid_encrypted_content",
                                    type = "invalid_request_error",
                                    message = "The encrypted content could not be verified.",
                                ),
                            ),
                        ),
                    )
                }
            }
        }.use { client ->
            assertFailsWith<IllegalStateException> {
                ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() }
            }
        }
        assertEquals(3, requests.size)
        assertEquals(1, host.records(AgentCommitType.SummaryCompaction).size)
        assertEquals(emptyList(), host.records(AgentCommitType.Error))
    }

    test("invalid_encrypted_content during RemoteV2 compaction falls back to plaintext StableSummaryCompaction") {
        val host = ResponsesTestHost.open()
        host.append(
            StableUserMessage(listOf(ContentItem.InputText("original history"))),
            StableContextCompaction(id = ResponseItemId("cmp_old"), encryptedContent = "undecryptable-blob"),
            user,
        )
        val bodies = mutableListOf<ResponsesApiRequest>()
        withResponsesEndpoint(respond = { attempt ->
            bodies += OpenAiJsonCodec.decodeFromString(ResponsesApiRequest.serializer(), receiveText())
            if (attempt == 1) {
                respondText(
                    """{"error":{"type":"invalid_request_error","code":"invalid_encrypted_content","message":"The encrypted content could not be verified."}}""",
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
            } else {
                respondText(
                    sseFrame(ResponsesStreamEvent.OutputTextDelta("sum", 0, 0, "Compaction fallback summary.")) +
                        sseFrame(ResponsesStreamEvent.Completed(Response(id = "summary-compact"))),
                    ContentType.Text.EventStream,
                )
            }
        }) { client, attempts ->
            val provider = ResponsesLlmProvider(client)
            provider.compact(
                host,
                CompactionTrigger.Manual,
                CompactionReason.UserRequested,
                CompactionPhase.StandaloneTurn,
            )
            assertEquals(2, attempts.get())
        }
        assertEquals(2, bodies.size)
        assertTrue(bodies[0].input.any { it is ResponseItem.Compaction })
        assertTrue(bodies[1].input.none { it is ResponseItem.Compaction })
        val summary = assertIs<StableSummaryCompaction>(host.records(AgentCommitType.SummaryCompaction).single())
        assertEquals("Compaction fallback summary.", summary.summary)
        assertEquals(8, host.storage.getSettingsAt(host.storage.latestIndex()).windowNumber)
        assertEquals(StableContinuationInvalid("compaction_summary"), host.records(AgentCommitType.ContinuationInvalid).single())
        assertEquals(emptyList(), host.records(AgentCommitType.Error))
    }

    test("invalid_encrypted_content without an encrypted compaction checkpoint fails without self-healing") {
        val host = ResponsesTestHost.open()
        host.append(user)
        var calls = 0
        mockOpenAiClient {
            createResponse {
                calls += 1
                flowOf(
                    ResponsesStreamEvent.Failed(
                        FailedResponse(
                            error = ResponseError(
                                code = "invalid_encrypted_content",
                                type = "invalid_request_error",
                                message = "Encrypted reasoning item could not be verified.",
                            ),
                        ),
                    ),
                )
            }
        }.use { client ->
            assertFailsWith<IllegalStateException> {
                ResponsesLlmProvider(client).requestLlm(host, host.turn()) { emptyList() }
            }
        }
        assertEquals(1, calls)
        assertEquals(emptyList(), host.records(AgentCommitType.SummaryCompaction))
        assertEquals(emptyList(), host.records(AgentCommitType.Error))
    }
}

private fun sseFrame(event: ResponsesStreamEvent): String =
    "data: ${OpenAiJsonCodec.encodeToString(ResponsesStreamEvent.serializer(), event)}\n\n"

private suspend fun withResponsesEndpoint(
    respond: suspend ApplicationCall.(Int) -> Unit,
    onExit: () -> Unit = {},
    block: suspend (OpenAiClient, AtomicInteger) -> Unit,
) {
    val attempts = AtomicInteger()
    val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        routing { post("/responses") { respond(call, attempts.incrementAndGet()) } }
    }
    try {
        server.startSuspend()
        val port = server.engine.resolvedConnectors().single().port
        OpenAiClient(
            authStore = InMemoryOpenAiAuthStore(OpenAiSubscriptionAuthState(accessToken = "test-token", accountId = null)),
            config = OpenAiClientConfig(
                baseUrl = "http://127.0.0.1:$port",
                sseSocketTimeoutMillis = 30_000,
                sseIdleTimeoutMillis = 1_000,
                retry = OpenAiClientRetryConfig(maxRetries = 1, baseDelayMillis = 1, maxDelayMillis = 1, randomizationMillis = 0),
            ),
        ).use { client -> withTimeout(10_000) { block(client, attempts) } }
    } finally {
        onExit()
        withContext(NonCancellable) { server.stopSuspend() }
    }
}

private class ResponsesTestHost(
    override val storage: InMemoryKodexAgentStorage,
    private val owned: MainTrackFrontier,
    private val onStreamEvent: (AgentStreamEvent) -> Unit,
) : ProviderHost {
    val streams = mutableListOf<List<AgentStreamEvent>>()
    val leadingControl = MutableStateFlow<TurnControl?>(null)

    override suspend fun currentFrontier() = storage.currentMainTrackFrontier()
    override suspend fun requireActiveTurn() {
        val current = currentFrontier()
        check(current.revertClock == owned.revertClock && current.turnClock == owned.turnClock)
    }
    override fun observePreemptingControl() = leadingControl.filter { it.canPreempt() }.map { Unit }
    override suspend fun hasValidPreemptingControl() = leadingControl.value.canPreempt()

    private fun TurnControl?.canPreempt(): Boolean {
        if (this?.targetEpoch?.let { it != owned.revertClock } == true) return false
        return when (this) {
            is TurnControl.Steer -> events.isNotEmpty()
            is TurnControl.ReconfigureExecution -> true
            is TurnControl.Revert -> true
            else -> false
        }
    }
    override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T {
        requireActiveTurn()
        val events = mutableListOf<AgentStreamEvent>()
        streams.add(events)
        return block(ProviderStreamSink { event ->
            events.add(event)
            onStreamEvent(event)
        })
    }
    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int =
        storage.commitIfAt(expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits)

    override suspend fun append(commits: List<AgentCommit>, patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?): Int {
        requireActiveTurn()
        return if (patchSettings == null) storage.commitIfAt(owned.revertClock, owned.turnClock, null, commits)
        else storage.patchSettingsIfAt(owned.revertClock, owned.turnClock, commits, OracleTimestamp, patchSettings)
            ?: currentFrontier().mainTrackIndex
    }

    override suspend fun addPending(pending: PendingRecord): Int {
        requireActiveTurn()
        return storage.addPendingIfAt(owned.revertClock, owned.turnClock, pending, OracleTimestamp)
    }

    override suspend fun settlePending(
        pending: PendingRecord, completed: AgentCommit.CompletedTool?, trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int {
        requireActiveTurn()
        return storage.settlePendingIfAt(owned.revertClock, owned.turnClock, pending, completed, OracleTimestamp, trailingCommits, patchSettings)
    }

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Int {
        requireActiveTurn()
        return storage.replacePendingIfAt(owned.revertClock, owned.turnClock, oldPending, newPending, OracleTimestamp)
    }

    override suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode): AskUserEntry =
        error("Unexpected question")

    override suspend fun rollbackAcpContinuationIfPresent(
        externalSessionId: String,
        created: Boolean,
        expectedNextWatermark: Int,
        previousWatermark: Int?,
    ): Boolean = storage.rollbackAcpContinuationAt(
        owned, externalSessionId, created, expectedNextWatermark, previousWatermark, OracleTimestamp,
    )

    override suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
    ): Boolean = storage.invalidateAcpContinuationAt(owned, externalSessionId, reason, OracleTimestamp)

    suspend fun append(vararg commits: AgentCommit): Int = commit(currentFrontier(), commits.toList())
    fun continuation(id: String, turnState: String? = null) = StableContinuation(
        ContinuationCursor.Responses(providerConfig.providerId, providerConfig.model, providerSettings.cwd, turnState, id),
        owned.revertClock.value,
    )
    fun turn() = ProviderTurn()
    suspend fun activeContinuation() = storage.latestActiveContinuation(owned.revertClock.value, currentFrontier().mainTrackIndex)
    suspend fun records(vararg types: AgentCommitType): List<AgentCommit> =
        storage.getCommitsIn(0..currentFrontier().mainTrackIndex, types.toSet(), owned.revertClock).map { it.commit }

    companion object {
        suspend fun open(onStreamEvent: (AgentStreamEvent) -> Unit = {}): ResponsesTestHost {
            val storage = InMemoryKodexAgentStorage(providerSettings)
            val host = ResponsesTestHost(storage, storage.beginTurn().second, onStreamEvent)
            // New storage starts at window zero; these requests exercise a later persisted window.
            host.append(storage.getSettingsAt(0).copy(windowNumber = 7))
            return host
        }
    }
}
