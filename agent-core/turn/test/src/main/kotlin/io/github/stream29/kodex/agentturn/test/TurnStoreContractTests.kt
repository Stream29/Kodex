package io.github.stream29.kodex.agentturn.test

import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ParkedStopLeasePrefix
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryStatus
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.contract.TurnWorkBoundary
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun steer(id: String, revertClock: RevertClock? = null, text: String = id): TurnControl.Steer =
    TurnControl.Steer(id, revertClock, listOf(StableUserMessage(content = listOf(ContentItem.InputText(text)))))

private fun progressNote(id: String, revertClock: RevertClock = RevertClock(0), message: String = id): TurnControl.ProgressNote =
    TurnControl.ProgressNote(id, revertClock, message)

private suspend fun TurnStore.ackHead(agent: AgentId, lease: TurnLeaseId): TurnControl {
    val snapshot = listRawControlsWithVersion(agent)
    val head = assertIs<QueuedControlEntry.Valid>(snapshot.entries.first())
    assertTrue(ackControl(agent, lease, head.rawToken, expectedVersion = snapshot.version, expectedIndex = head.index))
    return head.control
}

private suspend fun <T, R> Flow<T>.observe(block: suspend (Channel<T>) -> R): R = coroutineScope {
    val updates = Channel<T>(Channel.UNLIMITED)
    // Forward synchronous store publications inline before the mutating operation returns.
    val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { collect { updates.send(it) } }
    try {
        withTimeout(5_000L) { block(updates) }
    } finally {
        collector.cancel()
    }
}

/** Backend-independent scenarios; timed cases advance the store's clock through the fixture. */
public object TurnStoreContractTests {
    public suspend fun testActiveAgentInvalidations(store: TurnStore) {
        val agent = AgentId(121)
        val lease = TurnLeaseId("active")
        store.activeAgentInvalidations().observe { updates ->
            updates.receive()
            store.startTurn(agent, lease, verifyBeforeStart = {})
            updates.receive()
            assertEquals(setOf(agent), store.listActiveAgents())
            assertTrue(store.finishTurnIfIdle(agent, lease, store.listRawControlsWithVersion(agent).version))
            updates.receive()
            assertTrue(store.listActiveAgents().isEmpty())

            val next = TurnLeaseId("busy")
            store.startTurn(agent, next, verifyBeforeStart = {})
            updates.receive()
            store.heartbeatTurn(agent, next)
            val active = TurnState.Active(next)
            assertTrue(store.transitionTurnState(agent, active, active.copy(turnClock = TurnClock(1), phase = TurnPhase.ExecuteTool)))
            val beforeEnqueueVersion = store.listRawControlsWithVersion(agent).version
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("pending")))
            assertFalse(store.finishTurnIfIdle(agent, next, beforeEnqueueVersion))
            assertEquals(StopResult.Requested, store.signalCancel(agent, next))
            assertEquals(setOf(agent), store.listActiveAgents())
            assertTrue(updates.tryReceive().isFailure, "the same lease is still active")
            assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, next, stopSettled = true))
            updates.receive()
            assertTrue(store.listActiveAgents().isEmpty())
        }
    }

    public suspend fun testActiveAgentEviction(store: TurnStore, advanceMs: suspend (Long) -> Unit) {
        val agents = setOf(AgentId(122), AgentId(123))
        store.activeAgentInvalidations().observe { updates ->
            updates.receive()
            val leases = agents.map { agent ->
                val lease = store.startTurn(agent, TurnLeaseId("lost-${agent.value}"), verifyBeforeStart = {})
                updates.receive()
                lease
            }
            advanceMs(leases.maxOf { it.ttlMs })
            assertTrue(store.listActiveAgents().isEmpty())
            val claims = store.claimExpiredWatchdog()
            assertEquals(agents, claims.map { it.agentId }.toSet())
            updates.receive()
            while (updates.tryReceive().isSuccess) {
                // Drain eviction notifications before observing the watchdog reclaim.
            }
            advanceMs(claims.maxOf { it.expectedDeadlineMs } - leases.maxOf { it.deadlineEpochMs })
            val reclaimed = store.claimExpiredWatchdog()
            assertEquals(agents, reclaimed.map { it.agentId }.toSet())
            assertTrue(store.listActiveAgents().isEmpty())
            assertTrue(updates.tryReceive().isFailure, "reclaim is not a second eviction")
        }
    }

    public suspend fun testSlowActiveAgentCollector(store: TurnStore): Unit = withTimeout(5_000L) {
        val agent = AgentId(124)
        val first = TurnLeaseId("first")
        var started = false
        var released = false
        store.activeAgentInvalidations().first {
            if (!started) {
                store.startTurn(agent, first, verifyBeforeStart = {})
                started = true
            } else if (!released) {
                assertEquals(setOf(agent), store.listActiveAgents())
                // Keep the collector busy while a burst ends in the opposite state.
                assertTrue(store.finishTurnIfIdle(agent, first, store.listRawControlsWithVersion(agent).version))
                store.startTurn(agent, TurnLeaseId("second"), verifyBeforeStart = {})
                store.releaseAndWake(agent, TurnLeaseId("second"))
                released = true
            } else {
                return@first store.listActiveAgents().isEmpty()
            }
            false
        }
    }

    public suspend fun testAdmissionFingerprint(store: TurnStore) {
        val agent = AgentId(101)
        val otherAgent = AgentId(102)
        val command = steer("message", RevertClock(4)).copy(traceparent = "first", enqueuedAtEpochMs = 10L)
        val retry = command.copy(traceparent = "retry", enqueuedAtEpochMs = 20L)
        val otherPayload = steer(command.commandId, command.targetRevertClock, text = "different")
        val initial = store.listControlsWithVersion(agent)
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, command))
        assertTrue(store.hasControlAdmission(agent, retry, ControlDeduplicationScope.Client))
        assertFalse(store.hasControlAdmission(agent, retry, ControlDeduplicationScope.System))
        assertFalse(store.hasControlAdmission(otherAgent, retry, ControlDeduplicationScope.Client))
        assertFalse(store.hasControlAdmission(agent, otherPayload, ControlDeduplicationScope.Client))
        val queued = ControlsSnapshot(initial.version + 1, listOf(command))
        assertEquals(queued, store.listControlsWithVersion(agent))
        assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, retry))
        assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, otherPayload))
        assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, command.copy(targetRevertClock = null)))
        assertEquals(queued, store.listControlsWithVersion(agent), "a retry must retain the first observation")
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(otherAgent, otherPayload))

        val lease = store.startTurn(agent, TurnLeaseId("admission"), verifyBeforeStart = {}).leaseId
        assertEquals(command, store.ackHead(agent, lease))
        val empty = ControlsSnapshot(queued.version + 1, emptyList())
        assertTrue(store.hasControlAdmission(agent, retry, ControlDeduplicationScope.Client))
        assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, retry))
        assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, otherPayload))
        assertEquals(empty, store.listControlsWithVersion(agent), "admission survives ack but never restores work")
        assertTrue(store.finishTurnIfIdle(agent, lease, empty.version))

        // TurnControl.ProgressNote shares canonical identity deduplication semantics.
        val noteAgent = AgentId(1020)
        val note = progressNote("pn-cmd", RevertClock(3), "step done").copy(traceparent = "tp-1", enqueuedAtEpochMs = 10L)
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(noteAgent, note))
        assertEquals(
            ControlAdmission.AlreadyAccepted,
            store.enqueueControl(noteAgent, note.copy(traceparent = "tp-2", enqueuedAtEpochMs = 20L)),
        )
        assertEquals(
            ControlAdmission.PayloadConflict,
            store.enqueueControl(noteAgent, note.copy(message = "changed")),
        )
        assertEquals(
            ControlAdmission.PayloadConflict,
            store.enqueueControl(noteAgent, note.copy(targetRevertClock = RevertClock(4))),
        )

        // Same (agentId, commandId) is admitted independently across Client and System scopes.
        val scopedAgent = AgentId(1021)
        val sharedClient = steer("shared-scope-cmd", RevertClock(5), text = "client-payload")
        val sharedSystem = TurnControl.Resume(sharedClient.commandId, RevertClock(5))
        assertEquals(
            ControlAdmission.Accepted,
            store.enqueueControl(scopedAgent, sharedClient, ControlDeduplicationScope.Client),
        )
        assertEquals(
            ControlAdmission.Accepted,
            store.enqueueControl(scopedAgent, sharedSystem, ControlDeduplicationScope.System),
        )
        assertTrue(store.hasControlAdmission(scopedAgent, sharedSystem, ControlDeduplicationScope.System))
        assertFalse(store.hasControlAdmission(scopedAgent, sharedClient, ControlDeduplicationScope.System))
        assertEquals(
            ControlAdmission.AlreadyAccepted,
            store.enqueueControl(scopedAgent, sharedClient.copy(traceparent = "tp"), ControlDeduplicationScope.Client),
        )
        assertEquals(
            ControlAdmission.PayloadConflict,
            store.enqueueControl(scopedAgent, sharedSystem, ControlDeduplicationScope.Client),
        )
        assertEquals(
            ControlAdmission.AlreadyAccepted,
            store.enqueueControl(scopedAgent, sharedSystem.copy(traceparent = "tp"), ControlDeduplicationScope.System),
        )
        assertEquals(
            ControlAdmission.PayloadConflict,
            store.enqueueControl(scopedAgent, sharedClient, ControlDeduplicationScope.System),
        )
        assertEquals(listOf(sharedClient, sharedSystem), store.listControlsWithVersion(scopedAgent).commands)
    }

    public suspend fun testDeduplicationExpires(
        store: TurnStore,
        dedupTtlMs: Long,
        advanceDedupMs: suspend (Long) -> Unit,
    ) {
        val agent = AgentId(103)
        val first = steer("expiring")
        val replacement = steer(first.commandId, text = "new after the window")
        val lease = store.startTurn(agent, TurnLeaseId("dedup"), verifyBeforeStart = {}).leaseId
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, first))
        assertEquals(first, store.ackHead(agent, lease))
        assertTrue(store.finishTurnIfIdle(agent, lease, store.listRawControlsWithVersion(agent).version))
        val empty = store.listControlsWithVersion(agent)
        assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, replacement))
        advanceDedupMs(dedupTtlMs / 2)
        assertTrue(store.hasControlAdmission(agent, first, ControlDeduplicationScope.Client))
        advanceDedupMs(dedupTtlMs - dedupTtlMs / 2 + 1)
        assertFalse(store.hasControlAdmission(agent, first, ControlDeduplicationScope.Client))
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, replacement))
        assertEquals(ControlsSnapshot(empty.version + 1, listOf(replacement)), store.listControlsWithVersion(agent))

        // Unseen commands past notAfterMs return WindowExpired without recording a fingerprint or queueing work.
        val windowAgent = AgentId(1030)
        val windowNow = store.currentTimeMs()
        val beforeWindow = store.listControlsWithVersion(windowAgent)
        val unseenExpired = steer("window-unseen", text = "too-late")
        assertEquals(
            ControlAdmission.WindowExpired,
            store.enqueueControl(windowAgent, unseenExpired, ControlDeduplicationScope.System, notAfterMs = windowNow - 1L),
        )
        assertEquals(beforeWindow, store.listControlsWithVersion(windowAgent))
        val unseenLater = steer(unseenExpired.commandId, text = "different-payload-within-window")
        assertEquals(
            ControlAdmission.Accepted,
            store.enqueueControl(windowAgent, unseenLater, ControlDeduplicationScope.System, notAfterMs = windowNow),
        )
        assertEquals(
            ControlsSnapshot(beforeWindow.version + 1, listOf(unseenLater)),
            store.listControlsWithVersion(windowAgent),
        )

        // Already-admitted commands check fingerprint before notAfterMs even after the admission window passes.
        val admittedCmd = steer("window-admitted", text = "admitted-once")
        val deadline = windowNow + (dedupTtlMs / 4L).coerceAtLeast(1L)
        assertEquals(
            ControlAdmission.Accepted,
            store.enqueueControl(windowAgent, admittedCmd, ControlDeduplicationScope.System, notAfterMs = deadline),
        )
        val afterAdmitted = store.listControlsWithVersion(windowAgent)
        advanceDedupMs((dedupTtlMs / 2L).coerceAtLeast(2L))
        assertEquals(
            ControlAdmission.AlreadyAccepted,
            store.enqueueControl(
                windowAgent,
                admittedCmd.copy(traceparent = "late-retry"),
                ControlDeduplicationScope.System,
                notAfterMs = deadline,
            ),
        )
        assertEquals(
            ControlAdmission.PayloadConflict,
            store.enqueueControl(
                windowAgent,
                steer(admittedCmd.commandId, text = "conflicting-late-retry"),
                ControlDeduplicationScope.System,
                notAfterMs = deadline,
            ),
        )
        assertEquals(afterAdmitted, store.listControlsWithVersion(windowAgent))
    }

    public suspend fun testVersionedAckCas(store: TurnStore): Unit = coroutineScope {
        val agent = AgentId(104)
        val first = TurnControl.Resume("first")
        val second = progressNote("second", RevertClock(0), "mid")
        val third = TurnControl.Resume("third")
        val lease = store.startTurn(agent, TurnLeaseId("owner"), verifyBeforeStart = {}).leaseId
        store.enqueueControl(agent, first)
        val staleSnap = store.listRawControlsWithVersion(agent)
        val staleEntry = assertIs<QueuedControlEntry.Valid>(staleSnap.entries.single())
        store.enqueueControl(agent, second)
        store.enqueueControl(agent, third)
        assertFalse(store.finishTurnIfIdle(agent, lease, staleSnap.version))
        assertEquals(TurnState.Active(lease), store.getTurnState(agent))
        assertFalse(
            store.ackControl(agent, lease, staleEntry.rawToken, expectedVersion = staleSnap.version, expectedIndex = staleEntry.index),
            "enqueue invalidates even an unchanged head",
        )
        val currentSnap = store.listRawControlsWithVersion(agent)
        val middleEntry = assertIs<QueuedControlEntry.Valid>(currentSnap.entries[1])
        assertEquals(second, middleEntry.control)
        assertFailsWith<TurnInvalidException> {
            store.ackControl(agent, TurnLeaseId("other"), middleEntry.rawToken, currentSnap.version, middleEntry.index)
        }
        assertFalse(store.ackControl(agent, lease, middleEntry.rawToken, currentSnap.version, expectedIndex = 0))
        assertFalse(store.ackControl(agent, lease, "wrong-token", currentSnap.version, middleEntry.index))

        // Arbitrary-index atomic CAS: remove index 1 concurrently; only one contender wins, leaving [first, third].
        val contenders = List(2) {
            async { store.ackControl(agent, lease, middleEntry.rawToken, currentSnap.version, middleEntry.index) }
        }
        assertEquals(1, contenders.count { it.await() }, "only the successful ack removes the entry")
        assertEquals(ControlsSnapshot(currentSnap.version + 1, listOf(first, third)), store.listControlsWithVersion(agent))

        val afterMiddle = store.listRawControlsWithVersion(agent)
        val headEntry = assertIs<QueuedControlEntry.Valid>(afterMiddle.entries[0])
        assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, lease))
        assertFailsWith<TurnInvalidException> { store.releaseAndWake(agent, lease) }
        assertFailsWith<TurnInvalidException> {
            store.ackControl(agent, lease, headEntry.rawToken, afterMiddle.version, headEntry.index)
        }
        val replacement = store.startTurn(agent, TurnLeaseId("replacement"), verifyBeforeStart = {}).leaseId
        assertEquals(first, store.ackHead(agent, replacement))
        assertEquals(third, store.ackHead(agent, replacement))
        val emptySnap = store.listRawControlsWithVersion(agent)
        assertTrue(emptySnap.entries.isEmpty())
        assertTrue(store.finishTurnIfIdle(agent, replacement, emptySnap.version))
    }

    public suspend fun testVersionFencedIdleParkAndParkedStop(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
        consumeWakeups: (suspend () -> List<AgentId>)? = null,
    ) {
        val agent = AgentId(105)
        consumeWakeups?.invoke()
        val deferredNote = progressNote("deferred-pn", RevertClock(2), "waiting on terminal")
        val lease = store.startTurn(agent, TurnLeaseId("park-with-deferred"), verifyBeforeStart = {}).leaseId
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, deferredNote))
        val snapshot = store.listRawControlsWithVersion(agent)
        // Stale version fails without releasing lease.
        assertFalse(store.finishTurnIfIdle(agent, lease, snapshot.version - 1))
        assertEquals(TurnState.Active(lease), store.getTurnState(agent))
        // Matching version releases cleanly EVEN WITH deferred ProgressNote still queued,
        // without re-arming Watchdog or emitting a wakeup.
        assertTrue(store.finishTurnIfIdle(agent, lease, snapshot.version))
        assertEquals(TurnState.NotActive, store.getTurnState(agent))
        assertEquals(listOf(deferredNote), store.listControlsWithVersion(agent).commands)
        if (consumeWakeups != null) {
            assertTrue(consumeWakeups().isEmpty(), "finishTurnIfIdle must not emit wakeup when parking with deferred controls")
        }
        advanceMs(15_000L)
        assertTrue(
            store.claimExpiredWatchdog().none { it.agentId == agent },
            "finishTurnIfIdle must not re-arm Watchdog for deferred controls",
        )

        // acquireParkedStopLease without expectedControlsVersion still rejects non-empty queue.
        assertNull(store.acquireParkedStopLease(agent, TurnLeaseId("${ParkedStopLeasePrefix}no-ver"), verifyBeforeStart = {}))
        // acquireParkedStopLease with stale version rejects.
        assertNull(store.acquireParkedStopLease(agent, TurnLeaseId("${ParkedStopLeasePrefix}stale-ver"), snapshot.version - 1, verifyBeforeStart = {}))
        // acquireParkedStopLease with exact expectedControlsVersion succeeds even with deferred ProgressNote queued.
        val parkedLeaseId = TurnLeaseId("${ParkedStopLeasePrefix}exact-ver")
        val parkedLease = assertNotNull(store.acquireParkedStopLease(agent, parkedLeaseId, snapshot.version, verifyBeforeStart = {}))
        val noteEntry = assertIs<QueuedControlEntry.Valid>(snapshot.entries.single())
        assertTrue(store.ackControl(agent, parkedLease.leaseId, noteEntry.rawToken))
        assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, parkedLease.leaseId))
        assertTrue(store.listControlsWithVersion(agent).commands.isEmpty())
        if (consumeWakeups != null) {
            assertTrue(consumeWakeups().isEmpty())
        }
    }

    public suspend fun testPureStop(store: TurnStore) {
        val agent = AgentId(106)
        val lease = TurnLeaseId("stop-me")
        val first = TurnControl.Resume("first")
        val unconsumed = steer("next")
        assertEquals(StopResult.NoActiveLease, store.signalCancel(agent, null))
        store.startTurn(agent, lease, verifyBeforeStart = {})
        store.enqueueControl(agent, first)
        store.enqueueControl(agent, unconsumed)
        assertEquals(first, store.ackHead(agent, lease))
        val queued = store.listControlsWithVersion(agent)
        store.subscribeTurnState(agent).observe { updates ->
            assertEquals(TurnState.Active(lease), updates.receive())
            assertEquals(StopResult.LeaseChanged, store.signalCancel(agent, null))
            assertEquals(StopResult.LeaseChanged, store.signalCancel(agent, TurnLeaseId("stale")))
            assertEquals(StopResult.Requested, store.signalCancel(agent, lease))
            assertEquals(TurnState.Active(lease, phase = TurnPhase.Cancelling()), updates.receive())
            assertEquals(StopResult.AlreadyRequested, store.signalCancel(agent, lease))
            assertEquals(queued, store.listControlsWithVersion(agent))
            assertFailsWith<TurnCancellingException> { store.finishTurnIfIdle(agent, lease, queued.version) }
            assertFailsWith<TurnCancellingException> { store.releaseAndWake(agent, lease, stopSettled = false) }
            assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, lease, stopSettled = true))
            assertEquals(TurnState.NotActive, updates.receive())
        }
        assertEquals(queued, store.listControlsWithVersion(agent))
        val replacement = store.startTurn(agent, TurnLeaseId("after-stop"), verifyBeforeStart = {}).leaseId
        assertEquals(StopResult.LeaseChanged, store.signalCancel(agent, lease))
        assertEquals(unconsumed, store.ackHead(agent, replacement), "only the command not removed before Stop is left")
        assertTrue(store.finishTurnIfIdle(agent, replacement, store.listRawControlsWithVersion(agent).version))
    }

    public suspend fun testParkedStopLeaseAcquisitionAndContention(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    ) {
        val idleAgent = AgentId(130)
        assertFailsWith<IllegalArgumentException> {
            store.acquireParkedStopLease(idleAgent, TurnLeaseId("regular-lease"), verifyBeforeStart = {})
        }
        assertFailsWith<IllegalArgumentException> {
            store.acquireParkedStopLease(idleAgent, TurnLeaseId("parked-stop"), verifyBeforeStart = {})
        }
        assertFailsWith<IllegalArgumentException> {
            store.acquireParkedStopLease(idleAgent, TurnLeaseId("x-${ParkedStopLeasePrefix}1"), verifyBeforeStart = {})
        }

        val parkedLeaseId = TurnLeaseId("${ParkedStopLeasePrefix}idle-1")
        val expectedState = TurnState.Active(leaseId = parkedLeaseId, turnClock = null, phase = TurnPhase.Running)

        store.activeAgentInvalidations().observe { activeUpdates ->
            activeUpdates.receive()
            store.subscribeTurnState(idleAgent).observe { stateUpdates ->
                assertEquals(TurnState.NotActive, stateUpdates.receive())
                val lease = assertNotNull(store.acquireParkedStopLease(idleAgent, parkedLeaseId, verifyBeforeStart = {}))
                assertEquals(parkedLeaseId, lease.leaseId)
                assertTrue(lease.ttlMs > 0L)
                assertEquals(expectedState, store.getTurnState(idleAgent))
                assertEquals(expectedState, stateUpdates.receive())
                activeUpdates.receive()
                assertTrue(idleAgent in store.listActiveAgents())

                assertNull(store.acquireParkedStopLease(idleAgent, TurnLeaseId("${ParkedStopLeasePrefix}contender"), verifyBeforeStart = {}))
                assertFailsWith<TurnAlreadyActiveException> {
                    store.startTurn(idleAgent, TurnLeaseId("worker-contender"), verifyBeforeStart = {})
                }

                assertEquals(TurnReleasePhase.Active, store.releaseAndWake(idleAgent, parkedLeaseId))
                assertEquals(TurnState.NotActive, stateUpdates.receive())
                activeUpdates.receive()
                assertEquals(TurnState.NotActive, store.getTurnState(idleAgent))
                assertFalse(idleAgent in store.listActiveAgents())
            }
        }
        assertEquals(TurnRecoveryStatus(null, null, false), store.inspectTurnRecoveryState(idleAgent))
        advanceMs(10_000L)
        assertTrue(store.claimExpiredWatchdog().isEmpty(), "idle parked-stop release must disarm Watchdog")

        // Active regular lease blocks acquireParkedStopLease.
        val activeAgent = AgentId(131)
        val regularLease = store.startTurn(activeAgent, TurnLeaseId("regular-active"), verifyBeforeStart = {}).leaseId
        assertNull(store.acquireParkedStopLease(activeAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-active"), verifyBeforeStart = {}))
        assertEquals(TurnState.Active(regularLease), store.getTurnState(activeAgent))
        assertTrue(store.finishTurnIfIdle(activeAgent, regularLease, store.listRawControlsWithVersion(activeAgent).version))

        // Non-empty control queue blocks acquireParkedStopLease.
        val queuedAgent = AgentId(132)
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(queuedAgent, steer("queued-control")))
        assertNull(store.acquireParkedStopLease(queuedAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-queue"), verifyBeforeStart = {}))
        assertEquals(TurnState.NotActive, store.getTurnState(queuedAgent))
        val drainLease = store.startTurn(queuedAgent, TurnLeaseId("drain-queue"), verifyBeforeStart = {}).leaseId
        assertEquals(steer("queued-control"), store.ackHead(queuedAgent, drainLease))
        assertTrue(store.finishTurnIfIdle(queuedAgent, drainLease, store.listRawControlsWithVersion(queuedAgent).version))

        // Retained expired state and active Watchdog claim both block acquireParkedStopLease.
        val retainedAgent = AgentId(133)
        val expiredLease = store.startTurn(retainedAgent, TurnLeaseId("expired-regular"), verifyBeforeStart = {})
        advanceMs(expiredLease.ttlMs + 1L)
        assertEquals(TurnState.NotActive, store.getTurnState(retainedAgent))
        assertNotNull(store.inspectTurnRecoveryState(retainedAgent).retainedState)
        assertNull(store.acquireParkedStopLease(retainedAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-retained"), verifyBeforeStart = {}))

        val claimed = store.claimExpiredWatchdog().single { it.agentId == retainedAgent }
        assertTrue(store.inspectTurnRecoveryState(retainedAgent).hasActiveClaim)
        assertNull(store.acquireParkedStopLease(retainedAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-claim"), verifyBeforeStart = {}))
        assertTrue(store.removeWatchdogIfClaimed(claimed))

        // Handed-off historical cancellation (retainedState only, empty queue, no claim) must not be taken over.
        val stoppedAgent = AgentId(134)
        val stoppedLease = store.startTurn(stoppedAgent, TurnLeaseId("historical-stop"), verifyBeforeStart = {})
        assertEquals(StopResult.Requested, store.signalCancel(stoppedAgent, stoppedLease.leaseId))
        advanceMs(stoppedLease.ttlMs + 1L)
        val stoppedClaim = store.claimExpiredWatchdog().single { it.agentId == stoppedAgent }
        assertTrue(store.wakeWatchdogWorkIfClaimed(stoppedClaim))
        val beforeTakeover = store.inspectTurnRecoveryState(stoppedAgent)
        assertNull(beforeTakeover.liveTurn)
        assertFalse(beforeTakeover.hasActiveClaim)
        assertNotNull(beforeTakeover.retainedState)
        assertTrue(store.listControlsWithVersion(stoppedAgent).commands.isEmpty())
        assertNull(store.acquireParkedStopLease(stoppedAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-stopped"), verifyBeforeStart = {}))
        assertEquals(beforeTakeover.retainedState, store.inspectTurnRecoveryState(stoppedAgent).retainedState)
        val takeoverLease = store.startTurn(stoppedAgent, TurnLeaseId("takeover-stop"), verifyBeforeStart = {}).leaseId
        assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(stoppedAgent, takeoverLease, stopSettled = true))

        // Active Watchdog claim alone (no live turn, no retained state, empty queue) blocks acquireParkedStopLease.
        val claimOnlyAgent = AgentId(135)
        val seedLease = store.startTurn(claimOnlyAgent, TurnLeaseId("seed-idle-wake"), verifyBeforeStart = {}).leaseId
        assertEquals(TurnReleasePhase.Active, store.releaseAndWake(claimOnlyAgent, seedLease, wakeEvenIfIdle = true))
        advanceMs(10_000L)
        val claimOnly = store.claimExpiredWatchdog().single { it.agentId == claimOnlyAgent }
        assertEquals(TurnRecoveryStatus(null, null, true), store.inspectTurnRecoveryState(claimOnlyAgent))
        assertTrue(store.listControlsWithVersion(claimOnlyAgent).commands.isEmpty())
        assertNull(store.acquireParkedStopLease(claimOnlyAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-claim-only"), verifyBeforeStart = {}))
        assertTrue(store.removeWatchdogIfClaimed(claimOnly))

        val cleanLease = TurnLeaseId("${ParkedStopLeasePrefix}after-clean")
        assertNotNull(store.acquireParkedStopLease(claimOnlyAgent, cleanLease, verifyBeforeStart = {}))
        assertEquals(TurnReleasePhase.Active, store.releaseAndWake(claimOnlyAgent, cleanLease))
    }

    public suspend fun testParkedStopLeaseRejectsSignalCancelAndReleases(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
        consumeWakeups: (suspend () -> List<AgentId>)? = null,
    ) {
        val agent = AgentId(136)
        val leaseId = TurnLeaseId("${ParkedStopLeasePrefix}cancel-guard")
        val expectedState = TurnState.Active(leaseId = leaseId, turnClock = null, phase = TurnPhase.Running)
        val queued = steer("arrived-during-parked-stop")

        consumeWakeups?.invoke()
        store.subscribeTurnState(agent).observe { updates ->
            assertEquals(TurnState.NotActive, updates.receive())
            assertNotNull(store.acquireParkedStopLease(agent, leaseId, verifyBeforeStart = {}))
            assertEquals(expectedState, updates.receive())

            // Concurrent Stop/Throw calls must never rewrite a parked-stop lease to Cancelling.
            assertEquals(StopResult.LeaseChanged, store.signalCancel(agent, leaseId, TurnStopReason.Cancelled))
            assertEquals(StopResult.LeaseChanged, store.signalCancel(agent, leaseId, TurnStopReason.Failed("boom")))
            assertEquals(
                StopResult.LeaseChanged,
                store.signalCancel(agent, TurnLeaseId("other-lease"), TurnStopReason.Cancelled),
            )
            assertEquals(
                StopResult.LeaseChanged,
                store.signalCancel(agent, TurnLeaseId("${ParkedStopLeasePrefix}other"), TurnStopReason.Failed("boom")),
            )
            assertEquals(StopResult.LeaseChanged, store.signalCancel(agent, null, TurnStopReason.Cancelled))
            assertEquals(StopResult.LeaseChanged, store.signalCancel(agent, null, TurnStopReason.Failed("boom")))

            assertEquals(expectedState, store.getTurnState(agent))
            assertTrue(updates.tryReceive().isFailure, "rejected signalCancel must not change turn state")

            // Controls enqueued while holding the parked-stop lease wait for releaseAndWake to wake a worker.
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, queued))
            if (consumeWakeups != null) {
                assertTrue(consumeWakeups().isEmpty(), "enqueue during live parked-stop lease must not wake yet")
            }

            assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, leaseId))
            assertEquals(TurnState.NotActive, updates.receive())
        }

        if (consumeWakeups != null) {
            assertEquals(listOf(agent), consumeWakeups(), "releaseAndWake must wake controls enqueued during parked stop")
        }
        assertEquals(TurnRecoveryStatus(null, null, false), store.inspectTurnRecoveryState(agent))
        assertEquals(listOf(queued), store.listControlsWithVersion(agent).commands)

        // Verify Watchdog was re-armed for the remaining queued control.
        advanceMs(10_000L)
        val queuedOnly = store.claimExpiredWatchdog().single { it.agentId == agent }
        assertNull(queuedOnly.expiredTurn)
        assertTrue(store.wakeWatchdogWorkIfClaimed(queuedOnly))
        if (consumeWakeups != null) {
            assertEquals(listOf(agent), consumeWakeups())
        }
        val workerLease = store.startTurn(agent, TurnLeaseId("after-parked-stop"), verifyBeforeStart = {}).leaseId
        assertEquals(queued, store.ackHead(agent, workerLease))
        assertTrue(store.finishTurnIfIdle(agent, workerLease, store.listRawControlsWithVersion(agent).version))

        // Idle release must not wake and must disarm Watchdog.
        val idleLeaseId = TurnLeaseId("${ParkedStopLeasePrefix}idle-release")
        assertNotNull(store.acquireParkedStopLease(agent, idleLeaseId, verifyBeforeStart = {}))
        assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, idleLeaseId))
        if (consumeWakeups != null) {
            assertTrue(consumeWakeups().isEmpty(), "idle parked-stop release must not emit a wakeup")
        }
        advanceMs(10_000L)
        assertTrue(store.claimExpiredWatchdog().isEmpty(), "idle parked-stop release must not leave a Watchdog entry")
    }

    public suspend fun testParkedStopLeaseExpiryWatchdogCleanup(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
        consumeWakeups: (suspend () -> List<AgentId>)? = null,
    ) {
        consumeWakeups?.invoke()

        // Case 1: parked-stop lease expires with empty queue -> Watchdog claims and removes cleanly.
        val emptyAgent = AgentId(137)
        val emptyLeaseId = TurnLeaseId("${ParkedStopLeasePrefix}crash-empty")
        val expectedEmpty = TurnState.Active(leaseId = emptyLeaseId, turnClock = null, phase = TurnPhase.Running)
        val emptyClaimed = store.subscribeTurnState(emptyAgent).observe { updates ->
            assertEquals(TurnState.NotActive, updates.receive())
            val lease = assertNotNull(store.acquireParkedStopLease(emptyAgent, emptyLeaseId, verifyBeforeStart = {}))
            assertEquals(expectedEmpty, updates.receive())
            advanceMs(lease.ttlMs + 1L)
            assertEquals(TurnState.NotActive, store.getTurnState(emptyAgent))
            assertNull(store.acquireParkedStopLease(emptyAgent, TurnLeaseId("${ParkedStopLeasePrefix}unclaimed"), verifyBeforeStart = {}))
            val entry = store.claimExpiredWatchdog().single { it.agentId == emptyAgent }
            assertEquals(TurnState.NotActive, updates.receive())
            entry
        }
        assertEquals(expectedEmpty, emptyClaimed.expiredTurn)
        assertNull(emptyClaimed.expiredTurn?.turnClock)
        assertFalse(emptyClaimed.expiredTurn?.phase is TurnPhase.Cancelling)
        assertFalse(store.wakeWatchdogWorkIfClaimed(emptyClaimed))
        assertTrue(store.removeWatchdogIfClaimed(emptyClaimed))
        assertEquals(TurnRecoveryStatus(null, null, false), store.inspectTurnRecoveryState(emptyAgent))
        if (consumeWakeups != null) {
            assertTrue(consumeWakeups().isEmpty(), "empty expired parked-stop lease must not emit wakeups")
        }
        advanceMs(10_000L)
        assertTrue(store.claimExpiredWatchdog().isEmpty())
        val reopenedLeaseId = TurnLeaseId("${ParkedStopLeasePrefix}reopened")
        assertNotNull(store.acquireParkedStopLease(emptyAgent, reopenedLeaseId, verifyBeforeStart = {}))
        assertEquals(TurnReleasePhase.Active, store.releaseAndWake(emptyAgent, reopenedLeaseId))

        // Case 2: parked-stop lease expires with queued work -> Watchdog wakes without carrying over Cancelling.
        val busyAgent = AgentId(138)
        val busyLeaseId = TurnLeaseId("${ParkedStopLeasePrefix}crash-busy")
        val expectedBusy = TurnState.Active(leaseId = busyLeaseId, turnClock = null, phase = TurnPhase.Running)
        val queued = steer("arrived-before-parked-stop-crash")
        val busyLease = assertNotNull(store.acquireParkedStopLease(busyAgent, busyLeaseId, verifyBeforeStart = {}))
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(busyAgent, queued))
        if (consumeWakeups != null) {
            assertTrue(consumeWakeups().isEmpty())
        }
        advanceMs(busyLease.ttlMs + 1L)
        val busyClaimed = store.claimExpiredWatchdog().single { it.agentId == busyAgent }
        assertEquals(expectedBusy, busyClaimed.expiredTurn)
        assertNull(busyClaimed.expiredTurn?.turnClock)
        assertFalse(busyClaimed.expiredTurn?.phase is TurnPhase.Cancelling)
        assertFalse(store.removeWatchdogIfClaimed(busyClaimed), "non-empty queue cannot be disarmed without waking")
        assertTrue(store.wakeWatchdogWorkIfClaimed(busyClaimed))
        if (consumeWakeups != null) {
            assertEquals(listOf(busyAgent), consumeWakeups())
        }
        assertEquals(TurnRecoveryStatus(null, null, false), store.inspectTurnRecoveryState(busyAgent))

        val workerLease = store.startTurn(busyAgent, TurnLeaseId("worker-after-crash"), verifyBeforeStart = {}).leaseId
        assertEquals(
            TurnState.Active(workerLease, turnClock = null, phase = TurnPhase.Running),
            store.getTurnState(busyAgent),
        )
        assertEquals(queued, store.ackHead(busyAgent, workerLease))
        assertTrue(store.finishTurnIfIdle(busyAgent, workerLease, store.listRawControlsWithVersion(busyAgent).version))
    }

    public suspend fun testVersionedControls(store: TurnStore) {
        val agent = AgentId(107)
        val first = steer("first")
        val second = TurnControl.Resume("second")
        val lease = store.startTurn(agent, TurnLeaseId("versions"), verifyBeforeStart = {}).leaseId
        val previous = store.subscribeControls(agent).observe { updates ->
            val baseline = updates.receive()
            store.enqueueControl(agent, first)
            assertEquals(ControlsSnapshot(baseline.version + 1, listOf(first)), updates.receive())
            baseline
        }
        // Mutations between subscriptions can be detected even if the resulting contents repeat.
        store.enqueueControl(agent, second)
        for (control in listOf(first, second)) {
            assertEquals(control, store.ackHead(agent, lease))
        }
        val resynced = withTimeout(5_000L) { store.subscribeControls(agent).first() }
        assertEquals(previous.commands, resynced.commands)
        assertEquals(previous.version + 4, resynced.version)
        assertEquals(resynced, store.listControlsWithVersion(agent))
        assertTrue(store.finishTurnIfIdle(agent, lease, resynced.version))
    }

    public suspend fun testPruneControls(store: TurnStore) {
        val agent = AgentId(108)
        val clock = RevertClock(9_007_199_254_740_993L)
        val older = steer("older", RevertClock(clock.value - 1))
        val staleNote = progressNote("stale-pn", clock, "old step")
        val unscoped = TurnControl.Resume("unscoped")
        val targeted = TurnControl.Compact("targeted", clock, false)
        val newer = TurnControl.Resume("newer", RevertClock(clock.value + 1))
        val newerNote = progressNote("newer-pn", RevertClock(clock.value + 1), "new step")
        for (control in listOf(older, staleNote, unscoped, targeted, newer, newerNote)) store.enqueueControl(agent, control)
        store.subscribeControls(agent).observe { updates ->
            val before = updates.receive()
            assertEquals(listOf(older, staleNote, targeted), store.pruneControls(agent, clock))
            val after = ControlsSnapshot(before.version + 1, listOf(unscoped, newer, newerNote))
            assertEquals(after, updates.receive())
            assertEquals(emptyList(), store.pruneControls(agent, clock))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, older))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, staleNote))
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, older.copy(targetRevertClock = null)))
            assertEquals(after, store.listControlsWithVersion(agent))
        }
    }

    public suspend fun testTurnStateCas(store: TurnStore) {
        val agent = AgentId(109)
        val lease = TurnLeaseId("cas")
        val running = TurnState.Active(lease)
        val clock = TurnClock(17)
        val phase = TurnPhase.RequestLlm(TurnStream(RevertClock(3), clock, "stream-a", 4))
        val streaming = running.copy(turnClock = clock, phase = phase)
        val bigRevertClock = RevertClock(9_007_199_254_740_993L)
        val bigIndex = 9_007_199_254_740_995L
        val bigTail1 = 9_007_199_254_740_994L
        val bigTail2 = 9_007_199_254_740_992L
        assertFailsWith<IllegalArgumentException> {
            running.copy(workBoundary = TurnWorkBoundary(bigRevertClock, bigIndex))
        }
        store.subscribeTurnState(agent).observe { updates ->
            assertEquals(TurnState.NotActive, updates.receive())
            store.startTurn(agent, lease, verifyBeforeStart = {})
            assertEquals(running, updates.receive())
            assertTrue(store.transitionTurnState(agent, running, streaming))
            assertEquals(streaming, updates.receive())
            assertFalse(store.transitionTurnState(agent, running, running))
            assertFalse(store.transitionTurnState(agent, streaming, streaming.copy(leaseId = TurnLeaseId("wrong"))))
            assertFalse(store.transitionTurnState(agent, streaming, running))
            assertFalse(store.transitionTurnState(agent, streaming, running.copy(turnClock = TurnClock(18))))
            assertFalse(store.transitionTurnState(agent, streaming, running.copy(turnClock = clock, phase = TurnPhase.Cancelling())))
            val bounded = streaming.copy(workBoundary = TurnWorkBoundary(bigRevertClock, bigIndex))
            assertTrue(store.transitionTurnState(agent, streaming, bounded))
            assertEquals(bounded, updates.receive())
            assertFalse(store.transitionTurnState(agent, bounded, streaming))
            assertFalse(store.transitionTurnState(agent, bounded, bounded.copy(workBoundary = TurnWorkBoundary(RevertClock(bigRevertClock.value + 1), bigIndex))))
            assertFalse(store.transitionTurnState(agent, bounded, bounded.copy(workBoundary = TurnWorkBoundary(bigRevertClock, bigIndex + 1))))
            val reverted1 = bounded.copy(workBoundary = TurnWorkBoundary(bigRevertClock, bigIndex, bigTail1))
            assertTrue(store.transitionTurnState(agent, bounded, reverted1))
            assertEquals(reverted1, updates.receive())
            val reverted2 = reverted1.copy(workBoundary = TurnWorkBoundary(bigRevertClock, bigIndex, bigTail2))
            assertTrue(store.transitionTurnState(agent, reverted1, reverted2))
            assertEquals(reverted2, updates.receive())
            assertEquals(reverted2, store.getTurnState(agent))
            val tool = reverted2.copy(phase = TurnPhase.ExecuteTool)
            assertTrue(store.transitionTurnState(agent, reverted2, tool))
            assertEquals(tool, updates.receive())
            assertEquals(StopResult.Requested, store.signalCancel(agent, lease))
            val cancelling = tool.copy(phase = TurnPhase.Cancelling())
            assertEquals(cancelling, updates.receive())
            assertFalse(store.transitionTurnState(agent, tool, streaming))
            assertFalse(store.transitionTurnState(agent, cancelling, streaming))
            assertFailsWith<TurnCancellingException> { store.releaseAndWake(agent, lease, stopSettled = false) }
            assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, lease, stopSettled = true))
            assertEquals(TurnState.NotActive, updates.receive())
            assertFalse(store.transitionTurnState(agent, streaming, tool))
        }
        val nextLease = TurnLeaseId("cas-next")
        store.startTurn(agent, nextLease, verifyBeforeStart = {})
        assertEquals(TurnState.Active(nextLease), store.getTurnState(agent))
        assertTrue(store.finishTurnIfIdle(agent, nextLease, store.listRawControlsWithVersion(agent).version))
    }

    public suspend fun testHeadMerge(store: TurnStore) {
        val agent = AgentId(110)
        val oldClock = RevertClock(9_007_199_254_740_993L)
        val high = TimelineHead(oldClock, 90)
        val newer = TimelineHead(RevertClock(oldClock.value + 1), Long.MAX_VALUE - 1)
        val newest = newer.copy(headIndex = Long.MAX_VALUE)
        store.publishHead(agent, high)
        store.subscribeHead(agent).observe { updates ->
            assertEquals(high, updates.receive())
            store.publishHead(agent, high.copy(headIndex = 80))
            store.publishHead(agent, high)
            store.publishHead(agent, newer)
            assertEquals(newer, updates.receive(), "a newer revert clock takes precedence over index")
            store.publishHead(agent, high.copy(headIndex = 100))
            store.publishHead(agent, newest)
            assertEquals(newest, updates.receive())
        }
        store.publishHead(agent, high.copy(headIndex = 101))
        assertEquals(newest, withTimeout(5_000L) { store.subscribeHead(agent).first() })
    }

    public suspend fun testStartTurnAndHeartbeat(store: TurnStore, advanceMs: suspend (Long) -> Unit) {
        val agent = AgentId(113)
        val owner = TurnLeaseId("lease")
        val stranger = TurnLeaseId("stranger")
        assertEquals(TurnState.NotActive, store.getTurnState(agent))
        val initial = store.startTurn(agent, owner, verifyBeforeStart = {})
        assertFailsWith<TurnAlreadyActiveException> { store.startTurn(agent, stranger, verifyBeforeStart = {}) }
        assertFailsWith<TurnInvalidException> { store.heartbeatTurn(agent, stranger) }
        advanceMs(1L)
        val renewed = store.heartbeatTurn(agent, owner)
        assertEquals(initial.leaseId, renewed.leaseId)
        assertTrue(initial.ttlMs > 0L)
        assertEquals(initial.ttlMs, renewed.ttlMs)
        assertTrue(renewed.deadlineEpochMs > initial.deadlineEpochMs)
        assertEquals(TurnState.Active(owner), store.getTurnState(agent))
        assertTrue(store.finishTurnIfIdle(agent, owner, store.listRawControlsWithVersion(agent).version))
        assertEquals(TurnState.NotActive, store.getTurnState(agent))
        assertFailsWith<TurnInvalidException> { store.heartbeatTurn(agent, owner) }
    }

    public suspend fun testWatchdogRecovery(store: TurnStore, advanceMs: suspend (Long) -> Unit) {
        val agent = AgentId(114)
        val first = steer("waiting")
        val lease = store.startTurn(agent, TurnLeaseId("lost"), verifyBeforeStart = {})
        val running = TurnState.Active(lease.leaseId)
        store.enqueueControl(agent, first)
        val elapsed = lease.ttlMs / 2
        advanceMs(elapsed)
        val changed = running.copy(turnClock = TurnClock(40), phase = TurnPhase.Compacting)
        assertTrue(store.transitionTurnState(agent, running, changed))
        val before = store.listControlsWithVersion(agent)
        val claimed = store.subscribeTurnState(agent).observe { updates ->
            assertEquals(changed, updates.receive())
            advanceMs(lease.ttlMs - elapsed)
            val entry = store.claimExpiredWatchdog().single()
            assertEquals(changed, entry.expiredTurn, "state CAS does not renew the lease")
            assertEquals(TurnState.NotActive, updates.receive())
            entry
        }
        assertFalse(store.removeWatchdogIfClaimed(claimed), "a normal claim cannot park queued work")
        assertFailsWith<TurnRecoveryPendingException> {
            store.startTurn(agent, TurnLeaseId("blocked-during-claim"), verifyBeforeStart = {})
        }
        val recovery = TurnControl.Resume("recovery", RevertClock(1), interruptedAtIndex = 8)
        assertTrue(store.wakeWatchdogWorkIfClaimed(claimed, recovery))
        val after = ControlsSnapshot(before.version + 1, listOf(first, recovery))
        assertEquals(after, store.listControlsWithVersion(agent))
        // Atomic handoff cleared states and claims so stale claim cannot re-fire and a new worker can start immediately.
        assertFalse(store.wakeWatchdogWorkIfClaimed(claimed, recovery.copy(commandId = "covered")))
        assertEquals(after, store.listControlsWithVersion(agent))

        advanceMs(10_000L)
        assertFalse(store.discardWatchdogWorkIfClaimed(claimed), "handed-off claim is no longer active")
        val reclaimed = store.claimExpiredWatchdog().single()
        assertTrue(claimed.claimId != reclaimed.claimId)
        assertEquals(null, reclaimed.expiredTurn, "after handoff, queued-only watchdog reclaim has no expiredTurn")
        assertFalse(store.discardWatchdogWorkIfClaimed(claimed))
        assertTrue(store.discardWatchdogWorkIfClaimed(reclaimed))
        assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, first))
        assertEquals(ControlsSnapshot(after.version + 1, emptyList()), store.listControlsWithVersion(agent))
    }

    public suspend fun testStoppedWatchdogAndReadmission(store: TurnStore, advanceMs: suspend (Long) -> Unit) {
        val agent = AgentId(115)
        val lease = store.startTurn(agent, TurnLeaseId("stopped"), verifyBeforeStart = {})
        val state = TurnState.Active(lease.leaseId)
        val clock = TurnClock(Long.MAX_VALUE)
        val boundary = TurnWorkBoundary(
            revertClock = RevertClock(9_007_199_254_740_993L),
            mainTrackIndex = 9_007_199_254_740_995L,
            revertedHeadIndex = 9_007_199_254_740_994L,
        )
        assertTrue(store.transitionTurnState(agent, state, state.copy(turnClock = clock, workBoundary = boundary)))
        val reason = TurnStopReason.Failed("interrupted")
        assertEquals(StopResult.Requested, store.signalCancel(agent, lease.leaseId, reason))
        advanceMs(lease.ttlMs + 1)
        val stopped = store.claimExpiredWatchdog().single()
        val expected = state.copy(turnClock = clock, phase = TurnPhase.Cancelling(reason), workBoundary = boundary)
        assertEquals(expected, stopped.expiredTurn)
        assertFalse(store.wakeWatchdogWorkIfClaimed(stopped, TurnControl.Resume("recover", RevertClock(0), 3)))
        assertFalse(store.removeWatchdogIfClaimed(stopped))
        assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("blocked"), verifyBeforeStart = {}) }
        assertTrue(store.wakeWatchdogWorkIfClaimed(stopped))
        assertFalse(store.wakeWatchdogWorkIfClaimed(stopped))
        assertEquals(expected, store.inspectTurnRecoveryState(agent).retainedState)
        val queued = steer("queued")
        store.enqueueControl(agent, queued)
        val replacement = store.startTurn(agent, TurnLeaseId("replacement"), verifyBeforeStart = {})
        assertEquals(expected.copy(leaseId = replacement.leaseId), store.getTurnState(agent))
        assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, replacement.leaseId, stopSettled = true))
        assertEquals(listOf(queued), store.listControlsWithVersion(agent).commands)
        assertEquals(null, store.inspectTurnRecoveryState(agent).retainedState)
        val fresh = store.startTurn(agent, TurnLeaseId("fresh-after-release"), verifyBeforeStart = {})
        assertEquals(TurnState.Active(fresh.leaseId), store.getTurnState(agent))
        assertTrue(store.finishTurnIfIdle(agent, fresh.leaseId, store.listRawControlsWithVersion(agent).version))
    }
}
