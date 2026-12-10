package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.forcedCompact
import io.github.stream29.kodex.agentstate.contract.installControlOwner
import io.github.stream29.kodex.agentstate.contract.submitControl
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.ControlSettlementWrite
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

val agentStateHardCutoverTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("factory loading failure cancels its child and preserves borrowed resources") {
            val backing = InMemoryKodexAgentStorage(
                testResponsesSettings(model = OpenAiModelId("test")),
            )
            val failure = IllegalStateException("injected latest read failure")
            val storage = object : MutableKodexAgentStorage by backing {
                override suspend fun latestIndex(): Int = throw failure
            }
            var clientClosed = false
            val client = object : OpenAiClient by mockOpenAiClient() {
                override fun close() { clientClosed = true }
            }
            val owner = supervisorChildScope()
            try {
                assertSame(failure, assertFailsWith<IllegalStateException> {
                    owner.KodexAgentState(
                        client, storage, TestAgentContextSettings,
                    )
                })
                assertTrue(owner.coroutineContext.job.isActive)
                assertTrue(owner.coroutineContext.job.children.none { it.isActive })
                assertFalse(clientClosed)
                // Reuse the same owner and borrowed resources after failed construction.
                val agent = owner.KodexAgentState(
                    client, backing, TestAgentContextSettings,
                )
                agent.cancelAndJoin()
                assertFalse(clientClosed)
            } finally {
                owner.cancelAndJoin()
            }
        }

        test("control admission, lease installation and state projection honor durable settlement") {
            val agentId = AgentId(19)
            val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("test")), agentId)
            val agent = KodexAgentState(mockOpenAiClient(), storage)
            val initial = storage.currentFrontier()
            val event = StableUserMessage(listOf(ContentItem.InputText("queued")))
            val command = TurnControl.Steer("steer", initial.epoch, listOf(event))
            val store = agent.turnStore
            assertEquals(ControlAdmission.Accepted, agent.submitControl(command))
            val leaseId = store.startTurn(agentId, "owner").leaseId
            val fence = agent.installControlOwner(leaseId)
            assertEquals(fence, agent.installControlOwner(leaseId))
            val result = ControlResult.Applied(initial.epoch, initial.latestIndex + 1)
            assertEquals(ControlSettlementWrite.Recorded(result), agent.modifyControl {
                it.commitIfAt(initial, fence, command, listOf(listOf(event)))
            })
            assertTrue(store.ackHead(agentId, leaseId, command.commandId))
            assertEquals(ControlAdmission.AlreadySettled(result), agent.submitControl(command))
            assertEquals(result.commitIndex, agent.latestIndex.value)
            assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
            store.releaseIfIdle(agentId, leaseId)
            assertFailsWith<TurnInvalidException> { agent.installControlOwner(leaseId) }
        }

        test("appended user messages use final versus commentary turn boundaries") {
            for (phase in listOf(MessagePhase.FinalAnswer, MessagePhase.Commentary)) {
                val storage = InMemoryKodexAgentStorage(
                    testResponsesSettings(model = OpenAiModelId("test")),
                )
                val agent = KodexAgentState(mockOpenAiClient(), storage)
                agent.appendUserMessage(listOf(ContentItem.InputText("first")))
                val initialTurn = storage.getSettingsAt(agent.latestIndex.value).turnId
                agent.modify {
                    it.commit(
                        StableAssistantMessage(
                            content = listOf(ContentItem.OutputText("answer")),
                            phase = phase,
                        ),
                    )
                }
                agent.appendUserMessage(listOf(ContentItem.InputText("second")))
                agent.appendUserMessage(listOf(ContentItem.InputText("third")))
                val nextTurn = storage.getSettingsAt(3).turnId
                if (phase == MessagePhase.FinalAnswer) assertNotEquals(initialTurn, nextTurn)
                else assertEquals(initialTurn, nextTurn)
                assertEquals(nextTurn, storage.getSettingsAt(4).turnId)
                assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
            }
        }

        test("compaction checkpoint preserves settings accepted during its wait") {
            val storage = InMemoryKodexAgentStorage(
                testResponsesSettings(model = OpenAiModelId("test"), name = "before"),
            )
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val agent = KodexAgentState(
                mockOpenAiClient {
                    createRemoteCompactionV2Response {
                        entered.complete(Unit)
                        release.await()
                        RemoteCompactionV2Response(
                            ResponseItem.Compaction(encryptedContent = "checkpoint"), null,
                        )
                    }
                },
                storage,
            )
            agent.appendUserMessage(listOf(ContentItem.InputText("compact")))
            val compaction = async(start = CoroutineStart.UNDISPATCHED) {
                agent.forcedCompact()
            }
            try {
                entered.await()
                val current = storage.getSettingsAt(agent.latestIndex.value)
                assertTrue(agent.compareAndSetSettings(current, current.copy(name = "during")))
                val acceptedIndex = agent.latestIndex.value
                assertEquals("during", storage.getSettingsAt(acceptedIndex).name)
                release.complete(Unit)
                val checkpointIndex = compaction.await()
                assertTrue(checkpointIndex > acceptedIndex)
                assertEquals("during", storage.getSettingsAt(checkpointIndex).name)
                assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
            } finally {
                release.complete(Unit)
                compaction.cancelAndJoin()
            }
        }
    }
}
