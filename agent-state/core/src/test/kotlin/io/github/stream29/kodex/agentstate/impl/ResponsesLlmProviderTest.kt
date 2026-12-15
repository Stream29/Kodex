package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.renderSubagentCompletionRequiredPrompt
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiClientConfig
import io.github.stream29.kodex.openai.client.OpenAiClientRetryConfig
import io.github.stream29.kodex.openai.client.contract.*
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.*
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.io.files.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val providerConfig = AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))
private val providerSettings = KodexAgentSettings(cwd = AgentCwd("env", "/project"), runner = AgentRunnerSettings.Responses(providerConfig), threadId = "test-thread")
private val providerUser = StableUserMessage(listOf(ContentItem.InputText("question")))
private val providerAnswer = ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("answer")), phase = MessagePhase.FinalAnswer)
private val providerToolCall = ResponseItem.FunctionCall(callId = "call", name = "unknown", arguments = "{}")

private suspend fun openProviderHost(onStreamEvent: (AgentStreamEvent) -> Unit = {}): TestProviderHost {
    val storage = InMemoryKodexAgentStorage(providerSettings)
    val host = TestProviderHost(storage, OracleClock, onStreamEvent).also { it.acquire() }
    host.appendCommits(storage.getSettingsAt(0).copy(windowNumber = 7))
    return host
}

private suspend fun TestProviderHost.responseObservation(): ResponsesRequestDiagnostics {
    val row = storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.ResponsesObservation)).single()
    return assertNotNull(assertIs<StableResponsesObservation>(row.commit).diagnostics.responses)
}

private suspend fun TestProviderHost.providerContinuation(id: String, turnState: String? = null) = StableContinuation(
    ContinuationCursor.Responses(providerConfig.providerId, providerConfig.model, providerSettings.cwd, turnState, id),
    currentFrontier().revertClock.value,
)

val responsesLlmProviderTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("rename, settings CAS, and subagent creation land during streaming; trailing subagent event is visible across suffix, compaction, and switch") {
        withTimeout(5_000) {
            val host = openProviderHost()
            host.appendCommits(providerUser)
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val created = StableSubagentCreatedEvent(AgentId(42), "worker")
            val state = KodexAgentState(host.storage, { _, _ -> error("unexpected ask") })
            mockOpenAiClient {
                createResponse { flow { emit(ResponsesStreamEvent.OutputItemDone(0, providerAnswer)); entered.complete(Unit); finish.await(); emit(ResponsesStreamEvent.Completed(Response(id = "complete"))) } }
            }.use { client ->
                val request = async { testResponsesProvider(client).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource) }
                try {
                    entered.await()
                    val epoch = host.storage.currentHead().revertClock
                    host.storage.patchSettingsIfAt(epoch, timestamp = OracleTimestamp) { it.copy(name = "renamed") }
                    val renamed = host.storage.getSettingsAt(host.storage.latestIndex())
                    assertTrue(state.compareAndSetSettings(renamed, renamed.copy(instructions = "new instructions")))
                    val beforeCreate = host.currentFrontier()
                    state.recordSubagentCreation(created)
                    assertEquals(beforeCreate, host.currentFrontier())
                } finally { finish.complete(Unit) }
                assertEquals(RequestFinish.Finish, request.await())
            }
            val latest = host.storage.getSettingsAt(host.storage.latestIndex())
            assertEquals("renamed", latest.name)
            assertEquals("new instructions", latest.instructions)
            assertEquals(listOf(created), host.records(AgentCommitType.EventSubagentCreated))
            assertEquals(providerAnswer.content, assertIs<StableAssistantMessage>(host.records(AgentCommitType.AssistantMessageFinal).single()).content)
            assertTrue(host.records(AgentCommitType.Error).isEmpty())
        }

        val host = openProviderHost()
        host.appendCommits(providerUser, host.providerContinuation("previous"))
        val event = StableSubagentCreatedEvent(AgentId(42))
        val state = KodexAgentState(host.storage, { _, _ -> error("unexpected ask") })
        state.recordSubagentCreation(event)
        assertTrue(host.storage.latestIndex() > host.currentFrontier().mainTrackIndex)
        mockOpenAiClient {
            createResponse { req -> assertEquals("previous", req.previousResponseId); assertEquals(event.toResponseHistoryItems(), req.input); flowOf(ResponsesStreamEvent.Completed(Response(id = "empty"))) }
            createRemoteCompactionV2Response { req -> assertTrue(req.input.containsAll(event.toResponseHistoryItems())); RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "checkpoint"), null) }
        }.use { client ->
            val provider = testResponsesProvider(client)
            assertEquals(RequestFinish.Finish, testResponsesProvider(client, storeResponses = true).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
            val tail = StableSubagentCreatedEvent(AgentId(43))
            state.recordSubagentCreation(tail)
            provider.compact(host, EmptyTestPrefixSource, CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
            assertEquals(listOf(event, tail), assertIs<StableContextCompaction>(host.records(AgentCommitType.CompactionReplay).single()).retainedItems.filterIsInstance<StableSubagentCreatedEvent>())

            val switchTail = StableSubagentCreatedEvent(AgentId(44))
            state.recordSubagentCreation(switchTail)
            val execution = KodexAgentState(host.storage, { _, _ -> error("unexpected ask") }, AgentStateExecution(provider, host))
            var checked = false
            val codec = object : SwitchCodec by provider.switchCodec {
                override suspend fun validateReplay(replay: SwitchReplayInput, target: SwitchLlmRequest, targetSettings: KodexAgentSettings, nativeCheckpointProviderId: String?): SwitchReplaySelection {
                    assertTrue(switchTail in replay.window); checked = true; return SwitchReplaySelection(false)
                }
            }
            assertIs<SwitchLlmResult.Applied>(execution.switchLlm(SwitchLlmRequest(providerSettings.cwd, providerConfig.copy(model = OpenAiModelId("other"))), codec))
            assertTrue(checked)
        }
    }

    test("frontier conflicts pass through and missing remote cursor replays full checkpoint window without retry") {
        val host = openProviderHost()
        host.appendCommits(providerUser)
        val expected = host.currentFrontier()
        val failureCases = listOf(
            MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex, expected.copy(mainTrackIndex = expected.mainTrackIndex + 1)),
            MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex, expected.copy(turnClock = TurnClock(expected.turnClock.value + 1))),
            RevertClockMismatchException(expected.revertClock, RevertClock(expected.revertClock.value + 1)),
            RecoverableTurnInterruptionException("disconnected"),
        )
        mockOpenAiClient {}.use { client ->
            for (failure in failureCases) {
                val failingHost = object : ProviderHost by host {
                    override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T = throw failure
                }
                val thrown = assertFailsWith<IllegalStateException> { testResponsesProvider(client).requestLlm(failingHost, ProviderTurn(), EmptyTestPrefixSource) }
                assertEquals(failure::class, thrown::class)
                assertEquals(failure.message, thrown.message)
                assertTrue(host.records(AgentCommitType.Error).isEmpty())
            }
        }

        // Missing remote cursor (previous_response_not_found) replays active checkpoint window without retry or error.
        val replayHost = openProviderHost()
        val cp = StableContextCompaction(encryptedContent = "checkpoint-ciphertext", retainedItems = listOf(providerUser))
        val comment = StableAssistantMessage(providerAnswer.content, phase = MessagePhase.Commentary)
        replayHost.appendCommits(cp)
        val beforeUser = replayHost.appendCommits(comment, replayHost.providerContinuation("expired", "turn-state"))
        replayHost.appendCommits(StableRetry(1, "old obs"), StableError("old error"))
        replayHost.appendCommits(providerUser)
        replayHost.appendCommits(StableMessageCommit("internal progress note"))
        val beforeReplayIdx = replayHost.storage.latestIndex()
        val requests = mutableListOf<ResponsesApiRequest>()
        val replayPrefixSource = AgentContextPrefixSource { settings, _ ->
            AgentContextPrefix(
                cwd = settings.cwd.path,
                agentMd = AgentsMdInstructions(
                    globalInstructions = listOf(AgentsMdInstruction(Path("/AGENTS.md"), "custom-replay-prefix")),
                ),
                requestUserInputMode = settings.requestUserInputMode,
            )
        }
        mockOpenAiClient {
            createResponse { req, headers ->
                requests += req
                if (requests.size == 1) flowOf(ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(code = "previous_response_not_found"))))
                else {
                    headers(OpenAiResponseHeaders("new-state", "request"))
                    flowOf(ResponsesStreamEvent.OutputItemDone(0, providerAnswer), ResponsesStreamEvent.Completed(Response(id = "fresh")))
                }
            }
        }.use { client ->
            assertEquals(RequestFinish.Finish, testResponsesProvider(client, storeResponses = true).requestLlm(replayHost, ProviderTurn(beforeInputsIndex = beforeUser), replayPrefixSource))
        }
        assertTrue(requests.all { it.store })
        assertEquals(listOf("expired", null), requests.map { it.previousResponseId })
        assertEquals(providerUser.toResponseHistoryItems(), requests[0].input)
        assertContains(requests[1].input[1].toString(), "custom-replay-prefix")
        assertEquals(cp.toResponseHistoryItems() + comment.toResponseHistoryItems() + providerUser.toResponseHistoryItems(), requests[1].input.withoutRenderedPrefix())
        for (req in requests) {
            assertEquals("test-thread", req.promptCacheKey)
            assertEquals("test-thread", req.clientMetadata?.threadId)
            assertEquals("test-thread:7", req.clientMetadata?.windowId)
        }
        assertEquals(listOf(StableContinuationInvalid("previous_response_not_found")), replayHost.records(AgentCommitType.ContinuationInvalid))
        assertTrue(replayHost.storage.getCommitsIn((beforeReplayIdx + 1)..replayHost.storage.latestIndex(), setOf(AgentCommitType.Retry, AgentCommitType.Error)).isEmpty())
        val cursor = assertIs<ContinuationCursor.Responses>(replayHost.activeContinuation()?.cursor)
        assertEquals("fresh", cursor.previousResponseId)
        assertEquals("new-state", cursor.turnState)
        assertEquals(2, replayHost.streams.size)
        assertTrue(replayHost.streams.last().any { it is AgentStreamEvent.MessageStarted && it.phase == MessagePhase.FinalAnswer })
    }

    for (controlKind in listOf("Steer", "ReconfigureExecution", "Revert")) {
        test("a leading $controlKind cancels the in-flight stream without committing its output and returns Continue") {
            withTimeout(5_000) {
                val host = openProviderHost()
                host.appendCommits(providerUser)
                val before = host.storage.currentHead()
                val streaming = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                mockOpenAiClient {
                    createResponse {
                        flow {
                            try { emit(ResponsesStreamEvent.OutputItemDone(0, providerAnswer)); streaming.complete(Unit); awaitCancellation() }
                            finally { cancelled.complete(Unit) }
                        }
                    }
                }.use { client ->
                    val result = async { testResponsesProvider(client).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource) }
                    streaming.await()
                    val control = when (controlKind) {
                        "ReconfigureExecution" -> TurnControl.ReconfigureExecution("reconfigure", before.revertClock, ExecutionConfigurationIntent.Patch.WorkingDirectory("/new"))
                        "Revert" -> TurnControl.Revert("revert", before.revertClock, 0)
                        else -> TurnControl.Steer("steer", events = listOf(providerUser))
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

    test("preemption arbitration: leading reconfigure Deferred, tight pre-send Deferred, commit-wins Finish, auto-compact Deferred, and backoff Continue") {
        run {
            val host = openProviderHost()
            host.appendCommits(providerUser)
            host.leadingControl.value = TurnControl.ReconfigureExecution("reconfigure", null, ExecutionConfigurationIntent.Patch.WorkingDirectory("/new"))
            mockOpenAiClient { createResponse { error("Must not open an HTTP stream when reconfiguration is already pending") } }.use { client ->
                assertEquals(RequestFinish.Deferred, testResponsesProvider(client).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
            }
            assertTrue(host.streams.isEmpty())
        }

        run {
            val host = openProviderHost()
            host.appendCommits(providerUser)
            val streamingHost = object : ProviderHost by host {
                override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T {
                    host.leadingControl.value = TurnControl.Steer("late-steer", events = listOf(providerUser))
                    return host.withStreamingOutput(block)
                }
            }
            mockOpenAiClient { createResponse { error("Must not call createResponse after tight pre-send preemption check") } }.use { client ->
                assertEquals(RequestFinish.Deferred, testResponsesProvider(client).requestLlm(streamingHost, ProviderTurn(), EmptyTestPrefixSource))
            }
        }

        withTimeout(5_000) {
            val host = openProviderHost()
            host.appendCommits(providerUser)
            val appendEntered = CompletableDeferred<Unit>()
            val releaseAppend = CompletableDeferred<Unit>()
            val gatingHost = object : ProviderHost by host {
                override suspend fun append(
                    commits: List<AgentCommit>,
                    patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
                    pendingDrafts: List<PendingToolDraft>?,
                ): Int {
                    appendEntered.complete(Unit); releaseAppend.await()
                    return host.append(commits, patchSettings, pendingDrafts)
                }
            }
            mockOpenAiClient { createResponse { flowOf(ResponsesStreamEvent.OutputItemDone(0, providerAnswer), ResponsesStreamEvent.Completed(Response(id = "commit-win"))) } }.use { client ->
                val result = async { testResponsesProvider(client).requestLlm(gatingHost, ProviderTurn(), EmptyTestPrefixSource) }
                try { appendEntered.await(); host.leadingControl.value = TurnControl.Steer("after-commit-gate", events = listOf(providerUser)) }
                finally { releaseAppend.complete(Unit) }
                assertEquals(RequestFinish.Finish, result.await())
            }
            assertEquals(1, host.records(AgentCommitType.AssistantMessageFinal).size)
        }

        withTimeout(5_000) {
            val h1 = openProviderHost()
            h1.appendCommits(providerUser, LlmRequestMeta.Usage(totalTokens = 2_000))
            val compactEntered = CompletableDeferred<Unit>()
            val compactCancelled = CompletableDeferred<Unit>()
            mockOpenAiClient {
                createRemoteCompactionV2Response { compactEntered.complete(Unit); try { awaitCancellation() } finally { compactCancelled.complete(Unit) } }
                createResponse { error("Must not open sampling stream after compaction preemption") }
            }.use { client ->
                val result = async { testResponsesProvider(client, contextBudgetTokens = { _, _ -> 1_000L }).requestLlm(h1, ProviderTurn(), EmptyTestPrefixSource) }
                compactEntered.await()
                h1.leadingControl.value = TurnControl.Steer("steer-during-compact", events = listOf(providerUser))
                assertEquals(RequestFinish.Deferred, result.await())
                assertTrue(compactCancelled.isCompleted)
            }
            assertTrue(h1.records(AgentCommitType.CompactionReplay).isEmpty())

            val h2 = openProviderHost()
            h2.appendCommits(providerUser, LlmRequestMeta.Usage(totalTokens = 2_000))
            val postCompactHost = object : ProviderHost by h2 {
                override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>, replayThrough: Int?): Int {
                    val idx = h2.commit(expected, commits, replayThrough)
                    if (commits.any { it is StableContextCompaction }) h2.leadingControl.value = TurnControl.Steer("steer-after-compact", events = listOf(providerUser))
                    return idx
                }
            }
            mockOpenAiClient {
                createRemoteCompactionV2Response { RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "preserved-checkpoint"), null) }
                createResponse { error("Must not open sampling stream when preempted after checkpoint commit") }
            }.use { client ->
                assertEquals(RequestFinish.Deferred, testResponsesProvider(client, contextBudgetTokens = { _, _ -> 1_000L }).requestLlm(postCompactHost, ProviderTurn(), EmptyTestPrefixSource))
            }
            assertEquals(1, h2.records(AgentCommitType.CompactionReplay).size)
        }

        withTimeout(5_000) {
            val host = openProviderHost()
            host.appendCommits(providerUser)
            val backoffEntered = CompletableDeferred<Unit>()
            var attempts = 0
            mockOpenAiClient {
                createResponse { attempts++; flowOf(ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(code = "server_error")))) }
            }.use { client ->
                val result = async { testResponsesProvider(client, retryDelay = { backoffEntered.complete(Unit); awaitCancellation() }).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource) }
                backoffEntered.await()
                host.leadingControl.value = TurnControl.Steer("steer-in-backoff", events = listOf(providerUser))
                assertEquals(RequestFinish.Continue, result.await())
            }
            assertEquals(1, attempts)
            assertEquals(1, host.records(AgentCommitType.Retry).size)
        }
    }

    test("store/cursor/timing/watchdog/hosted-search/retry-math truth table") {
        // Watchdog cleanup preserves PendingAwait & PendingSpawnTerminalAwait.
        run {
            val host = openProviderHost()
            val await = oraclePendingAwait(1)
            val spawnAwait = oracleSpawnAwait(2)
            val spawn = PendingSpawnTerminal(spawnAwait.callId, spawnAwait.itemId, spawnAwait.arguments)
            val ordinary = oraclePendingReadMedia(3)
            host.appendCommits(UnstableSnapshot(listOf(await, spawn, ordinary)))
            host.replacePending(spawn, spawnAwait)
            val commits = mutableListOf<Int>()
            mockOpenAiClient {}.use { client ->
                val provider = testResponsesProvider(client)
                val retained = provider.clearPending(host, "interrupted", includeAwaits = false, onCommitted = commits::add)
                assertEquals(listOf(retained), commits)
                assertEquals(listOf(await, spawnAwait), host.storage.getUnstableAtOrNull(retained))
                assertEquals(AgentState.AwaitPending(listOf(await, spawnAwait)), host.storage.testState())
                assertEquals(listOf(ordinary.toFailedToolEvent("interrupted")), host.records(AgentCommitType.ToolReadMedia))
                val completed = spawnAwait.toFailedToolEvent("terminal disconnected")
                assertEquals(listOf(await), host.storage.getUnstableAtOrNull(provider.completeToolCall(host, completed)))
                assertEquals(listOf(completed), host.records(AgentCommitType.ToolSpawnTerminal))
            }
        }

        // Invalid sentinel / later assistant output prevents reuse; blank response id writes missing_response_id.
        for (invalidate in listOf<AgentCommit>(StableContinuationInvalid("fork"), StableAssistantMessage(providerAnswer.content, phase = MessagePhase.Commentary))) {
            val host = openProviderHost()
            host.appendCommits(providerUser, host.providerContinuation("stale"))
            host.appendCommits(invalidate)
            mockOpenAiClient {
                createResponse { req -> assertNull(req.previousResponseId); assertEquals(providerUser.toResponseHistoryItems().first(), req.input.withoutRenderedPrefix().first()); flowOf(ResponsesStreamEvent.Completed(Response(id = ""))) }
            }.use { client ->
                assertEquals(RequestFinish.Finish, testResponsesProvider(client, storeResponses = true).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
            }
            assertNull(host.activeContinuation())
            assertEquals(StableContinuationInvalid("missing_response_id"), host.records(AgentCommitType.ContinuationInvalid).last())
        }

        // Stateless default (store=false): full replay after tool, sticky turnState ignoring stored previousResponseId, empty no-op.
        val markerPrefix = AgentContextPrefixSource { settings, _ ->
            AgentContextPrefix(
                cwd = settings.cwd.path,
                availableShells = listOf("marker-shell"),
                requestUserInputMode = settings.requestUserInputMode,
            )
        }
        run {
            val host = openProviderHost()
            host.appendCommits(providerUser)
            val requests = mutableListOf<ResponsesApiRequest>()
            mockOpenAiClient {
                createResponse { req ->
                    requests += req
                    if (requests.size == 1) flowOf(ResponsesStreamEvent.OutputItemAdded(0, providerToolCall), ResponsesStreamEvent.OutputItemDone(0, providerToolCall), ResponsesStreamEvent.Completed(Response(id = "tool-response")))
                    else flowOf(ResponsesStreamEvent.Completed(Response(id = "after-tool", output = listOf(providerAnswer))))
                }
            }.use { client ->
                val provider = testResponsesProvider(client)
                assertEquals(RequestFinish.Continue, provider.requestLlm(host, ProviderTurn(), markerPrefix))
                assertNull(host.activeContinuation())
                val failed = StableInvalidToolCall(providerToolCall.callId, invocation = InvalidToolInvocation.Function(providerToolCall.name, arguments = providerToolCall.arguments), message = "unknown tool")
                provider.completeToolCall(host, failed)
                assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), markerPrefix))
                assertTrue(requests.all { !it.store && it.previousResponseId == null })
                assertContains(requests[0].input[1].toString(), "<shell>marker-shell</shell>")
                assertContains(requests[1].input[1].toString(), "<shell>marker-shell</shell>")
                assertEquals(providerUser.toResponseHistoryItems(), requests[0].input.withoutRenderedPrefix())
                assertEquals(providerUser.toResponseHistoryItems() + failed.toResponseHistoryItems(), requests[1].input.withoutRenderedPrefix())
            }
        }
        run {
            val host = openProviderHost()
            val comment = StableAssistantMessage(providerAnswer.content, phase = MessagePhase.Commentary)
            host.appendCommits(comment, host.providerContinuation("stale-v0133-response-id", "sticky-turn"))
            host.appendCommits(providerUser)
            val requests = mutableListOf<ResponsesApiRequest>()
            mockOpenAiClient { createResponse { req -> requests += req; flowOf(ResponsesStreamEvent.Completed(Response(id = "fresh", output = listOf(providerAnswer)))) } }.use { client ->
                assertEquals(RequestFinish.Finish, testResponsesProvider(client).requestLlm(host, ProviderTurn(), markerPrefix))
            }
            val req = requests.single()
            assertFalse(req.store)
            assertNull(req.previousResponseId)
            assertContains(req.input[1].toString(), "<shell>marker-shell</shell>")
            assertEquals(comment.toResponseHistoryItems() + providerUser.toResponseHistoryItems(), req.input.withoutRenderedPrefix())
            val cursor = assertIs<ContinuationCursor.Responses>(host.activeContinuation()?.cursor)
            assertEquals("sticky-turn", cursor.turnState)
            assertNull(cursor.previousResponseId)
        }
        run {
            val host = openProviderHost()
            host.appendCommits(providerUser)
            val before = host.currentFrontier()
            mockOpenAiClient { createResponse { flowOf(ResponsesStreamEvent.Completed(Response(id = "empty"))) } }.use { client ->
                assertEquals(RequestFinish.Finish, testResponsesProvider(client).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
            }
            assertEquals(before, host.currentFrontier())
        }

        // TTFT measured & null stored separately from elapsed time; retry backoff jitter + capped Retry-After.
        for (ttft in listOf(50_000_000L, null)) {
            val host = openProviderHost()
            host.appendCommits(providerUser)
            val completed = ResponsesStreamEvent.Completed(Response(id = "finished"))
            mockOpenAiClient { createResponse { flowOf(ObservedResponseEvent(completed, ObservedResponseCompletion(20.milliseconds, 2, 12, ttftNanoseconds = ttft))).asObservedWireFlow() } }.use { client ->
                assertEquals(RequestFinish.Finish, testResponsesProvider(client).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
            }
            val meta = assertIs<LlmRequestMeta.Response>(host.records(AgentCommitType.LlmRequestMetaResponse).single())
            assertEquals(ttft, meta.ttftNanoseconds)
            assertEquals(20_000_000L, meta.elapsedNanoseconds)
        }
        val random = Random(12)
        assertTrue(responsesRetryDelayMillis(1, null, Clock.System, random) in 900L..1100L)
        assertTrue(responsesRetryDelayMillis(4, null, Clock.System, random) in 7200L..8800L)
        assertEquals(30_000L, responsesRetryDelayMillis(6, OpenAiRetryAfter.Delay(45.seconds), Clock.System, random))

        // Hosted web search stays in history without local tool runtime (absorbed from HostedWebSearchTest).
        val webSearch = ResponseItem.WebSearchCall(status = "completed", action = WebSearchAction.Search(query = "current weather"))
        val assistantMsg = ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("The hosted search completed.")), phase = MessagePhase.FinalAnswer)
        val wsStorage = testStateStorage()
        withTestExecution(wsStorage, mock = {
            createResponse { flowOf(ResponsesStreamEvent.OutputItemDone(0, webSearch), ResponsesStreamEvent.OutputItemDone(1, assistantMsg), ResponsesStreamEvent.Completed(Response(id = "r1", endTurn = true))) }
        }) {
            val inIdx = state.appendUserMessage(listOf(ContentItem.InputText("Find current weather.")))
            assertEquals(RequestFinish.Finish, request())
            val resIdx = wsStorage.latestIndex()
            assertEquals(inIdx + 1, resIdx)
            val group = wsStorage.groupAt(resIdx)
            assertEquals(listOf(StableWebSearchCall(webSearch), StableAssistantMessage(assistantMsg.content, phase = MessagePhase.FinalAnswer)), group.take(2))
            assertTrue(group.none { it is UnstableSnapshot })
            assertEquals(AgentState.AssistantFinal, wsStorage.testState())
            assertEquals(listOf(webSearch, assistantMsg), ModelHistoryProjection().project(wsStorage.activeMessageWindowAt(resIdx)).takeLast(2))
        }
    }

    for (store in listOf(false, true)) {
        val reasoning = ResponseItem.Reasoning(summary = listOf(ReasoningItemReasoningSummary.SummaryText("Prior reasoning")), encryptedContent = "opaque-reasoning")
        val promptText = renderSubagentCompletionRequiredPrompt(waitingAction = "`await_event`", allowUserInput = true)
        val completionPrompt = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText(promptText)))
        val completionPrefix = AgentContextPrefixSource { settings, _ ->
            AgentContextPrefix(
                cwd = settings.cwd.path,
                availableShells = listOf("completion-shell"),
                requestUserInputMode = settings.requestUserInputMode,
            )
        }

        for ((scenario, output, phase) in listOf(
            Triple("a final answer", listOf(providerAnswer), AgentState.AssistantFinal),
            Triple("reasoning only", listOf(reasoning), AgentState.AssistantCommentary),
            Triple("empty output", emptyList(), AgentState.UserMessage),
        )) {
            test("completion recovery after $scenario appends sampling-only input (store=$store)") {
                assertContains(promptText, "`await_event`")
                assertFalse("`kodex event await`" in promptText)
                val host = openProviderHost()
                host.appendCommits(providerUser)
                val requests = mutableListOf<ResponsesApiRequest>()
                mockOpenAiClient {
                    createResponse { req ->
                        requests += req
                        val resp = when (requests.size) { 1 -> Response(id = "initial", output = output); 2 -> Response(id = "recovered"); 3 -> Response(id = "follow-up", endTurn = false); else -> error("Unexpected") }
                        flowOf(ResponsesStreamEvent.Completed(resp))
                    }
                }.use { client ->
                    val provider = testResponsesProvider(client, storeResponses = store)
                    assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), completionPrefix))
                    val f = host.currentFrontier()
                    assertEquals(phase, host.storage.getStateAt(f.revertClock, f.mainTrackIndex))
                    val recovery = ProviderTurn(resumeReason = ResumeReason.SubagentCompletionRequired)
                    assertEquals(RequestFinish.Finish, provider.requestLlm(host, recovery, completionPrefix))
                    assertEquals(listOf(providerUser), host.records(AgentCommitType.UserMessage))

                    val followUp = StableUserMessage(listOf(ContentItem.InputText("Fresh input")))
                    val beforeFollowUp = host.currentFrontier().mainTrackIndex
                    host.appendCommits(followUp)
                    assertEquals(RequestFinish.Continue, provider.requestLlm(host, ProviderTurn(resumeReason = recovery.resumeReason, beforeInputsIndex = beforeFollowUp), completionPrefix))
                    assertEquals(listOf(providerUser, followUp), host.records(AgentCommitType.UserMessage))

                    val (initial, recovered, fresh) = requests
                    val fullHistory = providerUser.toResponseHistoryItems() + output
                    assertContains(initial.input[1].toString(), "<shell>completion-shell</shell>")
                    assertEquals(providerUser.toResponseHistoryItems(), initial.input.withoutRenderedPrefix())
                    assertEquals(if (store) "initial" else null, recovered.previousResponseId)
                    if (store) {
                        assertEquals(listOf(completionPrompt), recovered.input)
                    } else {
                        assertEquals(fullHistory + completionPrompt, recovered.input.withoutRenderedPrefix())
                    }
                    assertEquals(if (store) "recovered" else null, fresh.previousResponseId)
                    if (store) {
                        assertEquals(followUp.toResponseHistoryItems(), fresh.input)
                    } else {
                        assertEquals(fullHistory + followUp.toResponseHistoryItems(), fresh.input.withoutRenderedPrefix())
                    }
                    assertTrue(requests.all { it.store == store })
                }
            }
        }

        test("completion recovery leaves proactive auto-compaction input free of the prompt (store=$store)") {
            val host = openProviderHost()
            host.appendCommits(providerUser, StableAssistantMessage(providerAnswer.content, phase = MessagePhase.FinalAnswer))
            host.appendCommits(LlmRequestMeta.Usage(totalTokens = 2_000), host.providerContinuation("prior"))
            val checkpoint = ResponseItem.Compaction(encryptedContent = "checkpoint")
            val calls = mutableListOf<String>()
            mockOpenAiClient {
                createRemoteCompactionV2Response { req ->
                    calls += "compact"
                    assertNull(req.previousResponseId)
                    assertEquals(providerUser.toResponseHistoryItems() + providerAnswer + ResponseItem.CompactionTrigger, req.input)
                    RemoteCompactionV2Response(checkpoint, null)
                }
                createResponse { req ->
                    calls += "sample"
                    assertEquals(store, req.store)
                    assertNull(req.previousResponseId)
                    assertEquals(listOf(checkpoint, completionPrompt), req.input.takeLast(2))
                    assertEquals(1, req.input.count { it == completionPrompt })
                    flowOf(ResponsesStreamEvent.Completed(Response(id = "recovered")))
                }
            }.use { client ->
                assertEquals(RequestFinish.Finish, testResponsesProvider(client, storeResponses = store, contextBudgetTokens = { _, _ -> 1_000L }).requestLlm(host, ProviderTurn(resumeReason = ResumeReason.SubagentCompletionRequired), completionPrefix))
            }
            assertEquals(listOf("compact", "sample"), calls)
            assertEquals(listOf(providerUser), host.records(AgentCommitType.UserMessage))
            assertEquals(listOf(providerUser), assertIs<StableContextCompaction>(host.records(AgentCommitType.CompactionReplay).single()).retainedItems.filterIsInstance<StableUserMessage>())
        }
    }

    test("storeResponses=true falls back to full window replay when resolved prefix changes") {
        val host = openProviderHost()
        val turn1 = StableUserMessage(listOf(ContentItem.InputText("turn 1")))
        val turn2 = StableUserMessage(listOf(ContentItem.InputText("turn 2")))
        val turn3 = StableUserMessage(listOf(ContentItem.InputText("turn 3")))
        val turn4 = StableUserMessage(listOf(ContentItem.InputText("turn 4")))
        var shells = listOf("bash")
        val dynamicPrefix = AgentContextPrefixSource { settings, includeWorkspaceDocs ->
            assertTrue(includeWorkspaceDocs)
            AgentContextPrefix(
                cwd = settings.cwd.path,
                availableShells = shells,
                requestUserInputMode = settings.requestUserInputMode,
            )
        }
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            createResponse { req ->
                requests += req
                flowOf(ResponsesStreamEvent.Completed(Response(id = "resp-${requests.size}", output = listOf(providerAnswer))))
            }
        }.use { client ->
            val provider = testResponsesProvider(client, prefixSource = dynamicPrefix, storeResponses = true)

            host.appendCommits(turn1)
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), dynamicPrefix))

            // Unchanged prefix -> incremental previous_response_id continuation.
            val before2 = host.currentFrontier().mainTrackIndex
            host.appendCommits(turn2)
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(beforeInputsIndex = before2), dynamicPrefix))

            // Shell catalog change -> prefix changed -> falls back to full window replay with latest prefix.
            shells = listOf("bash", "python")
            val before3 = host.currentFrontier().mainTrackIndex
            host.appendCommits(turn3)
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(beforeInputsIndex = before3), dynamicPrefix))

            // RequestUserInputMode flip -> prefix changed -> falls back to full window replay with NoQuestion instructions.
            val currentSettings = host.storage.getSettingsAt(host.storage.latestIndex())
            host.appendCommits(currentSettings.copy(requestUserInputMode = RequestUserInputMode.NoQuestion))
            val before4 = host.currentFrontier().mainTrackIndex
            host.appendCommits(turn4)
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(beforeInputsIndex = before4), dynamicPrefix))
        }

        assertEquals(listOf(null, "resp-1", null, null), requests.map { it.previousResponseId })
        assertContains(requests[0].input[1].toString(), "<shell>bash</shell>")
        assertEquals(turn1.toResponseHistoryItems(), requests[0].input.withoutRenderedPrefix())
        assertEquals(turn2.toResponseHistoryItems(), requests[1].input)
        assertContains(requests[2].input[1].toString(), "<shell>python</shell>")
        assertEquals(
            (listOf(turn1) + StableAssistantMessage(providerAnswer.content, phase = providerAnswer.phase) +
                turn2 + StableAssistantMessage(providerAnswer.content, phase = providerAnswer.phase) + turn3)
                .flatMap { it.toResponseHistoryItems() },
            requests[2].input.withoutRenderedPrefix(),
        )
        assertFalse("kodex ask" in requests[3].input[0].toString())
        assertContains(requests[3].input[0].toString(), "NoQuestion")
        assertTrue(requests[3].input.withoutRenderedPrefix().containsAll(turn4.toResponseHistoryItems()))
    }

    test("SubagentCompletionRequired under NoQuestion omits user input and kodex ask from recovery prompt") {
        val host = openProviderHost()
        val noQuestion = host.storage.getSettingsAt(host.storage.latestIndex())
            .copy(requestUserInputMode = RequestUserInputMode.NoQuestion)
        host.appendCommits(noQuestion, providerUser)
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            createResponse { req ->
                requests += req
                flowOf(ResponsesStreamEvent.Completed(Response(id = "r-${requests.size}")))
            }
        }.use { client ->
            val provider = testResponsesProvider(client)
            assertEquals(
                RequestFinish.Finish,
                provider.requestLlm(host, ProviderTurn(resumeReason = ResumeReason.SubagentCompletionRequired), EmptyTestPrefixSource),
            )
        }
        val expectedText = renderSubagentCompletionRequiredPrompt(waitingAction = "`await_event`", allowUserInput = false)
        assertFalse("or user input" in expectedText)
        assertFalse("kodex ask" in expectedText)
        assertEquals(
            ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText(expectedText))),
            requests.single().input.last(),
        )
    }
}

val responsesLlmProviderTransportTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("an idle partial stream retries at the provider and commits only the successful attempt and its timing") {
        val successPreview = CompletableDeferred<Unit>()
        val releaseStalledBody = CompletableDeferred<Unit>()
        val host = openProviderHost { event -> if (event is AgentStreamEvent.TextReplace && event.text == "answer") successPreview.complete(Unit) }
        host.appendCommits(providerUser)
        val partial = providerAnswer.copy(content = listOf(ContentItem.OutputText("discard this partial response")))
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
                            writeStringUtf8(sseFrame(ResponsesStreamEvent.Created(Response(id = "stalled"))) + sseFrame(ResponsesStreamEvent.OutputItemDone(0, partial)) + sseFrame(ResponsesStreamEvent.OutputItemDone(1, providerToolCall)))
                            flush()
                            releaseStalledBody.await()
                        }
                    }
                    2 -> respondBytesWriter(ContentType.Text.EventStream) {
                        delay(firstEventDelayMillis)
                        writeStringUtf8(sseFrame(ResponsesStreamEvent.Created(Response(id = "finished"))) + sseFrame(ResponsesStreamEvent.OutputItemDone(0, providerAnswer)))
                        flush()
                        successPreview.await()
                        delay(streamDelayMillis)
                        writeStringUtf8(sseFrame(ResponsesStreamEvent.Completed(Response(id = "finished", usage = TokenUsage(10, 2, 12)))))
                        flush()
                    }
                    else -> error("Unexpected HTTP attempt $attempt")
                }
            },
            onExit = { releaseStalledBody.complete(Unit); successPreview.complete(Unit) },
        ) { client, attempts, target ->
            assertEquals(RequestFinish.Finish, testResponsesProvider(client, providerResolver = { id -> ProviderExecutionTarget(id, target, ResponsesCompactionMode.RemoteV2) }).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
            assertEquals(2, attempts.get())
        }
        assertEquals(2, requests.size)
        assertTrue(requests.all { !it.store && it.previousResponseId == null && it.input.withoutRenderedPrefix() == providerUser.toResponseHistoryItems() })
        assertEquals(2, host.streams.size)
        assertTrue(host.streams.first().any { it is AgentStreamEvent.TextReplace && it.text == "discard this partial response" })
        assertTrue(host.streams.first().any { it is AgentStreamEvent.ToolCallStarted && it.callId == providerToolCall.callId })
        val retry = assertIs<StableRetry>(host.records(AgentCommitType.Retry).single())
        assertEquals(1, retry.attempt)
        assertContains(retry.message, "req-1")
        assertContains(retry.message, "stalled")
        assertEquals(emptyList(), host.records(AgentCommitType.Error, AgentCommitType.UnstableSnapshot, AgentCommitType.AssistantMessageCommentary))
        assertNull(host.activeContinuation())
        assertEquals(listOf(StableAssistantMessage(providerAnswer.content, providerAnswer.id, providerAnswer.phase)), host.records(AgentCommitType.AssistantMessageFinal))
        val meta = assertIs<LlmRequestMeta.Response>(host.records(AgentCommitType.LlmRequestMetaResponse).single())
        assertEquals(1, meta.retries)
        assertEquals(2L, meta.outputTokens)
        assertEquals("finished", meta.diagnostics?.responseId)
        assertEquals("req-2", meta.diagnostics?.requestId)
        val summary = assertNotNull(meta.diagnostics?.responses)
        assertEquals("test-provider", summary.providerId)
        assertEquals(listOf("http_sse", "http_sse"), summary.attempts.map { it.transport })
        assertNotEquals("Success", summary.attempts.first().outcome)
        val success = summary.attempts.last()
        assertEquals("Success", success.outcome)
        assertNull(success.enqueueNs)
        assertTrue(summary.durationNs >= success.startNs + success.durationNs)
        assertEquals(meta.ttftNanoseconds, assertNotNull(success.firstProgressNs) - assertNotNull(success.submitNs))
        assertTrue(assertNotNull(success.consumeTotalNs) >= assertNotNull(success.consumeMaxNs))
        assertTrue(assertNotNull(meta.ttftNanoseconds) >= firstEventDelayMillis * 1_000_000)
        assertTrue(meta.elapsedNanoseconds >= streamDelayMillis * 1_000_000)
    }

    test("quota beats a stale-continuation hint and fails without either layer retrying") {
        val host = openProviderHost()
        val previous = host.providerContinuation("usable-cursor")
        host.appendCommits(providerUser, previous)
        val sentCursor = CompletableDeferred<String?>()
        withResponsesEndpoint(respond = {
            sentCursor.complete(OpenAiJsonCodec.decodeFromString(ResponsesApiRequest.serializer(), receiveText()).previousResponseId)
            response.header("x-request-id", "req-quota")
            respondText("""{"error":{"code":"previous_response_not_found","type":"usage_limit_reached","message":"Monthly quota exhausted"}}""", ContentType.Application.Json, HttpStatusCode.TooManyRequests)
        }) { client, attempts, target ->
            val failure = assertFailsWith<IllegalStateException> { testResponsesProvider(client, providerResolver = { id -> ProviderExecutionTarget(id, target, ResponsesCompactionMode.RemoteV2) }, storeResponses = true).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource) }
            val diagnostic = assertNotNull((failure as OpenAiFailureDiagnosticCarrier).failureDiagnostic)
            assertEquals(429, diagnostic.httpStatus)
            assertEquals(OpenAiFailureReason.InsufficientQuota, diagnostic.reason)
            assertEquals("usage_limit_reached", diagnostic.errorType)
            assertEquals("Monthly quota exhausted", diagnostic.errorMessage)
            assertEquals("req-quota", diagnostic.requestId)
            assertEquals(1, attempts.get())
            assertEquals("usable-cursor", sentCursor.await())
        }
        assertEquals(emptyList(), host.records(AgentCommitType.Retry, AgentCommitType.ContinuationInvalid, AgentCommitType.CompactionReplay, AgentCommitType.Error))
        val failed = host.responseObservation()
        assertEquals("Failure", failed.outcome)
        assertEquals(429, failed.attempts.single().httpStatus)
        assertTrue(host.records(AgentCommitType.LlmRequestMetaResponse).isEmpty())
        assertEquals(previous, host.activeContinuation())
    }

    test("spend limit 429 and terminal stream failures do not retry while stream capacity errors retry") {
        run {
            val host = openProviderHost()
            host.appendCommits(providerUser)
            withResponsesEndpoint(respond = {
                respondText("""{"error":{"type":"insufficient_quota","code":"api_key_spend_limit_exceeded","message":"Spend limit reached"}}""", ContentType.Application.Json, HttpStatusCode.TooManyRequests)
            }) { client, attempts, target ->
                val failure = assertFailsWith<IllegalStateException> { testResponsesProvider(client, providerResolver = { id -> ProviderExecutionTarget(id, target, ResponsesCompactionMode.RemoteV2) }).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource) }
                assertEquals(OpenAiFailureReason.SpendLimitExceeded, assertNotNull((failure as OpenAiFailureDiagnosticCarrier).failureDiagnostic).reason)
                assertEquals(1, attempts.get())
            }
            assertEquals(emptyList(), host.records(AgentCommitType.Retry))
        }
        for ((code, expectedReason) in listOf("model_not_found" to OpenAiFailureReason.ModelNotFound, "inference_hook_denied" to OpenAiFailureReason.InferenceHookDenied)) {
            val host = openProviderHost()
            host.appendCommits(providerUser)
            var attempts = 0
            mockOpenAiClient {
                createResponse { attempts++; flowOf(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = code, message = "Denied: $code"), id = "resp_fail"))) }
            }.use { client ->
                val failure = assertFailsWith<IllegalStateException> { testResponsesProvider(client).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource) }
                assertEquals(expectedReason, assertNotNull((failure as OpenAiFailureDiagnosticCarrier).failureDiagnostic).reason)
                assertEquals(1, attempts)
            }
        }
        for (code in listOf("server_is_overloaded", "policy_capacity_unavailable", "slow_down")) {
            val host = openProviderHost()
            host.appendCommits(providerUser)
            var attempts = 0
            mockOpenAiClient {
                createResponse {
                    attempts++
                    if (attempts == 1) flowOf(ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = code, message = "Temporary: $code"), id = "resp_retry")))
                    else flowOf(ResponsesStreamEvent.Completed(Response(id = "resp_ok", output = listOf(providerAnswer))))
                }
            }.use { client -> assertEquals(RequestFinish.Finish, testResponsesProvider(client).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource)) }
            assertEquals(2, attempts)
            assertEquals(1, host.records(AgentCommitType.Retry).size)
        }
    }

    test("unclassified transient 429 uses the HTTP budget before a provider retry") {
        val host = openProviderHost()
        host.appendCommits(providerUser)
        withResponsesEndpoint(respond = { attempt ->
            if (attempt <= 2) respondText("""{"error":{"code":"vendor_throttle","message":"Slow down"}}""", ContentType.Application.Json, HttpStatusCode.TooManyRequests)
            else respondText(sseFrame(ResponsesStreamEvent.Completed(Response(id = "ok", output = listOf(providerAnswer)))), ContentType.Text.EventStream)
        }) { client, attempts, target ->
            assertEquals(RequestFinish.Finish, testResponsesProvider(client, providerResolver = { id -> ProviderExecutionTarget(id, target, ResponsesCompactionMode.RemoteV2) }).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
            assertEquals(3, attempts.get())
        }
        assertEquals(2, host.streams.size, "Two sends share the first provider attempt")
        val request = host.responseObservation()
        assertEquals("Success", request.outcome)
        assertEquals(listOf(429, 429, 200), request.attempts.map { it.httpStatus })
        assertEquals(listOf("HttpError", "HttpError", "Success"), request.attempts.map { it.outcome })
        assertTrue(request.attempts.zipWithNext().all { (a, b) -> a.startNs + a.durationNs <= b.startNs })
        assertTrue(host.records(AgentCommitType.LlmRequestMetaResponse).isEmpty())
        assertContains(assertIs<StableRetry>(host.records(AgentCommitType.Retry).single()).message, "vendor_throttle")
        assertEquals(emptyList(), host.records(AgentCommitType.Error))
    }

    test("cancelling a concurrent SSE attempt preserves observations off the main track and releases its slot") {
        suspend fun newHost() = openProviderHost().also {
            it.appendCommits(providerSettings.copy(runner = AgentRunnerSettings.Responses(
                providerConfig.copy(providerId = "concurrent-test"),
            )), providerUser)
        }
        val first = newHost()
        val second = newHost()
        val last = newHost()
        val before = first.currentFrontier()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withResponsesEndpoint(
            respond = { attempt ->
                if (attempt == 1) {
                    entered.complete(Unit)
                    release.await()
                }
                respondText(sseFrame(ResponsesStreamEvent.Completed(
                    Response(id = "ok-$attempt", output = listOf(providerAnswer)),
                )), ContentType.Text.EventStream)
            },
            onExit = { release.complete(Unit) },
        ) { client, _, target ->
            coroutineScope {
                suspend fun request(host: TestProviderHost) =
                    testResponsesProvider(client, providerResolver = { id ->
                        ProviderExecutionTarget(id, target, ResponsesCompactionMode.RemoteV2)
                    }).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource)
                val blocked = async { request(first) }
                entered.await()
                assertEquals(RequestFinish.Finish, request(second))
                blocked.cancelAndJoin()
                release.complete(Unit)
                assertEquals(RequestFinish.Finish, request(last))
            }
        }
        val cancelled = first.responseObservation()
        assertEquals("Cancelled", cancelled.outcome)
        assertEquals("Cancelled", cancelled.attempts.single().outcome)
        assertNull(cancelled.attempts.single().responseEndNs)
        assertEquals(before, first.currentFrontier())
        assertTrue(first.records(AgentCommitType.LlmRequestMetaResponse, AgentCommitType.Retry).isEmpty())
        val overlapping = second.responseObservation()
        assertNotEquals(cancelled.logicalRequestId, overlapping.logicalRequestId)
        assertEquals(2, overlapping.attempts.single().providerInFlight)
        assertEquals(1, last.responseObservation().attempts.single().providerInFlight)
    }

    test("invalid_encrypted_content on a normal turn heals an active encrypted compaction checkpoint to plaintext summary and continues") {
        val host = openProviderHost()
        host.appendCommits(
            StableUserMessage(listOf(ContentItem.InputText("early requirement"))),
            StableAssistantMessage(listOf(ContentItem.OutputText("confirmed decision")), phase = MessagePhase.FinalAnswer),
            StableContextCompaction(id = ResponseItemId("cmp_old"), encryptedContent = "undecryptable-blob"),
            host.providerContinuation("stale-cursor"),
            providerUser,
        )
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            createResponse { req ->
                requests += req
                when (requests.size) {
                    1 -> flowOf(ResponsesStreamEvent.Failed(FailedResponse(ResponseError("The encrypted content for item cmp_old could not be verified.", "invalid_encrypted_content", "invalid_request_error"))))
                    2 -> flowOf(summaryCompletion("Healed plaintext summary."))
                    else -> flowOf(ResponsesStreamEvent.OutputItemDone(0, providerAnswer), ResponsesStreamEvent.Completed(Response(id = "final-resp")))
                }
            }
        }.use { client -> assertEquals(RequestFinish.Finish, testResponsesProvider(client).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource)) }
        assertEquals(3, requests.size)
        assertTrue(requests[0].input.any { it is ResponseItem.Compaction })
        assertTrue(requests[1].input.none { it is ResponseItem.Compaction } && requests[2].input.none { it is ResponseItem.Compaction })
        assertEquals("Healed plaintext summary.", assertIs<StableSummaryCompaction>(host.records(AgentCommitType.SummaryCompaction).single()).summary)
        assertEquals(8, host.storage.getSettingsAt(host.storage.latestIndex()).windowNumber)
        assertEquals(StableContinuationInvalid("compaction_summary"), host.records(AgentCommitType.ContinuationInvalid).single())
        assertEquals(emptyList(), host.records(AgentCommitType.Error))
    }

    test("invalid_encrypted_content self-heal runs at most once per turn and does not loop") {
        val host = openProviderHost()
        host.appendCommits(StableUserMessage(listOf(ContentItem.InputText("early requirement"))), StableContextCompaction(id = ResponseItemId("cmp_old"), encryptedContent = "undecryptable-blob"), providerUser)
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            createResponse { req ->
                requests += req
                if (requests.size == 2) flowOf(summaryCompletion("Healed once."))
                else flowOf(ResponsesStreamEvent.Failed(FailedResponse(ResponseError("The encrypted content could not be verified.", "invalid_encrypted_content", "invalid_request_error"))))
            }
        }.use { client -> assertFailsWith<IllegalStateException> { testResponsesProvider(client).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource) } }
        assertEquals(3, requests.size)
        assertEquals(1, host.records(AgentCommitType.SummaryCompaction).size)
        assertEquals(emptyList(), host.records(AgentCommitType.Error))
    }

    test("invalid_encrypted_content during RemoteV2 compaction falls back to plaintext StableSummaryCompaction") {
        val host = openProviderHost()
        host.appendCommits(StableUserMessage(listOf(ContentItem.InputText("original history"))), StableContextCompaction(id = ResponseItemId("cmp_old"), encryptedContent = "undecryptable-blob"), providerUser)
        val bodies = mutableListOf<ResponsesApiRequest>()
        withResponsesEndpoint(respond = { attempt ->
            bodies += OpenAiJsonCodec.decodeFromString(ResponsesApiRequest.serializer(), receiveText())
            if (attempt == 1) {
                respondText("""{"error":{"type":"invalid_request_error","code":"invalid_encrypted_content","message":"The encrypted content could not be verified."}}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
            } else {
                respondText(sseFrame(summaryCompletion("Compaction fallback summary.")), ContentType.Text.EventStream)
            }
        }) { client, attempts, target ->
            testResponsesProvider(client, providerResolver = { id -> ProviderExecutionTarget(id, target, ResponsesCompactionMode.RemoteV2) }).compact(host, EmptyTestPrefixSource, CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
            assertEquals(2, attempts.get())
        }
        assertEquals(2, bodies.size)
        assertTrue(bodies[0].input.any { it is ResponseItem.Compaction } && bodies[1].input.none { it is ResponseItem.Compaction })
        assertEquals("Compaction fallback summary.", assertIs<StableSummaryCompaction>(host.records(AgentCommitType.SummaryCompaction).single()).summary)
        assertEquals(8, host.storage.getSettingsAt(host.storage.latestIndex()).windowNumber)
        assertEquals(StableContinuationInvalid("compaction_summary"), host.records(AgentCommitType.ContinuationInvalid).single())
        assertEquals(emptyList(), host.records(AgentCommitType.Error))
    }

    test("invalid_encrypted_content without an encrypted compaction checkpoint fails without self-healing") {
        val host = openProviderHost()
        host.appendCommits(providerUser)
        var calls = 0
        mockOpenAiClient {
            createResponse { calls += 1; flowOf(ResponsesStreamEvent.Failed(FailedResponse(ResponseError("Encrypted reasoning item could not be verified.", "invalid_encrypted_content", "invalid_request_error")))) }
        }.use { client -> assertFailsWith<IllegalStateException> { testResponsesProvider(client).requestLlm(host, ProviderTurn(), EmptyTestPrefixSource) } }
        assertEquals(1, calls)
        assertEquals(emptyList(), host.records(AgentCommitType.SummaryCompaction, AgentCommitType.Error))
    }
}

private fun sseFrame(event: ResponsesStreamEvent): String =
    "data: ${OpenAiJsonCodec.encodeToString(ResponsesStreamEvent.serializer(), event)}\n\n"

private suspend fun withResponsesEndpoint(
    respond: suspend ApplicationCall.(Int) -> Unit,
    onExit: () -> Unit = {},
    block: suspend (OpenAiClient, AtomicInteger, ProviderTarget) -> Unit,
) {
    val attempts = AtomicInteger()
    val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { routing { post("/responses") { respond(call, attempts.incrementAndGet()) } } }
    try {
        server.startSuspend()
        val port = server.engine.resolvedConnectors().single().port
        OpenAiClient(
            config = OpenAiClientConfig(
                baseUrl = "http://127.0.0.1:$port", sseSocketTimeoutMillis = 30_000, sseIdleTimeoutMillis = 1_000,
                retry = OpenAiClientRetryConfig(maxRetries = 1, baseDelayMillis = 1, maxDelayMillis = 1, randomizationMillis = 0),
            ),
        ).use { client -> withTimeout(10_000) { block(client, attempts, ProviderTarget("http://127.0.0.1:$port", "test-token")) } }
    } finally {
        onExit()
        withContext(NonCancellable) { server.stopSuspend() }
    }
}
