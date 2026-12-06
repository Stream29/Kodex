package io.github.stream29.kodex.agenteventbus

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.AcpAwaitRegistrar
import io.github.stream29.kodex.agentruntime.contract.AcpAwaitRegistrarContext
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserver
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserverContext
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpSessionStoppedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.ext.answerAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTools
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTrigger
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val agentEventBusWakeupTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("Agent stop releases the parked turn and cancels the other lifecycle observations") {
        coroutineScope {
            val targetId = AgentId(42)
            val ref = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAQ")
            val currentTarget = MutableStateFlow(AwaitLifecycleObserver.Agent(running = true, cacheNonce = 7))
            val currentTerminal = MutableStateFlow(
                AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Running),
            )
            val observer = object : AwaitLifecycleObserver {
                override suspend fun agent(id: AgentId): AwaitLifecycleObserver.Agent? =
                    currentTarget.value.takeIf { id == targetId }
                override suspend fun terminal(id: EnvironmentTerminalRef): AwaitLifecycleObserver.Terminal? =
                    currentTerminal.value.takeIf { id == ref }
                override fun observeAgent(id: AgentId) = currentTarget.also { assertEquals(targetId, id) }
                override fun observeTerminal(id: EnvironmentTerminalRef) = currentTerminal.also { assertEquals(ref, id) }
            }
            val scope = CoroutineScope(coroutineContext + SupervisorJob() + AwaitLifecycleObserverContext(observer))
            val repository = scope.InMemoryKodexSessionRepository(
                testKodexAgentDependencies(awaitOnce(
                    """
                    {"name":"Wait for a worker","events":[
                      {"type":"agent_stopped","agent_id":42,"expected_cache_nonce":7},
                      {"type":"terminal_exited","terminal_id":"${ref.value}"},
                      {"type":"timeout","duration_ms":60000}
                    ]}
                    """.trimIndent(),
                )),
            )
            try {
                val bus = AgentEventBus(repository)
                val id = repository.create()
                val session = repository.open(id).also { it.initialize() }
                bus.submitUserMessage(session, listOf(ContentItem.InputText("Wait for either worker.")))
                withTimeout(5.seconds) {
                    session.runtime.runningTurn.value?.join()
                    currentTarget.subscriptionCount.first { it > 0 }
                    currentTerminal.subscriptionCount.first { it > 0 }
                }
                assertNull(session.runtime.runningTurn.value)
                assertNull(repository.turnStore.getTurnState(id))
                assertIs<KodexAgentStateValue.ToolPending>(session.runtime.state.value)
                assertFalse(AwaitLifecycleObserver.Agent(running = false, cacheNonce = 7).hasStopped(7))
                currentTarget.value = AwaitLifecycleObserver.Agent(running = false, cacheNonce = 8)
                withTimeout(5.seconds) {
                    session.runtime.state.first { it == KodexAgentStateValue.AssistantMessage }
                    session.runtime.runningTurn.first { it == null }
                    currentTerminal.subscriptionCount.first { it == 0 }
                }
                assertEquals(
                    listOf(AwaitEventTrigger.AgentStopped(targetId.value, 8)),
                    session.awaitResult().value.triggered,
                )
            } finally {
                scope.cancelAndJoin()
            }
        }
    }

    test("An explicit ACP turn mismatch satisfies the wait without registering the newer turn") {
        coroutineScope {
            val registrar = object : AcpAwaitRegistrar {
                override suspend fun state(sessionId: Int): AcpAwaitRegistrar.State {
                    assertEquals(5, sessionId)
                    return AcpAwaitRegistrar.State.Running("replacement-turn")
                }

                override suspend fun registerOrCheckReady(sessionId: Int, turnId: String, agentId: AgentId): Boolean =
                    error("A wait for the previous turn must not register the replacement.")
            }
            val scope = CoroutineScope(coroutineContext + SupervisorJob() + AcpAwaitRegistrarContext(registrar))
            val repository = scope.InMemoryKodexSessionRepository(
                testKodexAgentDependencies(awaitOnce(
                    """{"name":"Wait for the original turn","events":[{"type":"acp_session_stopped","acp_session_id":5,"expected_turn_id":"original-turn"}]}""",
                )),
            )
            try {
                val bus = AgentEventBus(repository)
                val session = repository.open(repository.create()).also { it.initialize() }
                bus.submitUserMessage(session, listOf(ContentItem.InputText("Wait.")))
                withTimeout(5.seconds) {
                    session.runtime.runningTurn.value?.join()
                    session.runtime.state.first { it == KodexAgentStateValue.AssistantMessage }
                    session.runtime.runningTurn.first { it == null }
                }
                assertEquals(
                    listOf(AwaitEventTrigger.AcpSessionStopped(5, "original-turn")),
                    session.awaitResult().value.triggered,
                )
            } finally {
                scope.cancelAndJoin()
            }
        }
    }

    test("local mode persists user, ask, schedule and child events synchronously with exact ask errors and zero inbox queues") {
        runTest {
            val repository = InMemoryKodexSessionRepository(
                testKodexAgentDependencies(mockOpenAiClient { createResponse { assistantResponse() } }),
                timeSource = testScheduler.timeSource,
            )
            try {
                val bus = AgentEventBus(repository)
                val agentId = repository.create()
                val session = repository.open(agentId).also { it.initialize() }
                val entry = session.runtime.createAskUser(
                    RequestUserInputArgs(
                        listOf(RequestUserInputQuestion(id = "which", header = "Choice", question = "Which one?")),
                    ),
                )
                val response = RequestUserInputResponse(mapOf("which" to RequestUserInputAnswer(listOf("one"))))
                val content = listOf(ContentItem.InputText("queued"), ContentItem.InputImage("https://example.invalid/image"))
                val directContent = listOf(ContentItem.InputText("captured session"))
                val creation = StableSubagentCreatedEvent(childAgentId = AgentId(91))

                bus.submitUserMessage(AgentId(9999), emptyList())
                bus.submitUserMessage(session, directContent)
                session.runtime.runningTurn.value?.join()
                bus.recordSubagentCreation(session, creation)
                bus.submitUserMessage(agentId, content)
                session.runtime.runningTurn.value?.join()
                assertFailsWith<AskUserEntryNotFound> { bus.submitAskUserAnswer(agentId, AskId(99), response) }
                bus.submitAskUserAnswer(agentId, entry.askId, response)
                assertEquals(response, session.storage.getAskUsersAt(session.storage.latestIndex()).single().answer?.response)
                session.runtime.runningTurn.value?.join()
                assertFailsWith<AskUserAlreadyAnswered> { bus.submitAskUserAnswer(agentId, entry.askId, response) }
                bus.submitScheduleTrigger(agentId, Long.MAX_VALUE, "nightly")
                session.runtime.runningTurn.value?.join()
                bus.submitSubagentCompletion(agentId, creation.childAgentId)
                session.runtime.runningTurn.value?.join()

                val history = session.storage.getCommitsIn(
                    0..session.storage.latestIndex(),
                    AgentCommitType.IndexTypes + AgentCommitType.WorkTypes,
                ).map { it.commit }
                assertEquals(listOf(StableUserMessage(directContent), StableUserMessage(content)), history.filterIsInstance<StableUserMessage>())
                assertEquals(1, history.filterIsInstance<StableAskUserEvent>().size)
                assertEquals(listOf(StableScheduleEvent(Long.MAX_VALUE, "nightly")), history.filterIsInstance<StableScheduleEvent>())
                assertEquals(listOf(creation), history.filterIsInstance<StableSubagentCreatedEvent>())
                assertEquals(listOf(StableSubagentCompletedEvent(creation.childAgentId)), history.filterIsInstance<StableSubagentCompletedEvent>())
            } finally {
                repository.cancelAndJoin()
            }
        }
    }

    test("an ACP stop reopens a parked local Agent, completes its await and persists the steer") {
        runTest {
            var requests = 0
            val client = mockOpenAiClient {
                createResponse {
                    if (++requests == 1) {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(
                                0,
                                ResponseItem.FunctionCall(
                                    name = AwaitEventTools.Name,
                                    callId = "acp-await",
                                    arguments = """{"name":"Wait for ACP","events":[{"type":"acp_session_stopped","acp_session_id":5}]}""",
                                ),
                            ),
                            ResponsesStreamEvent.Completed(Response(id = "parked", endTurn = false)),
                        )
                    } else {
                        assistantResponse()
                    }
                }
            }
            val repository = InMemoryKodexSessionRepository(
                testKodexAgentDependencies(client),
                timeSource = testScheduler.timeSource,
            )
            try {
                val bus = AgentEventBus(repository)
                val agentId = repository.create()
                val session = repository.open(agentId).also { it.initialize() }
                bus.submitUserMessage(session, listOf(ContentItem.InputText("Watch ACP session.")))
                session.runtime.runningTurn.value?.join()
                assertIs<KodexAgentStateValue.ToolPending>(session.runtime.state.value)
                repository.closeSession(agentId)

                val stop = StableAcpSessionStoppedEvent(5, "turn-1", "end_turn", timestamp = Instant.fromEpochSeconds(1234))
                bus.submitAcpSessionStopped(agentId, stop)
                val reopened = assertNotNull(repository.openSessions.value[agentId])
                reopened.runtime.runningTurn.value?.join()
                assertEquals(KodexAgentStateValue.AssistantMessage, reopened.runtime.state.value)
                val records = reopened.storage.getCommitsIn(
                    0..reopened.storage.latestIndex(),
                    setOf(AgentCommitType.ToolAwaitEvent, AgentCommitType.EventAcpSessionStopped),
                ).map { it.commit }
                assertEquals(2, records.size)
                assertIs<StableAwaitEventResult.Output>(assertIs<StableAwait>(records[0]).result)
                assertEquals(stop, records[1])
            } finally {
                repository.cancelAndJoin()
            }
        }
    }

    test("distributed TurnStore mode atomically enqueues Steer controls and emits wakeups without opening local sessions") {
        runTest {
            val wakeups = mutableListOf<AgentId>()
            val turnStore = InMemoryTurnStore(onWakeup = { wakeups += it })
            val repository = InMemoryKodexSessionRepository(
                testKodexAgentDependencies(turnStore = turnStore),
                timeSource = testScheduler.timeSource,
            )
            try {
                val agentId = repository.create()
                val session = repository.open(agentId).also { it.initialize() }
                val askEntry = session.runtime.createAskUser(
                    RequestUserInputArgs(
                        listOf(RequestUserInputQuestion(id = "q1", header = "Confirm", question = "Proceed?")),
                    ),
                )
                val storage = assertNotNull(repository.storageOrNull(agentId))
                repository.closeSession(agentId)
                assertTrue(repository.openSessions.value.isEmpty())

                val bus = AgentEventBus(
                    repository = repository,
                    turnStore = turnStore,
                    readTargetEpoch = { storage.currentFrontier().epoch },
                )

                val userContent = listOf(ContentItem.InputText("distributed steer"))
                val askResponse = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
                val acpStop = StableAcpSessionStoppedEvent(5, "turn-1", "end_turn", timestamp = Instant.fromEpochSeconds(1234))
                bus.submitUserMessage(agentId, userContent)
                bus.submitScheduleTrigger(agentId, 7L, "cron-fire")
                bus.submitSubagentCompletion(agentId, AgentId(55))
                bus.submitAcpSessionStopped(agentId, acpStop)

                assertFailsWith<IllegalArgumentException> {
                    bus.submitUserMessage(AgentId(9999), userContent)
                }

                assertTrue(repository.openSessions.value.isEmpty())

                val pending = turnStore.listPendingSteers(agentId)
                assertEquals(
                    listOf(StableUserMessage(userContent), StableScheduleEvent(7L, "cron-fire"), StableSubagentCompletedEvent(AgentId(55)), acpStop),
                    pending,
                )
                assertEquals(List(4) { agentId }, wakeups)

                // submitAskUserAnswer routes through single-Agent admission, enqueues StableAskUserEvent, and commits AskUserSnapshot.
                bus.submitAskUserAnswer(agentId, askEntry.askId, askResponse)
                assertTrue(agentId in repository.openSessions.value)
                assertTrue(wakeups.size >= 5)
            } finally {
                repository.cancelAndJoin()
                turnStore.close()
            }
        }
    }

    test("only the matching await deadline reopens the evicted Agent and waits for the check") {
        runTest {
            var wallTime = Instant.fromEpochSeconds(1234)
            var calls = 0
            val checking = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val client = mockOpenAiClient {
                createResponse {
                    if (++calls == 1) {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(
                                0,
                                ResponseItem.FunctionCall(
                                    name = AwaitEventTools.Name,
                                    callId = "deadline",
                                    arguments = """{"name":"Wait for deadline","events":[{"type":"timeout","duration_ms":1000}]}""",
                                ),
                            ),
                            ResponsesStreamEvent.Completed(Response(id = "pending", endTurn = false)),
                        )
                    } else {
                        checking.complete(Unit)
                        finish.await()
                        assistantResponse()
                    }
                }
            }
            val repository = InMemoryKodexSessionRepository(
                testKodexAgentDependencies(
                    client,
                    object : Clock {
                        override fun now(): Instant = wallTime
                    },
                ),
                timeSource = testScheduler.timeSource,
            )
            try {
                val bus = AgentEventBus(repository)
                val agentId = repository.create()
                val session = repository.open(agentId).also { it.initialize() }
                bus.submitUserMessage(session, listOf(ContentItem.InputText("park")))
                session.runtime.runningTurn.value?.join()
                val expected = repository.pendingAwaitDeadlines.value.getValue(agentId)
                repository.closeSession(agentId)
                wallTime += 2.seconds

                bus.submitAwaitDeadline(agentId, expected.copy(snapshotIndex = expected.snapshotIndex + 1))
                bus.submitAwaitDeadline(agentId, expected.copy(callId = "another-await"))
                bus.submitAwaitDeadline(agentId, expected.copy(timeoutAt = wallTime))
                assertTrue(repository.openSessions.value.isEmpty())
                assertEquals(1, calls)

                val submission = async { bus.submitAwaitDeadline(agentId, expected) }
                checking.await()
                assertFalse(submission.isCompleted)
                val reopened = assertNotNull(repository.openSessions.value[agentId])
                val missing = assertFailsWith<IllegalArgumentException> { bus.submitScheduleTrigger(AgentId(9999), 0L, "missing") }
                assertEquals("Agent 9999 does not exist.", missing.message)
                finish.complete(Unit)
                submission.await()
                assertEquals(KodexAgentStateValue.AssistantMessage, reopened.runtime.state.value)
                assertNull(repository.pendingAwaitDeadlines.value[agentId])
                val completed = reopened.storage.getCommitsIn(
                    0..reopened.storage.latestIndex(),
                    setOf(AgentCommitType.ToolAwaitEvent),
                ).single().commit
                assertIs<StableAwaitEventResult.Output>(assertIs<StableAwait>(completed).result)

                repository.closeSession(agentId)
                bus.submitAwaitDeadline(agentId, expected)
                assertTrue(repository.openSessions.value.isEmpty())
                assertEquals(2, calls)
            } finally {
                repository.cancelAndJoin()
            }
        }
    }
}

private suspend fun KodexAgentSession.initialize() {
    runtime.modify { it.initialize(KodexAgentSettings(OpenAiModelId("test-model"))) }
}

private suspend fun KodexAgentSession.awaitResult(): StableAwaitEventResult.Output {
    val entry = storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.ToolAwaitEvent)).single()
    return assertIs<StableAwaitEventResult.Output>(assertIs<StableAwait>(entry.commit).result)
}

private fun awaitOnce(arguments: String) = mockOpenAiClient {
    var parked = false
    createResponse {
        if (parked) assistantResponse() else {
            parked = true
            flowOf(
                ResponsesStreamEvent.OutputItemDone(
                    0, ResponseItem.FunctionCall(name = AwaitEventTools.Name, callId = "wait", arguments = arguments),
                ),
                ResponsesStreamEvent.Completed(Response(id = "pending", endTurn = false)),
            )
        }
    }
}

private fun assistantResponse() = flowOf(
    ResponsesStreamEvent.OutputItemDone(
        0,
        ResponseItem.Message(
            role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("done")),
        ),
    ),
    ResponsesStreamEvent.Completed(Response(id = "done", endTurn = true)),
)
