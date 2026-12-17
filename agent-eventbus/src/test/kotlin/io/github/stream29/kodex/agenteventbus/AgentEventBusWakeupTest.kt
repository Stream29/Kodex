@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agenteventbus

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent.Status
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ownerEventCommandId
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.AgentTurnError
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.withQueueObservation
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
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

    test("one live subscription identifies both agents without replaying errors") {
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

                val errors = submission.observeTurnErrors()
                val next = async(start = CoroutineStart.UNDISPATCHED) { errors.take(2).toList() }
                val other = old.copy(message = "Another agent failed")
                store.publishTurnError(otherId, other)
                val live = old.copy(message = "While subscribed")
                store.publishTurnError(agentId, live)
                runCurrent()
                assertTrue(next.isCompleted, "The live error must be delivered")
                assertEquals(listOf(AgentTurnError(otherId, other), AgentTurnError(agentId, live)), next.await())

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
                assertFailsWith<TurnCancellingException> { store.peekHeadEntry(agentId, leaseId) }

                val second = TurnControl.Steer("second", events = listOf(userMessage("second queued input")))
                submission.submitControl(agentId, second)
                assertEquals(StopResult.AlreadyRequested, submission.stop(agentId))
                val parked = store.listControlsWithVersion(agentId)
                assertEquals(listOf(first, second), parked.commands)
                assertFailsWith<TurnCancellingException> { store.releaseAndWake(agentId, leaseId) }
                assertTrue(wakeups.isEmpty())
                store.releaseAndWake(agentId, leaseId, stopSettled = true)
                assertEquals(parked, store.listControlsWithVersion(agentId))
                assertEquals(listOf(agentId), wakeups)
            }
        }
    }

    test("a completed subagent accepts an Owner completion and explicit input in FIFO order") {
        runTest {
            val parentId = AgentId(1)
            val childId = AgentId(2)
            val storage = InMemoryKodexAgentStorage.empty(childId)
            var storageReads = 0
            storage.completeChild()
            val agents = WakeupTestAgents(StoredAgent(childId, parentId, parentId)) { id ->
                assertEquals(childId, id)
                storageReads++
                storage
            }
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(onWakeup = { wakeups += it }).use { store ->
                val submission = AgentControlSubmission(agents, store)
                val epoch = storage.currentHead().revertClock
                val completion = completionControl(childId, AgentId(3), epoch)
                assertEquals(ControlAdmission.Accepted, submission.submitControl(childId, completion, ControlDeduplicationScope.System))
                val message = userMessage("explicit input")
                submission.submitSteer(childId, message)
                assertEquals(1, storageReads)
                val steers = store.listControlsWithVersion(childId).commands.map { assertIs<TurnControl.Steer>(it) }
                assertEquals(2, steers.size)
                assertEquals(completion, steers.first())
                assertEquals(listOf(message), steers.last().events)
                assertTrue(steers.all { it.targetEpoch == epoch })
                assertEquals(listOf(childId), wakeups)
            }
        }
    }

    test("completion during user steer epoch lookup allows admission, deletion rejects it") {
        runTest {
            for (deleted in listOf(false, true)) {
                val parentId = AgentId(1)
                val childId = AgentId(2)
                val storage = InMemoryKodexAgentStorage.empty(childId)
                val readingStorage = CompletableDeferred<Unit>()
                val finishRead = CompletableDeferred<Unit>()
                val agents = WakeupTestAgents(StoredAgent(childId, parentId, parentId)) { id ->
                    assertEquals(childId, id)
                    readingStorage.complete(Unit)
                    finishRead.await()
                    storage
                }
                val wakeups = mutableListOf<AgentId>()
                InMemoryTurnStore(onWakeup = { wakeups += it }).use { store ->
                    val submission = AgentControlSubmission(agents, store)
                    val notice = userMessage("queued during lookup")
                    val dispatch = async(start = CoroutineStart.UNDISPATCHED) {
                        if (deleted) {
                            assertFailsWith<IllegalArgumentException> { submission.submitSteer(childId, notice) }
                        } else {
                            submission.submitSteer(childId, notice)
                        }
                    }
                    runCurrent()
                    assertTrue(readingStorage.isCompleted)
                    assertFalse(dispatch.isCompleted)
                    if (deleted) agents.deleteChild(childId) else storage.completeChild()
                    finishRead.complete(Unit)
                    dispatch.await()
                    val commands = store.listControlsWithVersion(childId).commands
                    if (deleted) {
                        assertTrue(commands.isEmpty())
                        assertTrue(wakeups.isEmpty())
                    } else {
                        val steer = assertIs<TurnControl.Steer>(commands.single())
                        assertEquals(listOf(notice), steer.events)
                        assertEquals(storage.currentHead().revertClock, steer.targetEpoch)
                        assertEquals(listOf(childId), wakeups)
                    }
                }
            }
        }
    }

    test("epochless terminal Owner controls preserve FIFO order and deduplicate System retries") {
        runTest {
            val rootId = AgentId(1)
            val ownerId = AgentId(2)
            val agents = WakeupTestAgents(rootAgent(rootId), StoredAgent(ownerId, rootId, rootId))
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(nowMs = { 1_000L }, onWakeup = { wakeups += it }).use { store ->
                val submission = AgentControlSubmission(agents, store)
                val exited = terminalEvent(Status.Exited, exitCode = 0)
                val disconnected = terminalEvent(Status.Disconnected)
                val exit = terminalControl(ownerId, exited)
                val disconnect = terminalControl(ownerId, disconnected)
                val scope = ControlDeduplicationScope.System
                assertEquals(ControlAdmission.Accepted, submission.submitControl(ownerId, exit, scope))
                assertEquals(ControlAdmission.Accepted, submission.submitControl(ownerId, disconnect, scope))
                val queued = store.listControlsWithVersion(ownerId)
                assertEquals(listOf(exit, disconnect), queued.commands)
                assertEquals(ControlAdmission.AlreadyAccepted, submission.submitControl(ownerId, exit, scope))
                val conflict = exit.copy(events = listOf(exited.copy(exitCode = 1)))
                assertEquals(ControlAdmission.PayloadConflict, submission.submitControl(ownerId, conflict, scope))
                assertEquals(queued, store.listControlsWithVersion(ownerId))
                // Same commandId in Client scope does not collide with System-scoped terminal delivery.
                assertEquals(
                    ControlAdmission.Accepted,
                    submission.submitControl(ownerId, TurnControl.Resume(exit.commandId), ControlDeduplicationScope.Client),
                )
                assertTrue(store.listControlsWithVersion(rootId).commands.isEmpty())
                assertEquals(listOf(ownerId), wakeups)
                assertEquals(TurnState.NotActive, store.getTurnState(ownerId))
            }
        }
    }

    test("System admission accepts a completed child and rejects a missing Owner") {
        runTest {
            val parentId = AgentId(1)
            val childId = AgentId(2)
            val missingId = AgentId(3)
            val storage = InMemoryKodexAgentStorage.empty(childId)
            storage.completeChild()
            val agents = WakeupTestAgents(StoredAgent(childId, parentId, parentId)) { id ->
                storage.takeIf { id == childId }
            }
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(onWakeup = { wakeups += it }).use { store ->
                val submission = AgentControlSubmission(agents, store)
                val event = terminalEvent(Status.Disconnected)
                val control = terminalControl(childId, event)
                assertEquals(ControlAdmission.Accepted, submission.submitControl(childId, control, ControlDeduplicationScope.System))
                assertFailsWith<IllegalArgumentException> {
                    submission.submitControl(missingId, terminalControl(missingId, event), ControlDeduplicationScope.System)
                }
                assertEquals(listOf(control), store.listControlsWithVersion(childId).commands)
                assertEquals(listOf(childId), wakeups)
                assertTrue(store.listControlsWithVersion(missingId).commands.isEmpty())
            }
        }
    }

    test("admitVerifiedControl skips getAgentRecord while preserving checkAdmission, observation stripping, and observeEnqueue") {
        runTest {
            val agentId = AgentId(9)
            var admissionChecks = 0
            var allowAdmission = true
            val agents = object : AgentReadService {
                override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? =
                    error("admitVerifiedControl must not call getAgentRecord for $agentId")

                override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? = error("Unexpected CWD read")
                override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? = error("Unexpected storage read")
            }
            InMemoryTurnStore().use { store ->
                val submission = AgentControlSubmission(agents, store) {
                    admissionChecks++
                    check(allowAdmission) { "admission blocked" }
                }
                val observed = mutableListOf<TurnControl>()
                submission.observeEnqueue = ControlEnqueueObserver { command, write ->
                    observed += command
                    write(command.withQueueObservation("server-trace", 42L))
                }

                val dirty = TurnControl.Resume(
                    commandId = "verified-1",
                    targetEpoch = RevertClock(3L),
                    traceparent = "untrusted-caller-trace",
                    enqueuedAtEpochMs = 999L,
                )
                assertEquals(ControlAdmission.Accepted, submission.admitVerifiedControl(agentId, dirty))
                assertEquals(1, admissionChecks)
                val seenByObserver = assertIs<TurnControl.Resume>(observed.single())
                assertNull(seenByObserver.traceparent)
                assertNull(seenByObserver.enqueuedAtEpochMs)
                val stored = assertIs<TurnControl.Resume>(store.listControlsWithVersion(agentId).commands.single())
                assertEquals("server-trace", stored.traceparent)
                assertEquals(42L, stored.enqueuedAtEpochMs)

                // System scope is isolated from Client scope even with the same commandId.
                assertEquals(
                    ControlAdmission.Accepted,
                    submission.admitVerifiedControl(agentId, TurnControl.Compact("verified-1", RevertClock(3L)), ControlDeduplicationScope.System),
                )
                assertEquals(2, admissionChecks)

                allowAdmission = false
                assertFailsWith<IllegalStateException> {
                    submission.admitVerifiedControl(agentId, TurnControl.Resume("blocked"))
                }
                assertEquals(3, admissionChecks)
                assertEquals(2, store.listControlsWithVersion(agentId).commands.size)
            }
        }
    }

    test("user input and ledger Owner controls share the FIFO without writing history") {
        runTest {
            val agentId = AgentId(1)
            val childId = AgentId(2)
            val missingId = AgentId(3)
            val storage = InMemoryKodexAgentStorage.empty(agentId)
            val head = storage.currentHead()
            val agents = WakeupTestAgents(rootAgent(agentId)) { id -> storage.takeIf { id == agentId } }
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(nowMs = { 1_000L }, onWakeup = { wakeups += it }).use { store ->
                val controls = AgentControlSubmission(agents, store)
                val content = listOf(ContentItem.InputText("queued"))
                assertFailsWith<IllegalArgumentException> { controls.submitSteer(missingId, StableUserMessage(content)) }
                controls.submitSteer(agentId, StableUserMessage(content))
                val schedule = ownerControl(agentId, DynamicEventId.Fired(7L, 1L).encode(), head.revertClock, StableScheduleEvent(7L, "nightly"))
                val completion = completionControl(agentId, childId, head.revertClock)
                for (control in listOf(schedule, completion)) {
                    assertEquals(
                        ControlAdmission.Accepted,
                        controls.submitControl(agentId, control, ControlDeduplicationScope.System),
                    )
                }

                val steers = store.listControlsWithVersion(agentId).commands.map { assertIs<TurnControl.Steer>(it) }
                assertEquals(listOf(StableUserMessage(content)), steers.first().events)
                assertNull(steers.first().sourceEventId)
                assertNull(steers.first().ownerAgentId)
                assertEquals(listOf(schedule, completion), steers.drop(1))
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

    fun deleteChild(id: AgentId) {
        records.remove(id)
    }

    override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = records[agentId]
    override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? = error("Unexpected CWD read for $agentId")
    override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? = readStorage(agentId)
}

private suspend fun InMemoryKodexAgentStorage.completeChild() {
    val frontier = currentMainTrackFrontier()
    commitIfAt(
        frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
        listOf(StableAgentCompleted(AgentCompletionOutcome.Success)),
    )
}

private fun rootAgent(id: AgentId) = StoredAgent(id, id, parentAgentId = null)

private fun userMessage(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private fun ownerControl(owner: AgentId, source: String, epoch: RevertClock?, body: AgentCommit.Steerable) =
    TurnControl.Steer(
        commandId = ownerEventCommandId(source, owner),
        targetEpoch = epoch,
        events = listOf(body),
        sourceEventId = source,
        ownerAgentId = owner,
    )

private fun completionControl(owner: AgentId, child: AgentId, epoch: RevertClock): TurnControl.Steer {
    val address = DynamicEventId.Completed(child).encode()
    return ownerControl(owner, "completion-commit:1", epoch, StableSubagentCompletedEvent(child, completionEventId = address))
}

private fun terminalControl(owner: AgentId, body: StableTerminalExitedEvent) =
    ownerControl(owner, DynamicEventId.Exited(requireNotNull(body.terminalId)).encode(), null, body)

private fun terminalEvent(status: Status, exitCode: Int? = null) = StableTerminalExitedEvent(
    terminalId = EnvironmentTerminalRef.random(),
    name = "Run test",
    command = "test-command",
    status = status,
    exitCode = exitCode,
)
