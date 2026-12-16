package io.github.stream29.kodex.agentturn.test

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.PeekedControlEntry
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.AgentTurnError
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.ContentItem
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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

private fun steer(id: String, epoch: RevertClock? = null, text: String = id): TurnControl.Steer =
    TurnControl.Steer(id, epoch, listOf(StableUserMessage(content = listOf(ContentItem.InputText(text)))))

/** Builds the candidate for dequeue CAS from the original lease-scoped observation. */
public fun PeekedControlEntry.toDequeueCandidate(): ControlClaim {
    val valid = assertIs<QueuedControlEntry.Valid>(entry)
    return ControlClaim(valid.control, version, selection, valid.rawToken, valid.index, valid.sealedScope)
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
        val compact = TurnControl.Compact("compact", null)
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
        for (allowed in listOf(TurnControl.Resume("allowed"), TurnControl.ClearPending("clear", null, includeAwaits = false))) {
            val epoch = RevertClock(0)
            val leading = listOf(steer("${allowed.commandId}-steer"), TurnControl.AwaitTimeout("${allowed.commandId}-await", epoch, "call"))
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
            assertEquals(TurnState.Active(lease, phase = TurnPhase.Cancelling), updates.receive())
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
        val targeted = TurnControl.Compact("targeted", clock)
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
            assertFalse(store.transitionTurnState(agent, streaming, running.copy(turnClock = clock, phase = TurnPhase.Cancelling)))
            assertEquals(streaming, store.getTurnState(agent))
            val tool = running.copy(turnClock = clock, phase = TurnPhase.ExecuteTool)
            assertTrue(store.transitionTurnState(agent, streaming, tool))
            assertEquals(tool, updates.receive())
            assertEquals(StopResult.Requested, store.signalCancel(agent, lease))
            val cancelling = tool.copy(phase = TurnPhase.Cancelling)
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
        val newer = TimelineHead(RevertClock(oldClock.value + 1), 2)
        val newest = newer.copy(headIndex = 3)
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

    public suspend fun testLiveTurnErrors(store: TurnStore): Unit = coroutineScope {
        val agent = AgentId(111)
        val old = TurnError("old", "resume", "OLD", "published before subscription")
        val live = TurnError("live", "compact", "FAILED", "published during subscription")
        store.publishTurnError(agent, old)
        val other = AgentId(112)
        val otherError = live.copy(message = "Other agent, same command ID")
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            store.subscribeTurnErrors().first { event ->
                if (event.agentId == other) {
                    assertEquals(otherError, event.error)
                } else {
                    assertEquals(AgentTurnError(agent, live), event)
                }
                event.agentId == other
            }
        }
        withTimeout(5_000L) {
            // Remote collectors may need time to finish registering with their transport.
            while (!first.isCompleted) {
                store.publishTurnError(agent, live)
                store.publishTurnError(other, otherError)
                delay(10L)
            }
            assertEquals(AgentTurnError(other, otherError), first.await())
        }
        assertEquals(emptyList(), store.listControlsWithVersion(agent).commands)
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
        val queued = steer("parked")
        val lease = store.startTurn(agent, TurnLeaseId("stopped"))
        store.enqueueControl(agent, queued)
        store.signalCancel(agent, lease.leaseId)
        advanceMs(5_000L)
        val stopped = store.claimExpiredWatchdog().single()
        assertEquals(TurnState.Active(lease.leaseId, phase = TurnPhase.Cancelling), stopped.expiredTurn)
        val before = store.listControlsWithVersion(agent)
        val recovery = TurnControl.Resume("recover", RevertClock(1), interruptedAtIndex = 3)
        assertFalse(store.wakeWatchdogWorkIfClaimed(stopped, recovery))
        assertFalse(store.removeWatchdogIfClaimed(stopped), "non-empty controls cannot disarm a stopped claim")
        assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("blocked-stop")) }
        assertTrue(store.wakeWatchdogWorkIfClaimed(stopped), "settled stop (recovery=null) wakes queued work and hands off")
        assertEquals(before, store.listControlsWithVersion(agent))

        val emptyAgent = AgentId(1150)
        val emptyLease = store.startTurn(emptyAgent, TurnLeaseId("stopped-empty"))
        store.signalCancel(emptyAgent, emptyLease.leaseId)
        advanceMs(5_000L)
        val emptyStopped = store.claimExpiredWatchdog().single()
        assertFalse(store.wakeWatchdogWorkIfClaimed(emptyStopped))
        assertTrue(store.removeWatchdogIfClaimed(emptyStopped))
        advanceMs(10_000L)
        val remainingClaims = store.claimExpiredWatchdog()
        assertTrue(remainingClaims.none { it.agentId == emptyAgent })
        remainingClaims.filter { it.agentId == agent }.forEach {
            assertTrue(store.wakeWatchdogWorkIfClaimed(it), "queued-only claim must hand off before starting a new turn")
        }

        val second = store.startTurn(agent, TurnLeaseId("stopped-again")).leaseId
        store.signalCancel(agent, second)
        advanceMs(5_000L)
        val stale = store.claimExpiredWatchdog().single { it.agentId == agent }
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("explicit")))
        assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("blocked-again")) }
        assertFalse(store.removeWatchdogIfClaimed(stale), "queued work prevents disarming stopped claim")
        assertTrue(store.discardWatchdogWorkIfClaimed(stale), "enqueue during cancelled claim preserves claim for watchdog resolution")
        assertEquals(emptyList(), store.listControlsWithVersion(agent).commands)
    }

    public suspend fun testStoppedWatchdogClearPending(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
        wakeupCount: suspend () -> Long,
    ) {
        val agent = AgentId(116)
        val epoch = RevertClock(9_007_199_254_740_993L)
        val queued = steer("parked", epoch)
        val alreadyQueuedResume = TurnControl.Resume("explicit", epoch)
        val alreadyQueuedClearAll = TurnControl.ClearPending("clear-all", epoch)
        val lease = store.startTurn(agent, TurnLeaseId("stopped-with-tools"))
        for (command in listOf(queued, alreadyQueuedResume, alreadyQueuedClearAll)) {
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, command))
        }
        assertEquals(StopResult.Requested, store.signalCancel(agent, lease.leaseId))
        advanceMs(5_000L)
        val stopped = store.claimExpiredWatchdog().single()
        assertEquals(TurnPhase.Cancelling, stopped.expiredTurn?.phase)
        val resume = TurnControl.Resume("recover", epoch, interruptedAtIndex = 3)
        val clear = TurnControl.ClearPending("clear-tools", epoch, includeAwaits = false)
        val failTurn = TurnControl.FailTurn("fail-turn", epoch, "Turn cancelled.")
        val systemConflict = TurnControl.Resume("sys-conflict", epoch)
        assertEquals(
            ControlAdmission.Accepted,
            store.enqueueControl(agent, systemConflict, ControlDeduplicationScope.System),
        )
        val beforeWithSys = store.listControlsWithVersion(agent)
        val wakeupsAfterSys = wakeupCount()
        assertFalse(store.wakeWatchdogWorkIfClaimed(stopped, resume))
        assertFalse(store.wakeWatchdogWorkIfClaimed(stopped, clear))
        assertFalse(store.wakeWatchdogWorkIfClaimed(stopped, failTurn.copy(commandId = systemConflict.commandId)))
        assertEquals(beforeWithSys, store.listControlsWithVersion(agent))
        assertEquals(wakeupsAfterSys, wakeupCount(), "non-FailTurn recovery and conflicting FailTurn must not wake stopped work")

        assertTrue(store.wakeWatchdogWorkIfClaimed(stopped, failTurn))
        val after = ControlsSnapshot(beforeWithSys.version + 1, listOf(failTurn) + beforeWithSys.commands)
        assertEquals(after, store.listControlsWithVersion(agent), "FailTurn must prepend ahead of previously queued controls")
        assertEquals(wakeupsAfterSys + 1, wakeupCount(), "FailTurn wakes exactly once on handoff")
        // Stale claim is cleared atomically by handoff; replacement worker can immediately acquire and consume FailTurn.
        assertFalse(store.wakeWatchdogWorkIfClaimed(stopped, failTurn.copy(commandId = "repeated-fail")))
        val recoveryLease = store.startTurn(agent, TurnLeaseId("recovery-worker")).leaseId
        val peeked = assertNotNull(store.peekHeadEntry(agent, recoveryLease, allowCancellingForFailTurn = true))
        val valid = assertNotNull(peeked.entry as? QueuedControlEntry.Valid)
        assertEquals(failTurn, valid.control)
        assertTrue(store.ackControl(agent, recoveryLease, valid.rawToken))
        assertEquals(beforeWithSys.commands, store.listControlsWithVersion(agent).commands)
        assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, recoveryLease))
    }

    public suspend fun testBuiltinAwaitNonDestructiveAndRelayWindow(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    ) {
        val agent = AgentId(121)
        val epoch = RevertClock(9_007_199_254_740_993L)
        val awaitId = AwaitId(9_007_199_254_740_995L)
        val awaitCmd = TurnControl.BuiltinAwaitEvent(
            commandId = "wait:${awaitId.value}",
            targetEpoch = epoch,
            awaitId = awaitId,
            callId = "call-1",
            outcome = EventOutcome.TimedOut("await:${awaitId.value}:timeout", Instant.fromEpochSeconds(1_700_000_000L)),
        )
        val now = store.currentTimeMs()
        assertEquals(
            ControlAdmission.WindowExpired,
            store.enqueueControl(agent, awaitCmd, ControlDeduplicationScope.System, notAfterMs = now - 1L),
        )
        assertFalse(store.hasAdmissionRecord(agent, ControlDeduplicationScope.System, awaitCmd.commandId))
        assertTrue(store.listControlsWithVersion(agent).commands.isEmpty())

        assertEquals(
            ControlAdmission.Accepted,
            store.enqueueControl(agent, awaitCmd, ControlDeduplicationScope.System, notAfterMs = now + 100L),
        )
        assertTrue(store.hasAdmissionRecord(agent, ControlDeduplicationScope.System, awaitCmd.commandId))
        advanceMs(200L)
        // Already admitted within window: retry after notAfterMs still returns AlreadyAccepted.
        assertEquals(
            ControlAdmission.AlreadyAccepted,
            store.enqueueControl(agent, awaitCmd, ControlDeduplicationScope.System, notAfterMs = now + 100L),
        )

        val lease = store.startTurn(agent, TurnLeaseId("await-worker")).leaseId
        val peeked = assertNotNull(store.peekHeadEntry(agent, lease))
        val valid = assertNotNull(peeked.entry as? QueuedControlEntry.Valid)
        assertEquals(awaitCmd, valid.control)
        // Tail append while PG settles does not prevent conditional ACK of exact rawToken.
        val tailSteer = steer("tail-after-peek", epoch)
        assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, tailSteer))
        assertTrue(store.ackControl(agent, lease, valid.rawToken))
        assertFalse(store.ackControl(agent, lease, valid.rawToken), "double ACK is a no-op")
        assertEquals(listOf(tailSteer), store.listControlsWithVersion(agent).commands)
        assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, lease))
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
