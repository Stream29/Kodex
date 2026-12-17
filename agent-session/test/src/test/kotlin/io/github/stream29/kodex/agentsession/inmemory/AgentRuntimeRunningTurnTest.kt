package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

val agentRuntimeRunningTurnTest by testSuite {
    test("fresh runners rotate the request turn ID and replay durable history without storing Responses") {
        coroutineScope {
            val requestInputs = mutableListOf<List<ResponseItem>>()
            testKodexAgentDependencies(mockOpenAiClient {
                createResponse { request ->
                    assertFalse(request.store)
                    assertNull(request.previousResponseId)
                    requestInputs += request.input
                    finalResponse("response-${requestInputs.size}")
                }
            }).use { dependencies ->
                val repo = InMemoryKodexSessionRepository(dependencies)
                val id = repo.createInitialized()
                val storage = checkNotNull(repo.getAgentStorage(id))
                val first = checkNotNull(repo.newRuntime(id))
                repo.enqueue(id, steer("first"))
                first.drainControls()
                val firstAt = storage.currentMainTrackFrontier()
                val firstSettings = storage.getSettingsAt(firstAt.mainTrackIndex)
                assertEquals(AgentState.Completed.Success, storage.projectState())
                assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))

                val second = checkNotNull(repo.newRuntime(id))
                assertNotEquals(first, second)
                repo.enqueue(id, steer("second"))
                second.drainControls()
                val secondAt = storage.currentMainTrackFrontier()
                assertEquals(firstAt.turnClock.value + 1, secondAt.turnClock.value)
                assertNotEquals(firstSettings.turnId, storage.getSettingsAt(secondAt.mainTrackIndex).turnId)
                val history = storage.getCommitsIn(0..secondAt.mainTrackIndex, AgentCommitType.IndexTypes).map { it.commit }
                val users = history.filterIsInstance<StableUserMessage>()
                val assistants = history.filterIsInstance<StableAssistantMessage>()
                assertEquals(listOf(userMessage("first"), userMessage("second")), users)
                assertEquals(2, assistants.size)
                val replay = users[0].toResponseHistoryItems() + assistants[0].toResponseHistoryItems() +
                    users[1].toResponseHistoryItems()
                assertEquals(2, requestInputs.size)
                assertEquals(replay, requestInputs[1].takeLast(replay.size))
                assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
            }
        }
    }

    test("the provider completes an unsupported call and continues without a resident tool owner") {
        coroutineScope {
            var requests = 0
            testKodexAgentDependencies(mockOpenAiClient {
                createResponse {
                    if (++requests == 1) flowOf(
                        ResponsesStreamEvent.OutputItemDone(0, ResponseItem.FunctionCall(
                            callId = "retired-call", name = "request_user_input", arguments = """{"questions":[]}""",
                        )),
                        ResponsesStreamEvent.Completed(Response(id = "tool", endTurn = false)),
                    ) else finalResponse("final")
                }
            }).use { dependencies ->
                val repo = InMemoryKodexSessionRepository(dependencies)
                val id = repo.createInitialized()
                repo.enqueue(id, steer("first"))
                repo.drainControls(id)
                val storage = checkNotNull(repo.getAgentStorage(id))
                val events = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.WorkTypes)
                val invalid = events.map { it.commit }.filterIsInstance<StableInvalidToolCall>().single()
                assertEquals("retired-call", invalid.callId)
                assertTrue("unsupported tool call" in invalid.message)
                assertEquals(2, requests)
                assertEquals(AgentState.Completed.Success, storage.projectState())
            }
        }
    }

    test("dependency close attempts both services and suppresses the secondary failure") {
        val order = mutableListOf<String>()
        val catalogFailure = IllegalStateException("catalog close")
        val clientFailure = IllegalStateException("client close")
        testKodexAgentDependencies().use { base ->
            val dependencies = KodexAgentDependencies(
                providerResolver = base.providerResolver,
                client = object : OpenAiClient by base.client {
                    override fun close() { order += "client"; throw clientFailure }
                },
                modelCatalog = object : OpenAiModelCatalogStore by base.modelCatalog {
                    override fun close() { order += "catalog"; throw catalogFailure }
                },
                contextSettings = base.contextSettings,
            )
            val failure = assertFailsWith<IllegalStateException> { dependencies.close() }
            assertSame(catalogFailure, failure)
            assertEquals(listOf("catalog", "client"), order)
            assertEquals(listOf(clientFailure), failure.suppressedExceptions)
        }
    }

    test("manual compaction holds one lease and writes a grouped checkpoint without consuming queued input") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val metadata = mutableListOf<String>()
            testKodexAgentDependencies(mockOpenAiClient {
                createRemoteCompactionV2Response { request ->
                    metadata += checkNotNull(request.clientMetadata).turnMetadata
                    entered.complete(Unit)
                    finish.await()
                    compactedResponse()
                }
            }).use { dependencies ->
                val repo = InMemoryKodexSessionRepository(dependencies)
                val id = repo.createInitialized()
                val storage = checkNotNull(repo.storageOrNull(id))
                val input = userMessage("Compact this.")
                val originalIndex = storage.append(input)
                val before = storage.getSettingsAt(originalIndex)
                val turn = async { repo.manualCompact(id) }
                try {
                    entered.await()
                    val active = assertIs<TurnState.Active>(repo.turnStore.getTurnState(id))
                    assertEquals(TurnPhase.Compacting, active.phase)
                    assertFailsWith<TurnAlreadyActiveException> { repo.drainControls(id) }
                    assertEquals(active, repo.turnStore.getTurnState(id))
                    finish.complete(Unit)
                    val index = turn.await()
                    assertEquals(index, storage.latestIndex())
                    val group = storage.getCommitExact(index)
                    assertEquals(group.indices.toList(), group.map { it.ordinal })
                    val checkpoint = group.map { it.commit }.filterIsInstance<StableContextCompaction>().single()
                    assertEquals("compacted", checkpoint.encryptedContent)
                    assertEquals(listOf(input), checkpoint.retainedItems)
                    val after = storage.getSettingsAt(index)
                    assertEquals(before.turnId, after.turnId)
                    assertEquals(before.windowNumber + 1, after.windowNumber)
                    assertTrue(metadata.single().contains("\"trigger\":\"manual\""))
                    assertTrue(metadata.single().contains("\"reason\":\"user_requested\""))
                    assertTrue(metadata.single().contains("\"phase\":\"standalone_turn\""))
                    assertTrue(repo.turnStore.listControlsWithVersion(id).commands.isEmpty())
                    assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
                } finally {
                    finish.complete(Unit)
                    turn.cancelAndJoin()
                }
            }
        }
    }

    test("failed compaction releases the lease without a checkpoint and can be retried") {
        coroutineScope {
            val failure = IllegalStateException("test compaction failure")
            var calls = 0
            testKodexAgentDependencies(mockOpenAiClient {
                createRemoteCompactionV2Response {
                    if (++calls == 1) throw failure
                    compactedResponse()
                }
            }).use { dependencies ->
                val repo = InMemoryKodexSessionRepository(dependencies)
                val id = repo.createInitialized()
                val storage = checkNotNull(repo.storageOrNull(id))
                val before = storage.append(userMessage())
                val actual = async(start = CoroutineStart.UNDISPATCHED) {
                    repo.turnStore.subscribeTurnErrors().first { it.agentId == id }
                }
                repo.manualCompact(id)
                assertTrue(actual.await().error.message.contains("test compaction failure"))
                assertEquals(before, storage.latestIndex())
                assertEquals(AgentState.UserMessage, storage.projectState())
                assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
                assertTrue(repo.manualCompact(id) > before)
                assertEquals(2, calls)
            }
        }
    }

    for (preTurn in listOf(true, false)) {
        val phase = if (preTurn) "pre_turn" else "mid_turn"
        test("automatic $phase compaction stays inside the owning turn") {
            coroutineScope {
                val activeAtCompaction = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val metadata = mutableListOf<String>()
                // Leave room for the full first request; only reported usage should trigger compaction.
                val settings = fixtureSettings().copy(autoCompactionTokenLimit = 50_000)
                val usage = TokenUsage(60_000, 10, 60_010)
                var requests = 0
                testKodexAgentDependencies(mockOpenAiClient {
                    createRemoteCompactionV2Response { request ->
                        metadata += checkNotNull(request.clientMetadata).turnMetadata
                        activeAtCompaction.complete(Unit)
                        finish.await()
                        compactedResponse()
                    }
                    createResponse {
                        if (++requests == 1 && !preTurn) flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
                                role = MessageRole.Assistant,
                                phase = MessagePhase.Commentary,
                                content = listOf(ContentItem.OutputText("working")),
                            )),
                            ResponsesStreamEvent.Completed(Response(
                                id = "commentary", endTurn = false, usage = usage,
                            )),
                        ) else finalResponse("final")
                    }
                }).use { dependencies ->
                    val repo = InMemoryKodexSessionRepository(dependencies)
                    val id = repo.createInitialized(settings)
                    val storage = checkNotNull(repo.storageOrNull(id))
                    if (preTurn) {
                        storage.append(LlmRequestMeta.Usage(totalTokens = usage.totalTokens))
                    }
                    repo.enqueue(id, steer("continue"))
                    val turn = async { repo.drainControls(id) }
                    try {
                        activeAtCompaction.await()
                        assertEquals(if (preTurn) 0 else 1, requests)
                        val active = assertIs<TurnState.Active>(repo.turnStore.getTurnState(id))
                        assertEquals(storage.currentMainTrackFrontier().turnClock, active.turnClock)
                        assertFailsWith<TurnAlreadyActiveException> { repo.drainControls(id) }
                        finish.complete(Unit)
                        turn.await()
                        assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
                        assertEquals(AgentState.Completed.Success, storage.projectState())
                        assertTrue(metadata.single().contains("\"trigger\":\"auto\""))
                        assertTrue(metadata.single().contains("\"reason\":\"context_limit\""))
                        assertTrue(metadata.single().contains("\"phase\":\"$phase\""))
                        assertEquals(if (preTurn) 1 else 2, requests)
                    } finally {
                        finish.complete(Unit)
                        turn.cancelAndJoin()
                    }
                }
            }
        }
    }

    test("known control rejection is live only and still releases the lease") {
        coroutineScope {
            testKodexAgentDependencies().use { dependencies ->
                val repo = InMemoryKodexSessionRepository(dependencies)
                val id = repo.createInitialized()
                val storage = checkNotNull(repo.getAgentStorage(id))
                val before = storage.currentHead()
                val receipt = async(start = CoroutineStart.UNDISPATCHED) {
                    repo.turnStore.subscribeTurnErrors().first { it.agentId == id }.error
                }
                val command = TurnControl.Compact("compact-empty", before.revertClock)
                repo.enqueue(id, command)
                repo.drainControls(id)
                val error = receipt.await()
                assertEquals(command.commandId, error.commandId)
                assertEquals("PRECONDITION_FAILED", error.code)
                assertEquals(before, storage.currentHead())
                assertEquals(AgentState.Empty, storage.projectState())
                assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
                assertTrue(repo.turnStore.listControlsWithVersion(id).commands.isEmpty())
                assertNull(withTimeoutOrNull(25) { repo.turnStore.subscribeTurnErrors().first { it.agentId == id } })
            }
        }
    }

    test("Stop cancels the current lease but keeps it held until cleanup and preserves unclaimed input") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val cleaning = CompletableDeferred<Unit>()
            val finishCleanup = CompletableDeferred<Unit>()
            testKodexAgentDependencies(mockOpenAiClient {
                createResponse {
                    flow {
                        try {
                            entered.complete(Unit)
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                cleaning.complete(Unit)
                                finishCleanup.await()
                            }
                        }
                    }
                }
            }).use { dependencies ->
                val repo = InMemoryKodexSessionRepository(dependencies)
                val id = repo.createInitialized()
                val storage = checkNotNull(repo.getAgentStorage(id))
                repo.enqueue(id, steer("claimed"))
                val turn = async { repo.drainControls(id) }
                try {
                    entered.await()
                    val active = assertIs<TurnState.Active>(repo.turnStore.getTurnState(id))
                    assertIs<TurnPhase.RequestLlm>(active.phase)
                    assertFailsWith<TurnAlreadyActiveException> { repo.drainControls(id) }
                    val queued = steer("unclaimed")
                    repo.enqueue(id, queued)
                    val before = repo.turnStore.listControlsWithVersion(id)
                    assertEquals(StopResult.Requested, repo.stop(id, active.leaseId))
                    cleaning.await()
                    assertFalse(turn.isCompleted)
                    assertEquals(active.copy(phase = TurnPhase.Cancelling), repo.turnStore.getTurnState(id))
                    assertFailsWith<TurnAlreadyActiveException> { repo.drainControls(id) }
                    finishCleanup.complete(Unit)
                    assertFailsWith<CancellationException> { turn.await() }
                    assertEquals(before, repo.turnStore.listControlsWithVersion(id))
                    assertEquals(listOf(queued), before.commands)
                    assertTrue(assertIs<AgentState.Completed.Failure>(storage.projectState()).cancelled)
                    assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
                } finally {
                    finishCleanup.complete(Unit)
                    turn.cancelAndJoin()
                }
            }
        }
    }

    test("AskUser advances only the parallel track and a queued revert prunes the old generation") {
        coroutineScope {
            testKodexAgentDependencies().use { dependencies ->
                val repo = InMemoryKodexSessionRepository(dependencies)
                val id = repo.createInitialized()
                val storage = checkNotNull(repo.getAgentStorage(id))
                val head = storage.currentHead()
                val frontier = storage.currentMainTrackFrontier()
                // Revert must reach the head of the FIFO before the stale inputs.
                repo.enqueue(id, TurnControl.Revert("revert", head.revertClock, untilExclusive = 1))
                val queued = steer("stale", head.revertClock)
                assertEquals(ControlAdmission.Accepted, repo.enqueue(id, queued))
                assertEquals(head, storage.currentHead())

                val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "q1", header = "Confirm", question = "Proceed?")))
                val ask = repo.create(id, questions, AskUserDeliveryMode.SteerTurn)
                val response = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
                val answered = repo.answer(id, ask.askId, response)
                assertEquals(response, answered.answer?.response)
                assertEquals(head.headIndex + 2, storage.latestIndex())
                assertEquals(frontier, storage.currentMainTrackFrontier())
                assertEquals(listOf(answered), storage.getAskUsersAt(storage.latestIndex()))
                val controls = repo.turnStore.listControlsWithVersion(id).commands
                assertEquals(queued, controls[1])
                assertEquals(listOf(StableAskUserEvent(ask.askId, questions, response)), assertIs<TurnControl.Steer>(controls[2]).events)

                repo.drainControls(id)
                assertTrue(repo.turnStore.listControlsWithVersion(id).commands.isEmpty())
                assertEquals(head.headIndex, storage.latestIndex())
                assertEquals(head.revertClock.value + 1, storage.currentHead().revertClock.value)
                assertTrue(storage.getAskUsersAt(storage.latestIndex()).isEmpty())
            }
        }
    }

    test("synchronous AskUser answers publish a head without queueing a Steer") {
        coroutineScope {
            testKodexAgentDependencies().use { dependencies ->
                val repo = InMemoryKodexSessionRepository(dependencies)
                val id = repo.createInitialized()
                val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "q1", header = "Test", question = "Proceed?")))
                val ask = repo.create(id, questions, AskUserDeliveryMode.SynchronousCli)
                val storage = checkNotNull(repo.getAgentStorage(id))
                val before = storage.currentHead()
                val answer = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
                assertEquals(answer, repo.answer(id, ask.askId, answer).answer?.response)
                assertEquals(before.headIndex + 1, storage.currentHead().headIndex)
                assertEquals(storage.currentHead(), repo.turnStore.subscribeHead(id).first())
                assertTrue(repo.turnStore.listControlsWithVersion(id).commands.isEmpty())
            }
        }
    }

    test("a recovered ordinary tool is not replayed; Resume can pass a blocked Steer") {
        coroutineScope {
            var requests = 0
            testKodexAgentDependencies(mockOpenAiClient {
                createResponse { requests++; finalResponse("final") }
            }).use { dependencies ->
                val repo = InMemoryKodexSessionRepository(dependencies)
                val id = repo.createInitialized()
                val storage = checkNotNull(repo.storageOrNull(id))
                val pending = PendingSpawnTerminal(
                    callId = "crash-leftover",
                    arguments = SpawnTerminalArguments(cmd = "unused fixture command", name = "Previous tool", timeout = 1L),
                )
                storage.append(userMessage("before-crash"), UnstableSnapshot(listOf(pending)))
                val steer = steer("after-crash")
                repo.enqueue(id, steer)
                repo.enqueue(id, TurnControl.Resume("recover"))
                repo.drainControls(id)

                assertEquals(1, requests)
                assertTrue(repo.turnStore.listControlsWithVersion(id).commands.isEmpty())
                assertEquals(AgentState.Completed.Success, storage.projectState())
                val history = storage.getCommitsIn(0..storage.latestIndex()).map { it.commit }
                val recovered = history.filterIsInstance<StableSpawnTerminal>().single { it.callId == pending.callId }
                assertIs<StableSpawnTerminalResult.Failure>(recovered.result)
                assertTrue(userMessage("after-crash") in history)
                assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
            }
        }
    }
}

private fun steer(id: String, epoch: RevertClock? = null) = TurnControl.Steer(id, epoch, listOf(userMessage(id)))

private suspend fun InMemoryKodexSessionRepository.manualCompact(agentId: AgentId): Int {
    val storage = checkNotNull(storageOrNull(agentId))
    enqueue(agentId, TurnControl.Compact(kotlin.uuid.Uuid.random().toString(), storage.currentHead().revertClock))
    drainControls(agentId)
    return storage.latestIndex()
}

private fun compactedResponse() = RemoteCompactionV2Response(
    compactionOutput = ResponseItem.Compaction(encryptedContent = "compacted"),
    completedResponse = null,
)

private fun finalResponse(id: String) = flowOf(
    ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
        role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("done")),
    )),
    ResponsesStreamEvent.Completed(Response(id = id, endTurn = true)),
)
