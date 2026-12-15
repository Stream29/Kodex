@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.test

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.httpStatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentStatePosition
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.models.streamingCursor
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val inMemoryBackendServicesFixtureTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("stateless BackendServices wires 5 streams, 202 dedup/conflict, live streaming deltas, and TurnCompleted notifications") {
        withTimeout(30.seconds) {
            val home = Path(SystemTemporaryDirectory, "kodex-t18c-backend-${Random.nextLong()}")
            val streamStarted = CompletableDeferred<Unit>()
            val releaseStream = CompletableDeferred<Unit>()
            try {
                Fs.createDirectories(home)
                val resolvedHome = Fs.resolve(home)
                val client = fixtureModelClient {
                    emit(
                        ResponsesStreamEvent.OutputItemAdded(
                            0,
                            ResponseItem.Message(ResponseItemId("msg-1"), MessageRole.Assistant, emptyList()),
                        ),
                    )
                    emit(ResponsesStreamEvent.OutputTextDelta("msg-1", 0, 0, "hello "))
                    streamStarted.complete(Unit)
                    releaseStream.await()
                    emit(ResponsesStreamEvent.OutputTextDelta("msg-1", 0, 0, "world"))
                    emit(
                        ResponsesStreamEvent.OutputItemDone(
                            0,
                            ResponseItem.Message(
                                ResponseItemId("msg-1"),
                                MessageRole.Assistant,
                                listOf(ContentItem.OutputText("hello world")),
                            ),
                        ),
                    )
                    emit(ResponsesStreamEvent.Completed(Response(id = "resp-1", endTurn = true)))
                }
                withInMemoryBackendServices(
                    home = resolvedHome,
                    codexHome = Path(resolvedHome, "codex"),
                    agentsHome = Path(resolvedHome, "agents"),
                    defaults = defaultBackendSettings().let {
                        it.copy(
                            sessionTitle = SessionTitleSettings(),
                            newSession = it.newSession.copy(
                                providerConfig = (it.newSession.providerConfig as AgentProviderSelection.Responses)
                                    .copy(model = OpenAiModelId("test-model")),
                            ),
                        )
                    },
                    createClient = { client },
                ) { backend ->
                    // Stateless: zero resident sessions.
                    assertTrue(backend.sessionRepository.openSessions.value.isEmpty())
                    val httpClient = businessHttpClient("9.8.7", inMemoryBackendBusinessTransport(backend))
                    val global = httpGlobalBusiness(httpClient, httpOAuthAttemptBusiness(httpClient))
                    val agent = httpAgentBusiness(httpClient, httpAgentPreview(httpClient))
                    val stateless = httpStatelessAgentBusiness(httpClient)

                    val spawned = assertIs<SessionSpawnResult.Created>(
                        global.spawnSession(SessionSpawnRequest(cwd = AgentCwd(TestDaemonId, resolvedHome.toString()))),
                    )
                    val agentId = spawned.rootAgentId
                    assertEquals(AgentCwd(TestDaemonId, resolvedHome.toString()), agent.getWorkspace(agentId))
                    val notifications = mutableListOf<Notification>()
                    val notifJob = launch(start = CoroutineStart.UNDISPATCHED) {
                        backend.notifications.collect { notifications += it }
                    }
                    try {
                        val initialHead = stateless.getHead(agentId)
                        val submitReq = TurnControlRequests.Submit(
                            commandId = "cmd-submit-1",
                            content = listOf(ContentItem.InputText("greet")),
                            targetEpoch = initialHead.revertClock,
                        )
                        assertEquals("cmd-submit-1", stateless.submit(agentId, submitReq).commandId)
                        // Idempotent duplicate with identical payload returns 202 Accepted.
                        assertEquals("cmd-submit-1", stateless.submit(agentId, submitReq).commandId)
                        // Conflicting payload with same commandId is rejected with CONTROL_PAYLOAD_CONFLICT.
                        val conflict = assertFailsWith<BusinessCallException> {
                            stateless.submit(
                                agentId,
                                submitReq.copy(content = listOf(ContentItem.InputText("different"))),
                            )
                        }
                        assertEquals(BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, conflict.reportedError?.code)

                        streamStarted.await()
                        val activeTurn = stateless.observeTurnState(agentId)
                            .first { (it as? TurnState.Active)?.phase is TurnPhase.RequestLlm && ((it.phase as TurnPhase.RequestLlm).stream != null) }
                            as TurnState.Active
                        val stream = checkNotNull((activeTurn.phase as TurnPhase.RequestLlm).stream)

                        val deltas = mutableListOf<StreamingDelta>()
                        val streamJob = launch {
                            runCatching {
                                stateless.observeStreamingContent(agentId, stream.streamingCursor(0uL)).collect { frame ->
                                    if (frame is StreamingContentFrame.Delta) deltas += frame.delta
                                }
                            }
                        }
                        try {
                            // Wait for the first delta to arrive via the HTTP SSE single-stream, then release completion.
                            while (deltas.none { it is StreamingDelta.MessageDelta && it.text.contains("hello ") }) {
                                kotlinx.coroutines.delay(10)
                            }
                            val message = backend.agent.appendMessageCommit(agentId, "While streaming")
                            val turnStore = backend.sessionRepository.turnStore
                            val noteHead = turnStore.subscribeHead(agentId).first { it.headIndex >= message.index }
                            assertEquals(message.index, noteHead.headIndex)
                            assertEquals(activeTurn, turnStore.getTurnState(agentId))
                            assertEquals(StableMessageCommit("While streaming"), agent.getFirstCommitsIn(
                                agentId, noteHead.revertClock.value, message.index, message.index,
                                AgentCommitType.MessageCommitTypes,
                            ).single().commit)
                            releaseStream.complete(Unit)
                            val finalHead = stateless.observeHead(agentId).first { head ->
                                stateless.getStateAt(AgentStatePosition(agentId, head.revertClock, head.headIndex)) ==
                                    AgentStateSnapshot.AssistantFinal
                            }
                            stateless.observeTurnState(agentId).first { it == TurnState.NotActive }

                            val commits = agent.getFirstCommitsIn(
                                agentId, finalHead.revertClock.value, 0, finalHead.headIndex,
                                setOf(AgentCommitType.UserMessage, AgentCommitType.AssistantMessageFinal),
                            )
                            assertEquals(2, commits.size)
                            assertIs<StableUserMessage>(commits[0].commit)
                            assertIs<StableAssistantMessage>(commits[1].commit)
                            assertTrue(commits[0].index < message.index && message.index < commits[1].index)
                            assertTrue(deltas.any { it is StreamingDelta.MessageDelta && it.text.contains("world") })

                            // T16e TurnCompleted notification emitted on backend.notifications.
                            while (notifications.none { it is Notification.Stop.AssistantMessage && it.agentId == agentId }) {
                                kotlinx.coroutines.delay(10)
                            }
                            assertTrue(backend.sessionRepository.openSessions.value.isEmpty())
                        } finally {
                            streamJob.cancelAndJoin()
                        }
                    } finally {
                        notifJob.cancelAndJoin()
                    }
                }
            } finally {
                deleteTestDirectory(home)
            }
        }
    }

    test("parallel AskUser, subagent lifecycle, fork, and schedule runner execute end-to-end") {
        withTimeout(30.seconds) {
            val home = Path(SystemTemporaryDirectory, "kodex-t18c-lifecycle-${Random.nextLong()}")
            try {
                Fs.createDirectories(home)
                val resolvedHome = Fs.resolve(home)
                val client = fixtureModelClient { testAnswer() }
                withInMemoryBackendServices(
                    home = resolvedHome,
                    codexHome = Path(resolvedHome, "codex"),
                    agentsHome = Path(resolvedHome, "agents"),
                    defaults = defaultBackendSettings().let {
                        it.copy(
                            sessionTitle = SessionTitleSettings(),
                            newSession = it.newSession.copy(
                                providerConfig = (it.newSession.providerConfig as AgentProviderSelection.Responses)
                                    .copy(model = OpenAiModelId("test-model")),
                            ),
                        )
                    },
                    createClient = { client },
                ) { backend ->
                    val httpClient = businessHttpClient("9.8.7", inMemoryBackendBusinessTransport(backend))
                    val global = httpGlobalBusiness(httpClient, httpOAuthAttemptBusiness(httpClient))
                    val stateless = httpStatelessAgentBusiness(httpClient)

                    val rootId = (global.spawnSession(
                        SessionSpawnRequest(cwd = AgentCwd(TestDaemonId, resolvedHome.toString())),
                    ) as SessionSpawnResult.Created).rootAgentId

                    // 1. Parallel AskUser (SynchronousCli) persists answer and publishes Notification.AskUserCreated.
                    val notifications = mutableListOf<Notification>()
                    val notifJob = launch(start = CoroutineStart.UNDISPATCHED) {
                        backend.notifications.collect { notifications += it }
                    }
                    try {
                        val (ask, askEpoch) = backend.agent.createAskUserWithRevertClock(
                            rootId,
                            BusinessRequests.CreateAsk(
                                arguments = RequestUserInputArgs(
                                    listOf(RequestUserInputQuestion("q1", "Question", "Pick one")),
                                ),
                                deliveryMode = AskUserDeliveryMode.SynchronousCli,
                            ),
                        )
                        val response = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
                        val answered = stateless.submitAskUserAnswer(
                            rootId,
                            ask.askId,
                            BusinessRequests.SubmitAnswer(askEpoch, response),
                        )
                        assertEquals(ask.askId, answered.askId)
                        assertEquals(askEpoch, answered.answer?.resolvedEpoch)
                        assertEquals(response, backend.agent.readAskUserAtEpoch(rootId, ask.askId, askEpoch)?.answer?.response)
                        assertTrue(notifications.any { it is Notification.AskUserCreated && it.entry.askId == ask.askId })

                        // 2. Subagent spawn + catalog + completion notifies parent.
                        val childSpawn = assertIs<SubagentSpawnResult.Created>(
                            backend.agent.spawnSubagent(
                                SubagentSpawnRequest(
                                    source = SessionSpawnSource(rootId, "fixture-invocation"),
                                    name = "Worker",
                                    message = "do child work",
                                ),
                            ),
                        )
                        val childId = childSpawn.agentId
                        stateless.observeHead(childId).first { head ->
                            stateless.getStateAt(AgentStatePosition(childId, head.revertClock, head.headIndex)) ==
                                AgentStateSnapshot.AssistantFinal
                        }
                        val storage = assertIs<MutableKodexAgentStorage>(backend.sessionRepository.getAgentStorage(childId))
                        // An open AskUser pauses subagent incomplete auto-resume so the child parks cleanly before completion.
                        val parkedAsk = backend.agent.createAskUser(
                            childId,
                            BusinessRequests.CreateAsk(RequestUserInputArgs(listOf(RequestUserInputQuestion("parked", "Question", "Proceed?")))),
                        )
                        stateless.observeTurnState(childId).first { it == TurnState.NotActive }
                        val subagents = global.listSubagents(rootId)
                        assertEquals(listOf(childId), subagents.children.map { it.agentId })
                        assertEquals(SessionLifecycle.Active, subagents.selectedSessionLifecycle)
                        assertNull(global.listSubagents(childId).selectedSessionLifecycle)

                        assertEquals(
                            BusinessErrorCode.INVALID_REQUEST,
                            assertFailsWith<BusinessCallException> {
                                stateless.completeAgent(rootId, BusinessRequests.CompleteAgent())
                            }.reportedError?.code,
                        )
                        assertEquals(
                            BusinessErrorCode.INVALID_REQUEST,
                            assertFailsWith<BusinessCallException> {
                                stateless.reopenAgent(rootId)
                            }.reportedError?.code,
                        )

                        val leaseId = "fixture-park-lease"
                        val (_, frontier) = storage.beginTurn(leaseId)
                        val parkedIndex = storage.commitIfAt(
                            frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                            listOf(UnstableSnapshot(listOf(PendingAwait("parked", arguments = AwaitEventArguments("Wait for deadline", 60),
                                timeoutAt = kotlin.time.Clock.System.now() + 60.seconds)))),
                            expectedLeaseId = leaseId,
                        )
                        storage.stopTurn(frontier.turnClock, leaseId)
                        stateless.completeAgent(childId, BusinessRequests.CompleteAgent())
                        assertTrue(checkNotNull(backend.sessionRepository.getAgentRecord(childId)).completed)
                        val storedAsk = storage.getAskUsersAt(Int.MAX_VALUE).single()
                        assertEquals(parkedAsk.askId, storedAsk.askId)
                        assertTrue(storedAsk.isPending)
                        assertNull(storedAsk.cancelled)
                        assertEquals(1, storage.getUnstableAtOrNull(storage.latestIndex())?.size)
                        assertEquals(parkedIndex, storage.currentHead().headIndex)
                        assertEquals(TurnState.NotActive, stateless.observeTurnState(childId).first())

                        // 3. Fork creates an independent root session.
                        stateless.observeTurnState(rootId).first { it == TurnState.NotActive }
                        val forkedId = backend.global.forkAgent(rootId)
                        assertTrue(global.isRootAgent(forkedId))

                        // 3b. Archive / unarchive routes and scheduled archive rejection over HTTP.
                        val archiveReceipt = global.archiveSession(forkedId)
                        assertTrue(archiveReceipt.changed)
                        assertTrue(archiveReceipt.lifecycle.isArchived)
                        val scheduledFuture = backend.global.createSchedule(
                            forkedId,
                            ScheduleTriggerSpec.DelaySeconds(3_600),
                            "future scheduled check",
                        )
                        val rejectedArchive = assertFailsWith<BusinessCallException> {
                            global.archiveSession(forkedId)
                        }
                        assertEquals(BusinessErrorCode.SESSION_HAS_SCHEDULES, rejectedArchive.reportedError?.code)
                        assertTrue(global.deleteSchedule(scheduledFuture.scheduleId))
                        val unarchiveNoop = global.unarchiveSession(forkedId)
                        assertEquals(false, unarchiveNoop.changed)

                        // 4. Schedule runner fires a due schedule onto the forked root agent.
                        val headBeforeSchedule = stateless.getHead(forkedId)
                        backend.global.createSchedule(
                            forkedId,
                            ScheduleTriggerSpec.At(kotlin.time.Clock.System.now()),
                            "run scheduled check",
                        )
                        stateless.observeHead(forkedId).first { it.headIndex > headBeforeSchedule.headIndex }
                        stateless.observeTurnState(forkedId).first { it == TurnState.NotActive }
                        assertNotNull(backend.sessionRepository.getAgentRecord(forkedId))
                    } finally {
                        notifJob.cancelAndJoin()
                    }
                }
            } finally {
                deleteTestDirectory(home)
            }
        }
    }
}

private fun fixtureModelClient(
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit,
) = mockOpenAiClient {
    fetchModelCatalog {
        OpenAiModelCatalogFetchResult.Success(
            ModelsResponse(
                listOf(
                    ModelInfo(
                        OpenAiModelId("test-model"),
                        "Test Model",
                        contextWindow = 100_000,
                        maxContextWindow = 100_000,
                    ),
                ),
            ),
        )
    }
    createResponse { flow { response() } }
}
