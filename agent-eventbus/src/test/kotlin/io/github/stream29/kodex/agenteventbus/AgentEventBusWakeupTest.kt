@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agenteventbus

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent.Status
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

val agentEventBusWakeupTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("control admission returns before execution without reading storage and exposes the versioned FIFO") {
        runTest {
            val agentId = AgentId(1)
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(nowMs = { 1_000L }, onWakeup = { wakeups += it }).use { store ->
                val submission = AgentControlSubmission(WakeupTestAgents(rootAgent(agentId)), store)
                val snapshots = submission.observeControls(agentId)
                val initial = snapshots.first()
                assertTrue(initial.commands.isEmpty())

                val next = async(start = CoroutineStart.UNDISPATCHED) { snapshots.drop(1).first() }
                val steer = TurnControl.Steer("steer", RevertClock(7L), listOf(userMessage("queued")))
                val admission = async { submission.submitControl(agentId, steer) }
                runCurrent()
                assertTrue(admission.isCompleted, "Admission must not wait for a worker")
                assertEquals(ControlAdmission.Accepted, admission.await())
                assertEquals(TurnState.NotActive, store.getTurnState(agentId))
                assertEquals(listOf(agentId), wakeups)
                assertTrue(next.isCompleted, "Admission must publish the changed FIFO")
                val admitted = next.await()
                assertTrue(admitted.version > initial.version)
                assertEquals(listOf(steer), admitted.commands)

                val resume = TurnControl.Resume("resume", steer.targetEpoch)
                assertEquals(ControlAdmission.Accepted, submission.submitControl(agentId, resume))
                val queued = snapshots.first()
                assertTrue(queued.version > admitted.version)
                assertEquals(listOf(steer, resume), queued.commands)
                assertEquals(ControlAdmission.AlreadyAccepted, submission.submitControl(agentId, steer))
                val conflicting = steer.copy(events = listOf(userMessage("different payload")))
                assertEquals(ControlAdmission.PayloadConflict, submission.submitControl(agentId, conflicting))
                assertEquals(queued, snapshots.first())
            }
        }
    }

    test("turn errors are agent-scoped and only reach current subscribers") {
        runTest {
            val agentId = AgentId(1)
            val otherId = AgentId(2)
            InMemoryTurnStore().use { store ->
                val agents = WakeupTestAgents(rootAgent(agentId), rootAgent(otherId))
                val submission = AgentControlSubmission(agents, store)
                val command = TurnControl.Resume("resume")
                submission.submitControl(agentId, command)
                submission.submitControl(otherId, command)
                val old = TurnError(command.commandId, "resume", "FAILED", "Before subscription")
                store.publishTurnError(agentId, old)

                val errors = submission.observeTurnErrors(agentId)
                val next = async(start = CoroutineStart.UNDISPATCHED) { errors.first() }
                store.publishTurnError(otherId, old.copy(message = "Another agent failed"))
                runCurrent()
                assertFalse(next.isCompleted, "Neither a past error nor another agent's error may be replayed")

                val live = old.copy(message = "While subscribed")
                store.publishTurnError(agentId, live)
                runCurrent()
                assertTrue(next.isCompleted, "The live error must be delivered")
                assertEquals(live, next.await())

                val reconnected = async(start = CoroutineStart.UNDISPATCHED) { errors.first() }
                runCurrent()
                assertFalse(reconnected.isCompleted, "Reconnecting must not replay the last error")
                reconnected.cancelAndJoin()
            }
        }
    }

    test("Stop cancels only the observed lease and preserves the FIFO without reading storage") {
        runTest {
            val agentId = AgentId(1)
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(nowMs = { 1_000L }, onWakeup = { wakeups += it }).use { store ->
                val submission = AgentControlSubmission(WakeupTestAgents(rootAgent(agentId)), store)
                val leaseId = TurnLeaseId("running")
                assertEquals(StopResult.NoActiveLease, submission.stop(agentId))
                store.startTurn(agentId, leaseId)
                val first = TurnControl.Steer("first", events = listOf(userMessage("first queued input")))
                submission.submitControl(agentId, first)
                val queued = store.listControlsWithVersion(agentId)

                assertEquals(StopResult.LeaseChanged, submission.stop(agentId, null))
                assertEquals(StopResult.LeaseChanged, submission.stop(agentId, TurnLeaseId("old")))
                assertEquals(StopResult.Requested, submission.stop(agentId, leaseId))
                assertEquals(queued, store.listControlsWithVersion(agentId))
                assertFailsWith<TurnCancellingException> { store.claimHead(agentId, leaseId) }

                val second = TurnControl.Steer("second", events = listOf(userMessage("second queued input")))
                submission.submitControl(agentId, second)
                assertEquals(StopResult.AlreadyRequested, submission.stop(agentId))
                val parked = store.listControlsWithVersion(agentId)
                assertEquals(listOf(first, second), parked.commands)
                store.releaseAndWake(agentId, leaseId)
                assertEquals(parked, store.listControlsWithVersion(agentId))
                assertEquals(listOf(agentId), wakeups)
            }
        }
    }

    test("a completed agent ignores non-exempt steers before reading its epoch, but accepts user and schedule input") {
        runTest {
            val parentId = AgentId(1)
            val childId = AgentId(2)
            val storage = InMemoryKodexAgentStorage.empty(childId)
            var storageReads = 0
            val agents = WakeupTestAgents(StoredAgent(childId, parentId, parentId, completed = true)) { id ->
                assertEquals(childId, id)
                storageReads++
                storage
            }
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(onWakeup = { wakeups += it }).use { store ->
                val submission = AgentControlSubmission(agents, store)
                submission.submitSteer(childId, StableSubagentCompletedEvent(AgentId(3)))
                assertEquals(0, storageReads)
                assertTrue(store.listControlsWithVersion(childId).commands.isEmpty())
                assertTrue(wakeups.isEmpty())

                val schedule = StableScheduleEvent(7L, "scheduled trigger")
                submission.submitSteer(childId, schedule)
                val message = userMessage("explicit input")
                submission.submitSteer(childId, message)
                val steers = store.listControlsWithVersion(childId).commands.map { assertIs<TurnControl.Steer>(it) }
                assertEquals(listOf(listOf(schedule), listOf(message)), steers.map { it.events })
                assertTrue(steers.all { it.targetEpoch == storage.currentHead().revertClock })
                assertEquals(listOf(childId), wakeups)
            }
        }
    }

    test("a child that completes during the epoch lookup is not queued or woken for non-exempt events") {
        runTest {
            val parentId = AgentId(1)
            val childId = AgentId(2)
            val storage = InMemoryKodexAgentStorage.empty(childId)
            val readingStorage = CompletableDeferred<Unit>()
            val finishRead = CompletableDeferred<Unit>()
            val agents = WakeupTestAgents(StoredAgent(childId, parentId, parentId, completed = false)) { id ->
                assertEquals(childId, id)
                readingStorage.complete(Unit)
                finishRead.await()
                storage
            }
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(onWakeup = { wakeups += it }).use { store ->
                val submission = AgentControlSubmission(agents, store)
                val dispatch = async(start = CoroutineStart.UNDISPATCHED) {
                    submission.submitSteer(childId, StableSubagentCompletedEvent(AgentId(3)))
                }
                runCurrent()
                assertTrue(readingStorage.isCompleted)
                assertFalse(dispatch.isCompleted)
                agents.completeChild(childId)
                finishRead.complete(Unit)
                dispatch.await()
                assertTrue(store.listControlsWithVersion(childId).commands.isEmpty())
                assertTrue(wakeups.isEmpty())
            }
        }
    }

    test("terminal exits and disconnects go directly to the owner's FIFO and outbox retries deduplicate") {
        runTest {
            val rootId = AgentId(1)
            val ownerId = AgentId(2)
            val agents = WakeupTestAgents(rootAgent(rootId), StoredAgent(ownerId, rootId, rootId, completed = false))
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(nowMs = { 1_000L }, onWakeup = { wakeups += it }).use { store ->
                val submission = AgentControlSubmission(agents, store)
                val exited = terminalEvent(Status.Exited, exitCode = 0)
                val disconnected = terminalEvent(Status.Disconnected)
                val exitId = "terminal-exit:${exited.terminalId?.value}"
                val disconnectId = "terminal-exit:${disconnected.terminalId?.value}"
                assertEquals(ControlAdmission.Accepted, submission.submitTerminalExited(ownerId, exitId, exited))
                assertEquals(ControlAdmission.Accepted, submission.submitTerminalExited(ownerId, disconnectId, disconnected))
                val queued = store.listControlsWithVersion(ownerId)
                assertEquals(
                    listOf(TurnControl.Steer(exitId, events = listOf(exited)), TurnControl.Steer(disconnectId, events = listOf(disconnected))),
                    queued.commands,
                )
                assertEquals(ControlAdmission.AlreadyAccepted, submission.submitTerminalExited(ownerId, exitId, exited))
                assertEquals(ControlAdmission.PayloadConflict, submission.submitTerminalExited(ownerId, exitId, exited.copy(exitCode = 1)))
                assertEquals(queued, store.listControlsWithVersion(ownerId))
                // Same commandId in Client scope does not collide with System-scoped terminal delivery.
                assertEquals(
                    ControlAdmission.Accepted,
                    submission.submitControl(ownerId, TurnControl.Resume(exitId), ControlDeduplicationScope.Client),
                )
                assertTrue(store.listControlsWithVersion(rootId).commands.isEmpty())
                assertEquals(listOf(ownerId), wakeups)
                assertEquals(TurnState.NotActive, store.getTurnState(ownerId))
            }
        }
    }

    test("terminal delivery can drop entries for missing owners and completed children") {
        runTest {
            val parentId = AgentId(1)
            val childId = AgentId(2)
            val missingId = AgentId(3)
            val agents = WakeupTestAgents(StoredAgent(childId, parentId, parentId, completed = true))
            InMemoryTurnStore(onWakeup = { error("Unexpected wakeup for $it") }).use { store ->
                val submission = AgentControlSubmission(agents, store)
                val event = terminalEvent(Status.Disconnected)
                val commandId = "terminal-exit:${event.terminalId?.value}"
                assertNull(submission.submitTerminalExited(childId, commandId, event))
                assertNull(submission.submitTerminalExited(missingId, commandId, event))
                assertTrue(store.listControlsWithVersion(childId).commands.isEmpty())
                assertTrue(store.listControlsWithVersion(missingId).commands.isEmpty())
            }
        }
    }

    test("user, schedule and child completion events route to epoch-fenced steers without writing history") {
        runTest {
            val agentId = AgentId(1)
            val childId = AgentId(2)
            val missingId = AgentId(3)
            val storage = InMemoryKodexAgentStorage.empty(agentId)
            val head = storage.currentHead()
            val agents = WakeupTestAgents(rootAgent(agentId)) { id -> storage.takeIf { id == agentId } }
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(nowMs = { 1_000L }, onWakeup = { wakeups += it }).use { store ->
                val bus = AgentEventBus(agents, store, answerTransaction = { _, _, _ ->
                    error("These events must not use the ask-answer transaction")
                })
                val content = listOf(ContentItem.InputText("queued"))
                bus.submitUserMessage(missingId, emptyList())
                assertFailsWith<IllegalArgumentException> { bus.submitUserMessage(missingId, content) }
                bus.submitUserMessage(agentId, content)
                bus.submitScheduleTrigger(agentId, 7L, "nightly")
                bus.submitSubagentCompletion(agentId, childId)

                val steers = store.listControlsWithVersion(agentId).commands.map { assertIs<TurnControl.Steer>(it) }
                assertEquals(
                    listOf(
                        listOf(StableUserMessage(content)),
                        listOf(StableScheduleEvent(7L, "nightly")),
                        listOf(StableSubagentCompletedEvent(childId)),
                    ),
                    steers.map { it.events },
                )
                assertTrue(steers.all { it.targetEpoch == head.revertClock })
                assertEquals(listOf(agentId), wakeups)
                assertTrue(store.listControlsWithVersion(childId).commands.isEmpty())
                assertTrue(store.listControlsWithVersion(missingId).commands.isEmpty())
                assertEquals(head, storage.currentHead())
            }
        }
    }
}

private class WakeupTestAgents(
    vararg initialRecords: StoredAgent,
    private val readStorage: suspend (AgentId) -> KodexAgentStorage? = { error("Unexpected storage read for $it") },
) : AgentReadService {
    private val records = initialRecords.associateBy(StoredAgent::agentId).toMutableMap()

    fun completeChild(id: AgentId) {
        records[id] = records.getValue(id).copy(
            completionStatus = io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome.Success,
        )
    }

    override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = records[agentId]
    override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? = error("Unexpected CWD read for $agentId")
    override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? = readStorage(agentId)
}

private fun rootAgent(id: AgentId) = StoredAgent(id, id, parentAgentId = null, completed = false)

private fun userMessage(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private fun terminalEvent(status: Status, exitCode: Int? = null) = StableTerminalExitedEvent(
    terminalId = EnvironmentTerminalRef.random(),
    name = "Run test",
    command = "test-command",
    status = status,
    exitCode = exitCode,
)
