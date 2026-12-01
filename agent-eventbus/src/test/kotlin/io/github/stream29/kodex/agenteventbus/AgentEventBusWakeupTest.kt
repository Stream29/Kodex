package io.github.stream29.kodex.agenteventbus

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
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
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnWakeupEvent
import io.github.stream29.kodex.agentturn.contract.TurnWakeupQueue
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTools
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.mq.MqMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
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
    test("local mode persists user, ask, schedule and child events synchronously with exact ask errors and zero inbox queues") {
        runTest {
            val repository = InMemoryKodexSessionRepository(
                testKodexAgentDependencies(mockOpenAiClient { createResponse { assistantResponse() } }),
                timeSource = testScheduler.timeSource,
            )
            try {
                val broker = RecordingWakeupBroker()
                val bus = AgentEventBus(repository, broker)
                assertSame(broker, bus.broker)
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

                assertTrue(broker.declaredQueues.none { it == "kodex.agent.inbox" })
                assertEquals(0, broker.requestQueueCalls)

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

    test("distributed TurnStore mode enqueues Steer controls and publishes only to kodex.turn.wakeups without opening local sessions") {
        runTest {
            val turnStore = InMemoryTurnStore()
            val repository = InMemoryKodexSessionRepository(
                testKodexAgentDependencies(),
                timeSource = testScheduler.timeSource,
            )
            try {
                val broker = RecordingWakeupBroker()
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
                    broker = broker,
                    turnStore = turnStore,
                    readTargetEpoch = { storage.currentFrontier().epoch },
                    answerAskUser = { _, askId, response ->
                        val answered = storage.answerAskUser(askId, response, Clock.System.now())
                        answered to storage.currentFrontier().epoch
                    },
                )

                val userContent = listOf(ContentItem.InputText("distributed steer"))
                val askResponse = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
                bus.submitUserMessage(agentId, userContent)
                bus.submitScheduleTrigger(agentId, 7L, "cron-fire")
                bus.submitSubagentCompletion(agentId, AgentId(55))
                bus.submitAskUserAnswer(agentId, askEntry.askId, askResponse)

                assertFailsWith<IllegalArgumentException> {
                    bus.submitUserMessage(AgentId(9999), userContent)
                }

                // No local session was opened on the submitting node.
                assertTrue(repository.openSessions.value.isEmpty())

                // All 4 steer controls landed in TurnStore.
                val pending = turnStore.listPendingSteers(agentId)
                assertEquals(4, pending.size)
                assertEquals(StableUserMessage(userContent), pending[0])
                assertEquals(StableScheduleEvent(7L, "cron-fire"), pending[1])
                assertEquals(StableSubagentCompletedEvent(AgentId(55)), pending[2])
                assertIs<StableAskUserEvent>(pending[3])

                // Only kodex.turn.wakeups was declared and published to (zero kodex.agent.inbox / requestQueue).
                assertEquals(setOf(TurnWakeupQueue), broker.declaredQueues.toSet())
                assertEquals(0, broker.requestQueueCalls)
                assertEquals(4, broker.published.size)
                assertTrue(broker.published.all { it.routingKey == TurnWakeupQueue })
                assertEquals(
                    List(4) { TurnWakeupEvent(agentId) },
                    broker.published.map {
                        TurnControlJson.decodeFromString(TurnWakeupEvent.serializer(), it.body.decodeToString())
                    },
                )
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
                val bus = AgentEventBus(repository, InMemoryMqBroker())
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

private class RecordingWakeupBroker(private val delegate: MqBroker = InMemoryMqBroker()) : MqBroker by delegate {
    val declaredQueues = mutableListOf<String>()
    val published = mutableListOf<MqMessage>()
    var requestQueueCalls: Int = 0

    override suspend fun declareQueue(queue: String) {
        declaredQueues += queue
        delegate.declareQueue(queue)
    }

    override suspend fun publish(exchange: String, routingKey: String, body: ByteArray, headers: Map<String, String>) {
        published += MqMessage(exchange, routingKey, body.copyOf(), headers)
        delegate.publish(exchange, routingKey, body, headers)
    }

    override suspend fun requestQueue(queue: String, body: ByteArray, headers: Map<String, String>): MqMessage {
        requestQueueCalls++
        return delegate.requestQueue(queue, body, headers)
    }
}
