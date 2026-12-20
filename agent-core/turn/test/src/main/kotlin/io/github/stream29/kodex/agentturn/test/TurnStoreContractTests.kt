package io.github.stream29.kodex.agentturn.test

import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ParkedStopLeasePrefix
import io.github.stream29.kodex.agentturn.contract.PeekedControlEntry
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
import io.github.stream29.kodex.agentturn.contract.isParkedStopLease
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun steer(id: String, epoch: RevertClock? = null, text: String = id): TurnControl.Steer =
    TurnControl.Steer(id, epoch, listOf(StableUserMessage(content = listOf(ContentItem.InputText(text)))))

/** Builds the candidate for dequeue CAS from the original lease-scoped observation. */
public fun PeekedControlEntry.toDequeueCandidate(): ControlClaim {
    val valid = assertIs<QueuedControlEntry.Valid>(entry)
    return ControlClaim(valid.control, version, selection, valid.rawToken, valid.index)
}

private suspend fun <T, R> Flow<T>.observe(block: suspend (Channel<T>) -> R): R = coroutineScope {
    val updates = Channel<T>(Channel.UNLIMITED)
    val collector = launch(start = CoroutineStart.UNDISPATCHED) { collect { updates.send(it) } }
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
            store.startTurn(agent, lease)
            updates.receive()
            assertEquals(setOf(agent), store.listActiveAgents())
            assertTrue(store.finishTurnIfIdle(agent, lease))
            updates.receive()
            assertTrue(store.listActiveAgents().isEmpty())

            val next = TurnLeaseId("busy")
            store.startTurn(agent, next)
            updates.receive()
            store.heartbeatTurn(agent, next)
            val active = TurnState.Active(next)
            assertTrue(store.transitionTurnState(agent, active, active.copy(turnClock = TurnClock(1), phase = TurnPhase.ExecuteTool)))
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("pending")))
            assertFalse(store.finishTurnIfIdle(agent, next))
            assertEquals(StopResult.Requested, store.signalCancel(agent, next))
            assertNull(withTimeoutOrNull(150L) { updates.receive() }, "the same lease is still active")
            assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, next, stopSettled = true))
            updates.receive()
            assertTrue(store.listActiveAgents().isEmpty())
        }
    }

    public suspend fun testActiveAgentEviction(store: TurnStore, advanceMs: suspend (Long) -> Unit) {
        val agents = setOf(AgentId(122), AgentId(123))
        store.activeAgentInvalidations().observe { updates ->
            updates.receive()
            for (agent in agents) {
                store.startTurn(agent, TurnLeaseId("lost-${agent.value}"))
                updates.receive()
            }
            advanceMs(5_000L)
            assertTrue(store.listActiveAgents().isEmpty())
            assertEquals(agents, store.claimExpiredWatchdog().map { it.agentId }.toSet())
            updates.receive()
            assertNull(withTimeoutOrNull(150L) { updates.receive() }, "one invalidation per batch")
            advanceMs(10_000L)
            assertEquals(agents, store.claimExpiredWatchdog().map { it.agentId }.toSet())
            assertNull(withTimeoutOrNull(150L) { updates.receive() }, "reclaim is not a second eviction")
        }
    }

    public suspend fun testSlowActiveAgentCollector(store: TurnStore): Unit = withTimeout(5_000L) {
        val agent = AgentId(124)
        var received = 0
        store.activeAgentInvalidations().take(3).collect {
            when (++received) {
                1 -> store.startTurn(agent, TurnLeaseId("first"))
                2 -> {
                    assertEquals(setOf(agent), store.listActiveAgents())
                    // Keep the collector busy while a burst ends in the opposite state.
                    assertTrue(store.finishTurnIfIdle(agent, TurnLeaseId("first")))
                    store.startTurn(agent, TurnLeaseId("second"))
                    store.releaseAndWake(agent, TurnLeaseId("second"))
                }
                3 -> assertTrue(store.listActiveAgents().isEmpty())
            }
        }
        assertEquals(3, received)
    }

    public suspend fun testAdmissionFingerprint(store: TurnStore) {
        val agent = AgentId(101)
        val otherAgent = AgentId(102)
        val command = steer("message", RevertClock(4)).copy(traceparent = "first", enqueuedAtEpochMs = 10L)
        val retry = command.copy(traceparent = "retry", enqueuedAtEpochMs = 20L)
        val otherPayload = steer(command.commandId, command.targetEpoch, text = "different")
        val initial = store.listControlsWithVersion(agent)
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, command))
        val queued = ControlsSnapshot(initial.version + 1, listOf(command))
        assertEquals(queued, store.listControlsWithVersion(agent))
        assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, retry))
        assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, otherPayload))
        assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, command.copy(targetEpoch = null)))
        assertEquals(queued, store.listControlsWithVersion(agent), "a retry must retain the first observation")
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(otherAgent, otherPayload))

        val lease = store.startTurn(agent, TurnLeaseId("admission")).leaseId
        assertTrue(store.dequeueHead(agent, lease, assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()))
        val empty = ControlsSnapshot(queued.version + 1, emptyList())
        assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, retry))
        assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, otherPayload))
        assertEquals(empty, store.listControlsWithVersion(agent), "admission survives dequeue but never restores work")
        assertTrue(store.finishTurnIfIdle(agent, lease))
    }

    public suspend fun testDeduplicationExpires(
        store: TurnStore,
        dedupTtlMs: Long,
        advanceDedupMs: suspend (Long) -> Unit,
    ) {
        val agent = AgentId(103)
        val first = steer("expiring")
        val replacement = steer(first.commandId, text = "new after the window")
        val lease = store.startTurn(agent, TurnLeaseId("dedup")).leaseId
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, first))
        assertTrue(store.dequeueHead(agent, lease, assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()))
        assertTrue(store.finishTurnIfIdle(agent, lease))
        val empty = store.listControlsWithVersion(agent)
        assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, replacement))
        advanceDedupMs(dedupTtlMs + 1)
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, replacement))
        assertEquals(ControlsSnapshot(empty.version + 1, listOf(replacement)), store.listControlsWithVersion(agent))
    }

    public suspend fun testDequeueCas(store: TurnStore): Unit = coroutineScope {
        val agent = AgentId(104)
        val first = TurnControl.Resume("first")
        val second = TurnControl.Resume("second")
        val lease = store.startTurn(agent, TurnLeaseId("owner")).leaseId
        store.enqueueControl(agent, first)
        val before = store.listControlsWithVersion(agent)
        val stale = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
        assertEquals(before, store.listControlsWithVersion(agent), "peek is read-only")
        store.enqueueControl(agent, second)
        assertFalse(store.finishTurnIfIdle(agent, lease))
        assertEquals(TurnState.Active(lease), store.getTurnState(agent))
        assertFalse(store.dequeueHead(agent, lease, stale), "enqueue invalidates even an unchanged head")
        val current = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
        assertFailsWith<TurnInvalidException> { store.dequeueHead(agent, TurnLeaseId("other"), current) }
        assertFalse(store.dequeueHead(agent, lease, current.copy(control = second)))

        val contenders = List(2) { async { store.dequeueHead(agent, lease, current) } }
        assertEquals(1, contenders.count { it.await() }, "only the successful dequeue allows execution")
        assertEquals(ControlsSnapshot(current.version + 1, listOf(second)), store.listControlsWithVersion(agent))
        val unconsumed = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
        assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, lease))
        assertFailsWith<TurnInvalidException> { store.releaseAndWake(agent, lease) }
        assertFailsWith<TurnInvalidException> { store.dequeueHead(agent, lease, unconsumed) }
        val replacement = store.startTurn(agent, TurnLeaseId("replacement")).leaseId
        val next = assertNotNull(store.peekHeadEntry(agent, replacement)).toDequeueCandidate()
        assertEquals(second, next.control)
        assertTrue(store.dequeueHead(agent, replacement, next))
        assertNull(store.peekHeadEntry(agent, replacement))
        assertTrue(store.finishTurnIfIdle(agent, replacement))
    }

    public suspend fun testResumeBehindSteers(store: TurnStore) {
        val agent = AgentId(105)
        val lease = store.startTurn(agent, TurnLeaseId("select")).leaseId
        val s1 = steer("s1")
        val s2 = steer("s2")
        val compact = TurnControl.Compact("compact", null, false)
        val resume = TurnControl.Resume("resume")
        val selection = ControlSelection.ResumeBehindSteers
        store.enqueueControl(agent, resume)
        assertNull(store.peekHeadEntry(agent, lease, selection), "no leading Steers")
        assertTrue(store.dequeueHead(agent, lease, assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()))
        for (control in listOf(s1, s2, compact, TurnControl.Resume("blocked"))) store.enqueueControl(agent, control)
        assertNull(store.peekHeadEntry(agent, lease, selection), "Resume cannot jump another non-Steer")
        for (control in listOf(s1, s2, compact, TurnControl.Resume("blocked"))) {
            val head = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
            assertEquals(control, head.control)
            assertTrue(store.dequeueHead(agent, lease, head))
        }
        run {
            val allowed = TurnControl.Resume("allowed")
            val epoch = RevertClock(0)
            val leading = listOf(steer("${allowed.commandId}-steer"), TurnControl.AwaitTimeout("${allowed.commandId}-await", epoch, AwaitTimeoutAnchor.Builtin(epoch.value, "call")))
            for (control in leading + allowed) store.enqueueControl(agent, control)
            val originalHead = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
            val bypass = assertNotNull(store.peekHeadEntry(agent, lease, selection)).toDequeueCandidate()
            assertEquals(allowed, bypass.control)
            assertEquals(selection, bypass.selection)
            assertFalse(store.dequeueHead(agent, lease, bypass.copy(selection = ControlSelection.Head)))
            assertTrue(store.dequeueHead(agent, lease, bypass))
            assertFalse(store.dequeueHead(agent, lease, originalHead))
            assertEquals(leading, store.listControlsWithVersion(agent).commands)
            repeat(leading.size) {
                assertTrue(store.dequeueHead(agent, lease, assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()))
            }
        }
    }

    public suspend fun testPureStop(store: TurnStore) {
        val agent = AgentId(106)
        val lease = TurnLeaseId("stop-me")
        val first = TurnControl.Resume("first")
        val unconsumed = steer("next")
        assertEquals(StopResult.NoActiveLease, store.signalCancel(agent, null))
        store.startTurn(agent, lease)
        store.enqueueControl(agent, first)
        store.enqueueControl(agent, unconsumed)
        assertTrue(store.dequeueHead(agent, lease, assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()))
        val preStopClaim = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
        val queued = store.listControlsWithVersion(agent)
        store.subscribeTurnState(agent).observe { updates ->
            assertEquals(TurnState.Active(lease), updates.receive())
            assertEquals(StopResult.LeaseChanged, store.signalCancel(agent, null))
            assertEquals(StopResult.LeaseChanged, store.signalCancel(agent, TurnLeaseId("stale")))
            assertEquals(StopResult.Requested, store.signalCancel(agent, lease))
            assertEquals(TurnState.Active(lease, phase = TurnPhase.Cancelling()), updates.receive())
            assertEquals(StopResult.AlreadyRequested, store.signalCancel(agent, lease))
            assertEquals(queued, store.listControlsWithVersion(agent))
            assertFailsWith<TurnCancellingException> { store.peekHeadEntry(agent, lease) }
            assertFailsWith<TurnCancellingException> { store.dequeueHead(agent, lease, preStopClaim) }
            assertFailsWith<TurnCancellingException> { store.finishTurnIfIdle(agent, lease) }
            assertFailsWith<TurnCancellingException> { store.releaseAndWake(agent, lease, stopSettled = false) }
            assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, lease, stopSettled = true))
            assertEquals(TurnState.NotActive, updates.receive())
        }
        assertEquals(queued, store.listControlsWithVersion(agent))
        val replacement = store.startTurn(agent, TurnLeaseId("after-stop")).leaseId
        assertEquals(StopResult.LeaseChanged, store.signalCancel(agent, lease))
        val next = assertNotNull(store.peekHeadEntry(agent, replacement)).toDequeueCandidate()
        assertEquals(unconsumed, next.control, "only the command not removed before Stop is left")
        assertTrue(store.dequeueHead(agent, replacement, next))
        assertTrue(store.finishTurnIfIdle(agent, replacement))
    }

    public suspend fun testParkedStopLeaseAcquisitionAndContention(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    ) {
        val idleAgent = AgentId(130)
        assertFailsWith<IllegalArgumentException> {
            store.acquireParkedStopLease(idleAgent, TurnLeaseId("regular-lease"))
        }
        assertFailsWith<IllegalArgumentException> {
            store.acquireParkedStopLease(idleAgent, TurnLeaseId("parked-stop"))
        }
        assertFailsWith<IllegalArgumentException> {
            store.acquireParkedStopLease(idleAgent, TurnLeaseId("x-${ParkedStopLeasePrefix}1"))
        }

        val parkedLeaseId = TurnLeaseId("${ParkedStopLeasePrefix}idle-1")
        assertTrue(parkedLeaseId.isParkedStopLease())
        val expectedState = TurnState.Active(leaseId = parkedLeaseId, turnClock = null, phase = TurnPhase.Running)

        store.activeAgentInvalidations().observe { activeUpdates ->
            activeUpdates.receive()
            store.subscribeTurnState(idleAgent).observe { stateUpdates ->
                assertEquals(TurnState.NotActive, stateUpdates.receive())
                val lease = assertNotNull(store.acquireParkedStopLease(idleAgent, parkedLeaseId))
                assertEquals(parkedLeaseId, lease.leaseId)
                assertTrue(lease.ttlMs > 0L)
                assertEquals(expectedState, store.getTurnState(idleAgent))
                assertEquals(expectedState, stateUpdates.receive())
                activeUpdates.receive()
                assertTrue(idleAgent in store.listActiveAgents())

                assertNull(store.acquireParkedStopLease(idleAgent, TurnLeaseId("${ParkedStopLeasePrefix}contender")))
                assertFailsWith<TurnAlreadyActiveException> {
                    store.startTurn(idleAgent, TurnLeaseId("worker-contender"))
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
        val regularLease = store.startTurn(activeAgent, TurnLeaseId("regular-active")).leaseId
        assertNull(store.acquireParkedStopLease(activeAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-active")))
        assertEquals(TurnState.Active(regularLease), store.getTurnState(activeAgent))
        assertTrue(store.finishTurnIfIdle(activeAgent, regularLease))

        // Non-empty control queue blocks acquireParkedStopLease.
        val queuedAgent = AgentId(132)
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(queuedAgent, steer("queued-control")))
        assertNull(store.acquireParkedStopLease(queuedAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-queue")))
        assertEquals(TurnState.NotActive, store.getTurnState(queuedAgent))
        val drainLease = store.startTurn(queuedAgent, TurnLeaseId("drain-queue")).leaseId
        assertTrue(
            store.dequeueHead(
                queuedAgent,
                drainLease,
                assertNotNull(store.peekHeadEntry(queuedAgent, drainLease)).toDequeueCandidate(),
            ),
        )
        assertTrue(store.finishTurnIfIdle(queuedAgent, drainLease))

        // Retained expired state and active Watchdog claim both block acquireParkedStopLease.
        val retainedAgent = AgentId(133)
        val expiredLease = store.startTurn(retainedAgent, TurnLeaseId("expired-regular"))
        advanceMs(expiredLease.ttlMs + 1L)
        assertEquals(TurnState.NotActive, store.getTurnState(retainedAgent))
        assertNotNull(store.inspectTurnRecoveryState(retainedAgent).retainedState)
        assertNull(store.acquireParkedStopLease(retainedAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-retained")))

        val claimed = store.claimExpiredWatchdog().single { it.agentId == retainedAgent }
        assertTrue(store.inspectTurnRecoveryState(retainedAgent).hasActiveClaim)
        assertNull(store.acquireParkedStopLease(retainedAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-claim")))
        assertTrue(store.removeWatchdogIfClaimed(claimed))

        // Handed-off historical cancellation (retainedState only, empty queue, no claim) must not be taken over.
        val stoppedAgent = AgentId(134)
        val stoppedLease = store.startTurn(stoppedAgent, TurnLeaseId("historical-stop"))
        assertEquals(StopResult.Requested, store.signalCancel(stoppedAgent, stoppedLease.leaseId))
        advanceMs(stoppedLease.ttlMs + 1L)
        val stoppedClaim = store.claimExpiredWatchdog().single { it.agentId == stoppedAgent }
        assertTrue(store.wakeWatchdogWorkIfClaimed(stoppedClaim))
        val beforeTakeover = store.inspectTurnRecoveryState(stoppedAgent)
        assertNull(beforeTakeover.liveTurn)
        assertFalse(beforeTakeover.hasActiveClaim)
        assertNotNull(beforeTakeover.retainedState)
        assertTrue(store.listControlsWithVersion(stoppedAgent).commands.isEmpty())
        assertNull(store.acquireParkedStopLease(stoppedAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-stopped")))
        assertEquals(beforeTakeover.retainedState, store.inspectTurnRecoveryState(stoppedAgent).retainedState)
        val takeoverLease = store.startTurn(stoppedAgent, TurnLeaseId("takeover-stop")).leaseId
        assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(stoppedAgent, takeoverLease, stopSettled = true))

        // Active Watchdog claim alone (no live turn, no retained state, empty queue) blocks acquireParkedStopLease.
        val claimOnlyAgent = AgentId(135)
        val seedLease = store.startTurn(claimOnlyAgent, TurnLeaseId("seed-idle-wake")).leaseId
        assertEquals(TurnReleasePhase.Active, store.releaseAndWake(claimOnlyAgent, seedLease, wakeEvenIfIdle = true))
        advanceMs(10_000L)
        val claimOnly = store.claimExpiredWatchdog().single { it.agentId == claimOnlyAgent }
        assertEquals(TurnRecoveryStatus(null, null, true), store.inspectTurnRecoveryState(claimOnlyAgent))
        assertTrue(store.listControlsWithVersion(claimOnlyAgent).commands.isEmpty())
        assertNull(store.acquireParkedStopLease(claimOnlyAgent, TurnLeaseId("${ParkedStopLeasePrefix}vs-claim-only")))
        assertTrue(store.removeWatchdogIfClaimed(claimOnly))

        val cleanLease = TurnLeaseId("${ParkedStopLeasePrefix}after-clean")
        assertNotNull(store.acquireParkedStopLease(claimOnlyAgent, cleanLease))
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
            assertNotNull(store.acquireParkedStopLease(agent, leaseId))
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
            assertNull(withTimeoutOrNull(150L) { updates.receive() }, "rejected signalCancel must not change turn state")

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
        val workerLease = store.startTurn(agent, TurnLeaseId("after-parked-stop")).leaseId
        val next = assertNotNull(store.peekHeadEntry(agent, workerLease)).toDequeueCandidate()
        assertEquals(queued, next.control)
        assertTrue(store.dequeueHead(agent, workerLease, next))
        assertTrue(store.finishTurnIfIdle(agent, workerLease))

        // Idle release must not wake and must disarm Watchdog.
        val idleLeaseId = TurnLeaseId("${ParkedStopLeasePrefix}idle-release")
        assertNotNull(store.acquireParkedStopLease(agent, idleLeaseId))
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
            val lease = assertNotNull(store.acquireParkedStopLease(emptyAgent, emptyLeaseId))
            assertEquals(expectedEmpty, updates.receive())
            advanceMs(lease.ttlMs + 1L)
            assertEquals(TurnState.NotActive, store.getTurnState(emptyAgent))
            assertNull(store.acquireParkedStopLease(emptyAgent, TurnLeaseId("${ParkedStopLeasePrefix}unclaimed")))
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
        assertNotNull(store.acquireParkedStopLease(emptyAgent, reopenedLeaseId))
        assertEquals(TurnReleasePhase.Active, store.releaseAndWake(emptyAgent, reopenedLeaseId))

        // Case 2: parked-stop lease expires with queued work -> Watchdog wakes without carrying over Cancelling.
        val busyAgent = AgentId(138)
        val busyLeaseId = TurnLeaseId("${ParkedStopLeasePrefix}crash-busy")
        val expectedBusy = TurnState.Active(leaseId = busyLeaseId, turnClock = null, phase = TurnPhase.Running)
        val queued = steer("arrived-before-parked-stop-crash")
        val busyLease = assertNotNull(store.acquireParkedStopLease(busyAgent, busyLeaseId))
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

        val workerLease = store.startTurn(busyAgent, TurnLeaseId("worker-after-crash")).leaseId
        assertEquals(
            TurnState.Active(workerLease, turnClock = null, phase = TurnPhase.Running),
            store.getTurnState(busyAgent),
        )
        val next = assertNotNull(store.peekHeadEntry(busyAgent, workerLease)).toDequeueCandidate()
        assertEquals(queued, next.control)
        assertTrue(store.dequeueHead(busyAgent, workerLease, next))
        assertTrue(store.finishTurnIfIdle(busyAgent, workerLease))
    }

    public suspend fun testVersionedControls(store: TurnStore) {
        val agent = AgentId(107)
        val first = steer("first")
        val second = TurnControl.Resume("second")
        val lease = store.startTurn(agent, TurnLeaseId("versions")).leaseId
        val previous = store.subscribeControls(agent).observe { updates ->
            val baseline = updates.receive()
            store.enqueueControl(agent, first)
            assertEquals(ControlsSnapshot(baseline.version + 1, listOf(first)), updates.receive())
            baseline
        }
        // Mutations between subscriptions can be detected even if the resulting contents repeat.
        store.enqueueControl(agent, second)
        for (control in listOf(first, second)) {
            val claim = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
            assertEquals(control, claim.control)
            assertTrue(store.dequeueHead(agent, lease, claim))
        }
        val resynced = withTimeout(5_000L) { store.subscribeControls(agent).first() }
        assertEquals(previous.commands, resynced.commands)
        assertEquals(previous.version + 4, resynced.version)
        assertEquals(resynced, store.listControlsWithVersion(agent))
        assertTrue(store.finishTurnIfIdle(agent, lease))
    }

    public suspend fun testPruneControls(store: TurnStore) {
        val agent = AgentId(108)
        val clock = RevertClock(9_007_199_254_740_993L)
        val older = steer("older", RevertClock(clock.value - 1))
        val unscoped = TurnControl.Resume("unscoped")
        val targeted = TurnControl.Compact("targeted", clock, false)
        val newer = TurnControl.Resume("newer", RevertClock(clock.value + 1))
        for (control in listOf(older, unscoped, targeted, newer)) store.enqueueControl(agent, control)
        store.subscribeControls(agent).observe { updates ->
            val before = updates.receive()
            assertEquals(listOf(older, targeted), store.pruneControls(agent, clock))
            val after = ControlsSnapshot(before.version + 1, listOf(unscoped, newer))
            assertEquals(after, updates.receive())
            assertEquals(emptyList(), store.pruneControls(agent, clock))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, older))
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, older.copy(targetEpoch = null)))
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
        store.subscribeTurnState(agent).observe { updates ->
            assertEquals(TurnState.NotActive, updates.receive())
            store.startTurn(agent, lease)
            assertEquals(running, updates.receive())
            assertTrue(store.transitionTurnState(agent, running, streaming))
            assertEquals(streaming, updates.receive())
            assertFalse(store.transitionTurnState(agent, running, running))
            assertFalse(store.transitionTurnState(agent, streaming, streaming.copy(leaseId = TurnLeaseId("wrong"))))
            assertFalse(store.transitionTurnState(agent, streaming, running))
            assertFalse(store.transitionTurnState(agent, streaming, running.copy(turnClock = TurnClock(18))))
            assertFalse(store.transitionTurnState(agent, streaming, running.copy(turnClock = clock, phase = TurnPhase.Cancelling())))
            assertEquals(streaming, store.getTurnState(agent))
            val tool = running.copy(turnClock = clock, phase = TurnPhase.ExecuteTool)
            assertTrue(store.transitionTurnState(agent, streaming, tool))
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
        val initial = store.startTurn(agent, owner)
        assertFailsWith<TurnAlreadyActiveException> { store.startTurn(agent, stranger) }
        assertFailsWith<TurnInvalidException> { store.heartbeatTurn(agent, stranger) }
        advanceMs(1L)
        val renewed = store.heartbeatTurn(agent, owner)
        assertEquals(initial.leaseId, renewed.leaseId)
        assertTrue(initial.ttlMs > 0L)
        assertEquals(initial.ttlMs, renewed.ttlMs)
        assertTrue(renewed.deadlineEpochMs > initial.deadlineEpochMs)
        assertEquals(TurnState.Active(owner), store.getTurnState(agent))
        assertTrue(store.finishTurnIfIdle(agent, owner))
        assertEquals(TurnState.NotActive, store.getTurnState(agent))
        assertFailsWith<TurnInvalidException> { store.heartbeatTurn(agent, owner) }
    }

    public suspend fun testWatchdogRecovery(store: TurnStore, advanceMs: suspend (Long) -> Unit) {
        val agent = AgentId(114)
        val first = steer("waiting")
        val lease = store.startTurn(agent, TurnLeaseId("lost"))
        val running = TurnState.Active(lease.leaseId)
        store.enqueueControl(agent, first)
        advanceMs(1_000L)
        val changed = running.copy(turnClock = TurnClock(40), phase = TurnPhase.Compacting)
        assertTrue(store.transitionTurnState(agent, running, changed))
        val before = store.listControlsWithVersion(agent)
        val claimed = store.subscribeTurnState(agent).observe { updates ->
            assertEquals(changed, updates.receive())
            advanceMs(4_000L)
            val entry = store.claimExpiredWatchdog().single()
            assertEquals(changed, entry.expiredTurn, "state CAS does not renew the lease")
            assertEquals(TurnState.NotActive, updates.receive())
            entry
        }
        assertFalse(store.removeWatchdogIfClaimed(claimed), "a normal claim cannot park queued work")
        assertFailsWith<TurnRecoveryPendingException> {
            store.startTurn(agent, TurnLeaseId("blocked-during-claim"))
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
        val lease = store.startTurn(agent, TurnLeaseId("stopped"))
        val state = TurnState.Active(lease.leaseId)
        val clock = TurnClock(Long.MAX_VALUE)
        assertTrue(store.transitionTurnState(agent, state, state.copy(turnClock = clock)))
        assertEquals(null, store.advancePromptSeq(agent, lease.leaseId, clock, 1))
        assertEquals(1L, store.advancePromptSeq(agent, lease.leaseId, clock, 0))
        val reason = TurnStopReason.Failed("interrupted")
        assertEquals(StopResult.Requested, store.signalCancel(agent, lease.leaseId, reason))
        assertEquals(null, store.advancePromptSeq(agent, lease.leaseId, clock, 0))
        advanceMs(lease.ttlMs + 1)
        val stopped = store.claimExpiredWatchdog().single()
        val expected = state.copy(turnClock = clock, phase = TurnPhase.Cancelling(reason), promptSeq = 1)
        assertEquals(expected, stopped.expiredTurn)
        assertFalse(store.wakeWatchdogWorkIfClaimed(stopped, TurnControl.Resume("recover", RevertClock(0), 3)))
        assertFalse(store.removeWatchdogIfClaimed(stopped))
        assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("blocked")) }
        assertTrue(store.wakeWatchdogWorkIfClaimed(stopped))
        assertFalse(store.wakeWatchdogWorkIfClaimed(stopped))
        assertEquals(expected, store.inspectTurnRecoveryState(agent).retainedState)
        val queued = steer("queued")
        store.enqueueControl(agent, queued)
        val replacement = store.startTurn(agent, TurnLeaseId("replacement"))
        assertEquals(expected.copy(leaseId = replacement.leaseId), store.getTurnState(agent))
        assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, replacement.leaseId, stopSettled = true))
        assertEquals(listOf(queued), store.listControlsWithVersion(agent).commands)
        assertEquals(null, store.inspectTurnRecoveryState(agent).retainedState)
    }

    public suspend fun testLegacyUnscopedAdmissionFallback(
        store: TurnStore,
        legacyTtlMs: Long,
        seedLegacyUnscoped: suspend (AgentId, TurnControl, Long) -> Unit,
        readLegacyTtlMs: suspend (AgentId, String) -> Long?,
        hasScopedAdmission: suspend (AgentId, ControlDeduplicationScope, String) -> Boolean,
        advanceMs: suspend (Long) -> Unit,
    ) {
        val cases = listOf(
            Triple(AgentId(117), ControlDeduplicationScope.Client, steer("client-retry-id", RevertClock(2), "client")),
            Triple(AgentId(118), ControlDeduplicationScope.Client, steer("outbox:client-same-id", RevertClock(2), "no-prefix-guess")),
            Triple(AgentId(119), ControlDeduplicationScope.System, steer("outbox:42", RevertClock(2), "outbox-redelivery")),
            Triple(AgentId(120), ControlDeduplicationScope.System, steer("plain-system-id", RevertClock(2), "system-plain")),
        )
        for ((agent, _, command) in cases) {
            seedLegacyUnscoped(agent, command, legacyTtlMs)
        }
        advanceMs(legacyTtlMs / 4L)
        for ((agent, scope, command) in cases) {
            val beforeSnapshot = store.listControlsWithVersion(agent)
            val ttlBefore = assertNotNull(readLegacyTtlMs(agent, command.commandId))
            assertTrue(ttlBefore in 1L..legacyTtlMs, "expected bounded legacy TTL before fallback, got $ttlBefore")

            val retry = command.copy(traceparent = "retry-trace", enqueuedAtEpochMs = 99L)
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, retry, scope))
            val ttlAfterDup = assertNotNull(readLegacyTtlMs(agent, command.commandId))
            assertTrue(ttlAfterDup in 1L..ttlBefore, "read-only fallback must not extend legacy TTL: $ttlAfterDup vs $ttlBefore")
            assertFalse(hasScopedAdmission(agent, scope, command.commandId))
            assertEquals(beforeSnapshot, store.listControlsWithVersion(agent))

            val conflict = steer(command.commandId, command.targetEpoch, text = "conflicting-payload")
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, conflict, scope))
            val ttlAfterConflict = assertNotNull(readLegacyTtlMs(agent, command.commandId))
            assertTrue(
                ttlAfterConflict in 1L..ttlAfterDup,
                "conflict fallback must not extend legacy TTL: $ttlAfterConflict vs $ttlAfterDup",
            )
            assertFalse(hasScopedAdmission(agent, scope, command.commandId))
            assertEquals(beforeSnapshot, store.listControlsWithVersion(agent))
        }

        // Once the legacy unscoped key expires, admission succeeds under the scoped key and isolates scopes.
        advanceMs(legacyTtlMs)
        for ((agent, scope, command) in cases) {
            assertNull(readLegacyTtlMs(agent, command.commandId))
            val replacement = steer(command.commandId, command.targetEpoch, text = "after-expiry")
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, replacement, scope))
            assertTrue(hasScopedAdmission(agent, scope, command.commandId))
            assertNull(readLegacyTtlMs(agent, command.commandId))

            val otherScope = if (scope == ControlDeduplicationScope.Client) {
                ControlDeduplicationScope.System
            } else {
                ControlDeduplicationScope.Client
            }
            val otherScopeCmd = TurnControl.Resume(command.commandId, command.targetEpoch)
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, otherScopeCmd, otherScope))
            assertEquals(listOf(replacement, otherScopeCmd), store.listControlsWithVersion(agent).commands)
        }
    }
}
