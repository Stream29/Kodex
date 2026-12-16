@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agenteventbus

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val agentEventBusTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("a synchronous answer publishes a head without resuming or settling the pending tool") {
        runTest {
            AskUserFixture().use { fixture ->
                val pending = PendingInvalidToolCall(
                    callId = "pending-tool",
                    invocation = PendingInvalidToolInvocation.Function(name = "example", arguments = "{}"),
                    message = "Unknown tool",
                )
                val lease = TurnLeaseId("executing-tool")
                fixture.turnStore.startTurn(fixture.agentId, lease)
                val (_, initial) = fixture.storage.beginTurn()
                val executing = TurnState.Active(lease, initial.turnClock, TurnPhase.ExecuteTool)
                assertTrue(fixture.turnStore.transitionTurnState(fixture.agentId, TurnState.Active(lease), executing))
                val pendingIndex = fixture.storage.commitIfAt(
                    initial.revertClock, initial.turnClock, initial.mainTrackIndex,
                    listOf(UnstableSnapshot(listOf(pending))),
                )
                val pendingState = AgentState.ToolPending(listOf(pending))
                assertEquals(pendingState, fixture.storage.getStateAt(initial.revertClock, pendingIndex))
                val turn = fixture.observeTurn()
                assertEquals(executing, turn.state)

                val ask = fixture.createCliAsk()
                assertEquals(turn, fixture.observeTurn())
                val beforeAnswer = fixture.storage.currentHead()
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { fixture.observePublishedAnswer(ask.askId) }
                assertFalse(waiter.isCompleted)

                fixture.bus.submitAskUserAnswer(fixture.agentId, ask.askId, answer)
                runCurrent()
                assertTrue(waiter.isCompleted, "The answer must be visible without resuming the turn")
                assertEquals(answer, waiter.await())

                val answeredAt = fixture.assertAnswerWrite(beforeAnswer, ask)
                assertEquals(pendingState, fixture.storage.getStateAt(answeredAt.revertClock, answeredAt.headIndex))
                assertEquals(turn, fixture.observeTurn())
                assertEquals(listOf(answeredAt), fixture.publishedHeads)
                assertTrue(fixture.wakeups.isEmpty())
            }
        }
    }

    test("a synchronous answer during ACP keeps the display stream and lease without steering or cancelling") {
        runTest {
            AskUserFixture(AgentProviderConfig.Acp("test-acp"), nowMs = { testScheduler.currentTime }).use { fixture ->
                val lease = TurnLeaseId("acp-owner")
                val acquired = fixture.turnStore.startTurn(fixture.agentId, lease)
                val (_, started) = fixture.storage.beginTurn()
                fixture.storage.commitIfAt(
                    started.revertClock, started.turnClock, started.mainTrackIndex,
                    listOf(StableUserMessage(listOf(ContentItem.InputText("Start ACP prompt")))),
                )
                val frontier = fixture.storage.currentMainTrackFrontier()
                val stream = TurnStream(frontier.revertClock, frontier.turnClock, "acp-display", frontier.mainTrackIndex)
                val active = TurnState.Active(lease, frontier.turnClock, TurnPhase.RequestLlm(stream))
                assertTrue(fixture.turnStore.transitionTurnState(fixture.agentId, TurnState.Active(lease), active))
                val turn = fixture.observeTurn()
                advanceTimeBy(1)

                val nativeAsk = fixture.bus.createAskUser(
                    fixture.agentId,
                    RequestUserInputArgs(listOf(RequestUserInputQuestion("native", "ACP", "Native question?"))),
                )
                val cliAsk = fixture.createCliAsk()
                val beforeAnswer = fixture.storage.currentHead()
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { fixture.observePublishedAnswer(cliAsk.askId) }
                assertFalse(waiter.isCompleted)
                assertEquals(turn, fixture.observeTurn())

                fixture.bus.submitAskUserAnswer(fixture.agentId, cliAsk.askId, answer)
                runCurrent()
                assertTrue(waiter.isCompleted, "Head publication must not wait for the ACP prompt to finish")
                assertEquals(answer, waiter.await())

                val answeredAt = fixture.assertAnswerWrite(beforeAnswer, cliAsk)
                val asks = fixture.storage.getAskUsersAt(answeredAt.headIndex)
                assertEquals(nativeAsk, asks.single { it.askId == nativeAsk.askId })
                assertNull(nativeAsk.answer)
                assertEquals(turn, fixture.observeTurn())
                assertEquals(listOf(answeredAt), fixture.publishedHeads)
                assertTrue(fixture.wakeups.isEmpty())

                advanceTimeBy(acquired.deadlineEpochMs - testScheduler.currentTime)
                assertEquals(TurnState.NotActive, fixture.turnStore.getTurnState(fixture.agentId), "Lease was renewed")
            }
        }
    }

    test("offline async answer is fenced by the caller's epoch and publishes only once without direct admission") {
        runTest {
            AskUserFixture(AgentProviderConfig.Acp("test-acp")).use { fixture ->
                val frontier = fixture.storage.currentMainTrackFrontier()
                val previous = fixture.bus.createAskUser(fixture.agentId, questions)
                val beforeCreate = fixture.storage.revertTo(
                    frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                )
                val turn = fixture.observeTurn()
                assertEquals(TurnState.NotActive, turn.state)
                val ask = fixture.bus.createAskUser(fixture.agentId, questions)
                assertEquals(previous.askId, ask.askId)
                assertEquals(questions, ask.questions)
                assertEquals(AskUserDeliveryMode.SteerTurn, ask.deliveryMode)
                assertNull(ask.answer)
                val beforeAnswer = fixture.assertNextAskSnapshot(beforeCreate, listOf(ask))
                assertEquals(turn, fixture.observeTurn())
                assertTrue(fixture.publishedHeads.isEmpty())

                val mismatch = assertFailsWith<RevertClockMismatchException> {
                    fixture.bus.submitAskUserAnswer(fixture.agentId, ask.askId, answer, frontier.revertClock)
                }
                assertEquals(frontier.revertClock, mismatch.expected)
                assertEquals(beforeAnswer.revertClock, mismatch.actual)
                assertEquals(beforeAnswer, fixture.storage.currentHead())
                assertTrue(fixture.publishedHeads.isEmpty())
                assertEquals(turn, fixture.observeTurn())
                assertTrue(fixture.wakeups.isEmpty())

                fixture.bus.submitAskUserAnswer(fixture.agentId, ask.askId, answer, beforeAnswer.revertClock)
                val answeredAt = fixture.assertAnswerWrite(beforeAnswer, ask)
                assertEquals(listOf(answeredAt), fixture.publishedHeads)
                assertEquals(turn, fixture.observeTurn())
                assertTrue(fixture.wakeups.isEmpty())
                for (duplicate in listOf(answer, response("red"))) {
                    assertFailsWith<AskUserAlreadyAnswered> {
                        fixture.bus.submitAskUserAnswer(fixture.agentId, ask.askId, duplicate)
                    }
                    assertEquals(answeredAt, fixture.storage.currentHead())
                    assertEquals(answer, fixture.storage.getAskUsersAt(answeredAt.headIndex).single().answer?.response)
                    assertEquals(listOf(answeredAt), fixture.publishedHeads)
                    assertEquals(turn, fixture.observeTurn())
                    assertTrue(fixture.wakeups.isEmpty())
                }
            }
        }
    }

    test("a late answer for a question removed by revert writes no snapshot or wakeup and publishes no head") {
        runTest {
            AskUserFixture().use { fixture ->
                val frontier = fixture.storage.currentMainTrackFrontier()
                val ask = fixture.bus.createAskUser(fixture.agentId, questions)
                val reverted = fixture.storage.revertTo(
                    frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                )
                val turn = fixture.observeTurn()
                assertTrue(fixture.storage.getAskUsersAt(reverted.headIndex).isEmpty())

                assertFailsWith<AskUserEntryNotFound> {
                    fixture.bus.submitAskUserAnswer(fixture.agentId, ask.askId, answer)
                }

                assertEquals(reverted, fixture.storage.currentHead())
                assertTrue(fixture.storage.getAskUsersAt(reverted.headIndex).isEmpty())
                assertEquals(turn, fixture.observeTurn())
                assertTrue(fixture.publishedHeads.isEmpty())
                assertTrue(fixture.wakeups.isEmpty())
            }
        }
    }
}

private val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("choice", "Color", "Pick a color")))
private val answer = response("blue")

private fun response(value: String) =
    RequestUserInputResponse(mapOf("choice" to RequestUserInputAnswer(listOf(value))))

private data class TurnObservation(
    val frontier: MainTrackFrontier,
    val state: TurnState,
    val controls: ControlsSnapshot,
)

private class AskUserFixture(
    provider: AgentProviderConfig = AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model")),
    nowMs: () -> Long = { 0L },
) : AutoCloseable {
    val agentId = AgentId(17)
    private val settings = KodexAgentSettings(AgentCwd("test-env", "/work"), runner = AgentRunnerSettings.fresh(provider))
    val storage = InMemoryKodexAgentStorage(settings, agentId)
    val wakeups = mutableListOf<AgentId>()
    val turnStore = InMemoryTurnStore(nowMs = nowMs, onWakeup = { wakeups += it })
    val publishedHeads = mutableListOf<TimelineHead>()
    private val transaction = AskUserAnswerTransaction { target, askId, response, expectedRevertClock ->
        require(target === storage)
        val answered = storage.answerAskUser(askId, response, expectedRevertClock = expectedRevertClock)
        val head = storage.currentHead()
        publishedHeads += head
        turnStore.publishHead(agentId, head)
        answered
    }
    private val agents = object : AgentReadService {
        override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? =
            if (agentId == this@AskUserFixture.agentId) StoredAgent(agentId, agentId, null, completed = false) else null

        override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? =
            settings.cwd.takeIf { agentId == this@AskUserFixture.agentId }

        override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? =
            storage.takeIf { agentId == this@AskUserFixture.agentId }
    }
    val bus = AskOperations()

    inner class AskOperations {
        suspend fun createAskUser(
            target: AgentId,
            questions: RequestUserInputArgs,
            mode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
        ): AskUserEntry {
            require(target == agentId)
            return storage.createAskUser(questions, deliveryMode = mode)
        }

        suspend fun submitAskUserAnswer(
            target: AgentId,
            askId: AskId,
            answer: RequestUserInputResponse,
            expected: io.github.stream29.kodex.agentstorage.contract.RevertClock? = null,
        ): AskUserEntry {
            require(target == agentId)
            return transaction.answer(storage, askId, answer, expected)
        }
    }

    suspend fun observeTurn() = TurnObservation(
        storage.currentMainTrackFrontier(), turnStore.getTurnState(agentId), turnStore.listControlsWithVersion(agentId),
    )

    suspend fun createCliAsk(): AskUserEntry {
        val before = storage.currentHead()
        val ask = bus.createAskUser(agentId, questions, AskUserDeliveryMode.SynchronousCli)
        assertEquals(AskUserDeliveryMode.SynchronousCli, ask.deliveryMode)
        assertEquals(questions, ask.questions)
        assertNull(ask.answer)
        assertNextAskSnapshot(before, storage.getAskUsersAt(before.headIndex) + ask)
        assertTrue(publishedHeads.isEmpty())
        return ask
    }

    suspend fun observePublishedAnswer(askId: AskId): RequestUserInputResponse =
        turnStore.subscribeHead(agentId).mapNotNull { head ->
            storage.getAskUsersAt(head.headIndex).single { it.askId == askId }.answer?.response
        }.first()

    suspend fun assertNextAskSnapshot(before: TimelineHead, entries: List<AskUserEntry>): TimelineHead {
        val expected = before.copy(headIndex = before.headIndex + 1)
        assertEquals(expected, storage.currentHead())
        assertEquals(listOf(AskUserSnapshot(entries)), storage.getCommitExact(expected.headIndex).map { it.commit })
        return expected
    }

    suspend fun assertAnswerWrite(before: TimelineHead, ask: AskUserEntry): TimelineHead {
        val priorEntries = storage.getAskUsersAt(before.headIndex)
        assertEquals(ask, priorEntries.single { it.askId == ask.askId })
        val updated = storage.getAskUsersAt(storage.latestIndex()).single { it.askId == ask.askId }
        val persistedAnswer = assertNotNull(updated.answer)
        assertEquals(answer, persistedAnswer.response)
        assertEquals(before.revertClock, persistedAnswer.resolvedEpoch)
        return assertNextAskSnapshot(before, priorEntries.map {
            if (it.askId == ask.askId) ask.copy(answer = persistedAnswer) else it
        })
    }

    override fun close() = turnStore.close()
}
