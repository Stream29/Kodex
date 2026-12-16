package io.github.stream29.kodex.agentturn.core

import io.github.stream29.kodex.agentturn.test.toDequeueCandidate

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class WatchdogFixture(onWakeup: (AgentId) -> Unit = {}) : AutoCloseable {
    val agentId = AgentId(1)
    val revertClock = RevertClock(3L)
    val turnClock = TurnClock(7L)
    val wakeups = mutableListOf<AgentId>()
    val evictions = mutableListOf<Pair<AgentId, TurnClock>>()
    var nowMs = 1_000L
    val store = InMemoryTurnStore(
        leaseTtlMs = 500L,
        claimTtlMs = 1_000L,
        nowMs = { nowMs },
        onWakeup = { wakeups += it; onWakeup(it) },
    )

    suspend fun startBoundTurn(): TurnLeaseId {
        val lease = store.startTurn(agentId, TurnLeaseId("original")).leaseId
        val active = assertIs<TurnState.Active>(store.getTurnState(agentId))
        assertTrue(store.transitionTurnState(agentId, active, active.copy(turnClock = turnClock)))
        return lease
    }

    fun snapshot(
        phase: WatchdogAgentPhase,
        durableClock: TurnClock = turnClock,
        isError: Boolean = false,
        lastErrorTurnClock: TurnClock? = null,
        sealedTurnClock: TurnClock? = null,
    ) = TurnAgentSnapshot(
        MainTrackFrontier(revertClock, durableClock, 5),
        phase,
        isError,
        lastErrorTurnClock,
        sealedTurnClock,
    )

    fun watchdog(inspect: suspend (AgentId) -> TurnAgentSnapshot?) = TurnWatchdog(
        turnStore = store,
        onExpiredTurnEvicted = { id, clock -> evictions += id to clock },
        inspectEntry = { entry -> inspect(entry.agentId) },
    )

    fun watchdogByEntry(inspect: suspend (WatchdogEntry) -> TurnAgentSnapshot?) = TurnWatchdog(
        turnStore = store,
        onExpiredTurnEvicted = { id, clock -> evictions += id to clock },
        inspectEntry = inspect,
    )

    suspend fun controls() = store.listControlsWithVersion(agentId).commands

    override fun close() = store.close()
}

val turnWatchdogTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("expired parked Turn without queued work is removed and reports the evicted clock") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                startBoundTurn()
                nowMs += 501L
                val watchdog = watchdog {
                    assertEquals(TurnState.NotActive, store.getTurnState(it))
                    snapshot(WatchdogAgentPhase.Parked, durableClock = TurnClock(99L))
                }
                assertEquals(1, watchdog.reconcileExpired())
                assertEquals(listOf(agentId to turnClock), evictions)
                assertTrue(controls().isEmpty())
                assertTrue(wakeups.isEmpty())
                nowMs += 1_001L
                assertEquals(0, watchdog.reconcileExpired())
                assertEquals(listOf(agentId to turnClock), evictions)
            }
        }
    }

    for (phase in listOf(WatchdogAgentPhase.ToolPending, WatchdogAgentPhase.NeedsResume)) {
        test("expired non-Cancelling Turn at $phase publishes NotActive then wakes a recovery Resume") {
            val order = mutableListOf<String>()
            WatchdogFixture(onWakeup = { order += "wake" }).use { fixture ->
                with(fixture) {
                    startBoundTurn()
                    coroutineScope {
                        launch(Dispatchers.Unconfined) {
                            store.subscribeTurnState(agentId).take(2).collect {
                                order += if (it == TurnState.NotActive) "idle" else "active"
                            }
                        }
                        launch(Dispatchers.Unconfined) {
                            store.subscribeControls(agentId).drop(1).take(1).collect {
                                assertIs<TurnControl.Resume>(it.commands.single())
                                order += "resume"
                            }
                        }
                        nowMs += 501L
                        val watchdog = watchdog { snapshot(phase) }
                        assertEquals(1, watchdog.reconcileExpired())
                        assertEquals(listOf("active", "idle", "resume", "wake"), order)
                        val resume = assertIs<TurnControl.Resume>(controls().single())
                        assertEquals(ResumeReason.RecoveryAfterDisconnect, resume.reason)
                        assertEquals(revertClock, resume.targetEpoch)
                        assertEquals(5, resume.interruptedAtIndex)
                        assertEquals(listOf(agentId), wakeups)
                        assertTrue(evictions.isEmpty())
                    }
                }
            }
        }
    }

    for (cancelling in listOf(false, true)) {
        test("expired Turn for a missing Agent discards queued controls (Cancelling=$cancelling)") {
            WatchdogFixture().use { fixture ->
                with(fixture) {
                    val lease = startBoundTurn()
                    store.enqueueControl(agentId, TurnControl.Compact("stale", revertClock))
                    if (cancelling) assertEquals(StopResult.Requested, store.signalCancel(agentId, lease))
                    nowMs += 501L
                    val watchdog = watchdog { null }
                    assertEquals(1, watchdog.reconcileExpired())
                    assertEquals(TurnState.NotActive, store.getTurnState(agentId))
                    assertEquals(listOf(agentId to turnClock), evictions)
                    assertTrue(controls().isEmpty())
                    assertTrue(wakeups.isEmpty())
                    nowMs += 1_001L
                    assertEquals(0, watchdog.reconcileExpired())
                }
            }
        }
    }

    for (expiredLease in listOf(false, true)) {
        test("parked queued controls are woken without recovery (expired lease=$expiredLease)") {
            WatchdogFixture().use { fixture ->
                with(fixture) {
                    if (expiredLease) startBoundTurn()
                    val compact = TurnControl.Compact("queued", revertClock)
                    store.enqueueControl(agentId, compact)
                    wakeups.clear()
                    nowMs += 1_001L

                    assertEquals(1, watchdog { snapshot(WatchdogAgentPhase.Parked) }.reconcileExpired())
                    assertEquals(listOf(compact), controls())
                    assertEquals(listOf(agentId), wakeups)
                    assertTrue(evictions.isEmpty())
                }
            }
        }
    }

    test("recovery appends behind queued controls, does not replay a dequeued control, and does not duplicate Resume") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                val lease = startBoundTurn()
                store.enqueueControl(agentId, TurnControl.Compact("already-dequeued", revertClock))
                val claim = assertNotNull(store.peekHeadEntry(agentId, lease)).toDequeueCandidate()
                assertTrue(store.dequeueHead(agentId, lease, claim))
                val queued = TurnControl.Compact("still-queued", revertClock)
                store.enqueueControl(agentId, queued)
                nowMs += 501L

                val watchdog = watchdog { snapshot(WatchdogAgentPhase.NeedsResume) }
                assertEquals(1, watchdog.reconcileExpired())
                val firstQueue = controls()
                assertEquals(2, firstQueue.size)
                assertEquals(queued, firstQueue.first())
                assertEquals(ResumeReason.RecoveryAfterDisconnect, assertIs<TurnControl.Resume>(firstQueue.last()).reason)
                nowMs += 1_001L
                assertEquals(1, watchdog.reconcileExpired())
                assertEquals(firstQueue, controls())
            }
        }
    }

    for (phase in listOf(WatchdogAgentPhase.Parked, WatchdogAgentPhase.NeedsResume)) {
        test("expired explicit Stop at $phase puts FailTurn before previously queued work") {
            WatchdogFixture().use { fixture ->
                with(fixture) {
                    val lease = startBoundTurn()
                    val queued = TurnControl.Compact("keep-queued", revertClock)
                    store.enqueueControl(agentId, queued)
                    assertEquals(StopResult.Requested, store.signalCancel(agentId, lease))
                    nowMs += 501L

                    val watchdog = watchdog { snapshot(phase) }
                    assertEquals(1, watchdog.reconcileExpired())
                    val recovery = assertIs<TurnControl.FailTurn>(controls().first())
                    assertEquals("Turn cancelled.", recovery.message)
                    assertEquals(queued, controls().last())
                    assertTrue(evictions.isEmpty())
                    assertEquals(listOf(agentId), wakeups)
                }
            }
        }
    }

    test("expired explicit Stop at ToolPending wakes FailTurn") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                val lease = startBoundTurn()
                assertEquals(StopResult.Requested, store.signalCancel(agentId, lease))
                nowMs += 501L

                val watchdog = watchdog {
                    assertEquals(TurnState.NotActive, store.getTurnState(it))
                    snapshot(WatchdogAgentPhase.ToolPending)
                }
                assertEquals(1, watchdog.reconcileExpired())
                val clear = assertIs<TurnControl.FailTurn>(controls().single())
                assertEquals(revertClock, clear.targetEpoch)
                assertEquals("Turn cancelled.", clear.message)
                assertEquals(listOf(agentId), wakeups)
                assertTrue(evictions.isEmpty())

                // If the wakeup is lost, re-claim and wake the same queued cleanup.
                nowMs += 1_001L
                assertEquals(1, watchdog.reconcileExpired())
                assertEquals(listOf(clear), controls())
                assertEquals(listOf(agentId, agentId), wakeups)
            }
        }
    }

    test("unbound expired lease is cleaned up without inventing a turn clock") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                store.startTurn(agentId, TurnLeaseId("unbound"))
                nowMs += 501L
                assertEquals(1, watchdog { snapshot(WatchdogAgentPhase.Parked) }.reconcileExpired())
                assertTrue(evictions.isEmpty())
            }
        }
    }

    test("competing Watchdogs only evict and report the claimed Turn once") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                startBoundTurn()
                nowMs += 501L
                val inspectEntered = CompletableDeferred<Unit>()
                val finishInspect = CompletableDeferred<Unit>()
                val inspecting = watchdog {
                    inspectEntered.complete(Unit)
                    finishInspect.await()
                    snapshot(WatchdogAgentPhase.Parked)
                }
                val competing = watchdog { error("competing Watchdog should not inspect the claimed Agent") }
                coroutineScope {
                    val first = async(start = CoroutineStart.UNDISPATCHED) { inspecting.reconcileExpired() }
                    assertTrue(inspectEntered.isCompleted)
                    assertEquals(0, competing.reconcileExpired())
                    finishInspect.complete(Unit)
                    assertEquals(1, first.await())
                }
                assertEquals(listOf(agentId to turnClock), evictions)
            }
        }
    }

    test("new lease is blocked by TurnRecoveryPendingException while Watchdog holds an unsettled claim") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                startBoundTurn()
                nowMs += 501L
                val freshLease = TurnLeaseId("fresh")
                val watchdog = watchdog {
                    assertFailsWith<TurnRecoveryPendingException> { store.startTurn(it, freshLease) }
                    snapshot(WatchdogAgentPhase.Parked)
                }
                assertEquals(1, watchdog.reconcileExpired())
                assertEquals(TurnState.NotActive, store.getTurnState(agentId))
                assertEquals(listOf(agentId to turnClock), evictions)
                assertTrue(wakeups.isEmpty())
                // After Watchdog disarms cleanly, a fresh lease can start immediately.
                store.startTurn(agentId, freshLease)
                assertEquals(freshLease, assertIs<TurnState.Active>(store.getTurnState(agentId)).leaseId)
            }
        }
    }

    test("sealedTurnClock from PG stopIfLeaseMatches settles unbound Cancelling lease when error already committed") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                val lease = store.startTurn(agentId, TurnLeaseId("unbound-pg-bound")).leaseId
                assertEquals(StopResult.Requested, store.signalCancel(agentId, lease))
                nowMs += 501L
                val watchdog = watchdogByEntry { entry ->
                    assertEquals(lease, entry.expiredTurn?.leaseId)
                    assertEquals(null, entry.expiredTurn?.turnClock)
                    snapshot(
                        WatchdogAgentPhase.Parked,
                        isError = true,
                        lastErrorTurnClock = TurnClock(12L),
                        sealedTurnClock = TurnClock(12L),
                    )
                }
                assertEquals(1, watchdog.reconcileExpired())
                assertTrue(controls().isEmpty(), "PG-matched sealedTurnClock proves Stop already settled")
                assertEquals(listOf(agentId to TurnClock(12L)), evictions)
            }
        }
    }

    test("expired Cancelling lease with null turnClock never matches null lastErrorTurnClock and emits FailTurn") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                val lease = store.startTurn(agentId, TurnLeaseId("unbound-stop")).leaseId
                assertEquals(StopResult.Requested, store.signalCancel(agentId, lease))
                nowMs += 501L
                val watchdog = watchdog {
                    snapshot(WatchdogAgentPhase.Parked, isError = true, lastErrorTurnClock = null)
                }
                assertEquals(1, watchdog.reconcileExpired())
                val recovery = assertIs<TurnControl.FailTurn>(controls().single())
                assertEquals("stop-recovery:unbound-stop", recovery.commandId)
                assertEquals(listOf(agentId), wakeups)
                assertTrue(evictions.isEmpty())
            }
        }
    }

    test("expired Cancelling lease with older lastErrorTurnClock still emits FailTurn") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                val lease = startBoundTurn()
                assertEquals(StopResult.Requested, store.signalCancel(agentId, lease))
                nowMs += 501L
                val watchdog = watchdog {
                    snapshot(WatchdogAgentPhase.Parked, isError = true, lastErrorTurnClock = TurnClock(turnClock.value - 1L))
                }
                assertEquals(1, watchdog.reconcileExpired())
                val recovery = assertIs<TurnControl.FailTurn>(controls().single())
                assertEquals("stop-recovery:original", recovery.commandId)
                assertEquals(listOf(agentId), wakeups)
            }
        }
    }

    test("settled Stop preserves queued FailTurns for worker PG ACK and wakes remaining controls without injecting another FailTurn") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                val lease = startBoundTurn()
                val followUp = TurnControl.Compact("after-stop", revertClock)
                val staleFail = TurnControl.FailTurn("stale-fail-1", revertClock, "old")
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(agentId, followUp))
                assertEquals(
                    ControlAdmission.Accepted,
                    store.enqueueControl(agentId, staleFail, ControlDeduplicationScope.System),
                )
                assertEquals(StopResult.Requested, store.signalCancel(agentId, lease))
                nowMs += 501L

                val watchdog = watchdog {
                    snapshot(WatchdogAgentPhase.Parked, isError = true, lastErrorTurnClock = turnClock)
                }
                assertEquals(1, watchdog.reconcileExpired())
                assertEquals(listOf(staleFail, followUp), controls())
                assertEquals(listOf(agentId), wakeups)
                assertTrue(evictions.isEmpty())
                // Handoff cleared states/claims so worker can immediately startTurn to ACK stale FailTurn and run followUp.
                val nextLease = store.startTurn(agentId, TurnLeaseId("after-settled-stop")).leaseId
                assertEquals(nextLease, assertIs<TurnState.Active>(store.getTurnState(agentId)).leaseId)
            }
        }
    }

    test("settled Stop with empty queue disarms Watchdog without waking") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                val lease = startBoundTurn()
                assertEquals(StopResult.Requested, store.signalCancel(agentId, lease))
                nowMs += 501L

                val watchdog = watchdog {
                    snapshot(WatchdogAgentPhase.Parked, isError = true, lastErrorTurnClock = turnClock)
                }
                assertEquals(1, watchdog.reconcileExpired())
                assertTrue(controls().isEmpty())
                assertTrue(wakeups.isEmpty())
                assertEquals(listOf(agentId to turnClock), evictions)
            }
        }
    }

    test("non-Cancelling expired Error agent wakes queued controls via Decision B and disarms only when empty") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                startBoundTurn()
                val followUp = TurnControl.Resume("retry-after-error", revertClock)
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(agentId, followUp))
                nowMs += 501L

                val watchdog = watchdog {
                    snapshot(WatchdogAgentPhase.Parked, isError = true, lastErrorTurnClock = turnClock)
                }
                assertEquals(1, watchdog.reconcileExpired())
                assertEquals(listOf(followUp), controls())
                assertEquals(listOf(agentId), wakeups)
                assertTrue(evictions.isEmpty())

                // When queue is empty and non-Cancelling Error expires, Watchdog disarms cleanly.
                val lease2 = store.startTurn(agentId, TurnLeaseId("drain")).leaseId
                assertTrue(store.dequeueHead(agentId, lease2, assertNotNull(store.peekHeadEntry(agentId, lease2)).toDequeueCandidate()))
                val active2 = assertIs<TurnState.Active>(store.getTurnState(agentId))
                assertTrue(store.transitionTurnState(agentId, active2, active2.copy(turnClock = TurnClock(8L))))
                nowMs += 501L
                wakeups.clear()
                assertEquals(1, watchdog.reconcileExpired())
                assertTrue(controls().isEmpty())
                assertTrue(wakeups.isEmpty())
                assertEquals(listOf(agentId to TurnClock(8L)), evictions)
            }
        }
    }

    test("concurrent enqueueControl during Cancelling inspection preserves claim so Watchdog emits FailTurn") {
        WatchdogFixture().use { fixture ->
            with(fixture) {
                val lease = startBoundTurn()
                assertEquals(StopResult.Requested, store.signalCancel(agentId, lease))
                nowMs += 501L
                val concurrent = TurnControl.Compact("concurrent-work", revertClock)
                val watchdog = watchdog {
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(it, concurrent))
                    assertTrue(wakeups.isEmpty(), "enqueue during Cancelling claim must not preempt Watchdog")
                    snapshot(WatchdogAgentPhase.NeedsResume)
                }
                assertEquals(1, watchdog.reconcileExpired())
                assertEquals(2, controls().size)
                assertIs<TurnControl.FailTurn>(controls().first())
                assertEquals(concurrent, controls().last())
                assertEquals(listOf(agentId), wakeups)
            }
        }
    }
}
