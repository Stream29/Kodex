package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AcpPreemptDecision
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.*
import kotlin.time.Instant

private class WaitStorage(
    base: MutableKodexAgentStorage = InMemoryKodexAgentStorage(testSettings, testAgent),
) : MutableKodexAgentStorage by base, DynamicEventAgentStorage {
    var row: UnconsumedAcpWaitRecord? = null
    var inbound = 0
    var crashAfterCommit = false
    override suspend fun listUnconsumedAcpWaits() = listOfNotNull(row)
    override suspend fun consumeSealedAcpWaitIfAt(
        revertClock: RevertClock, turnClock: TurnClock, expectedLeaseId: String?,
        awaitId: AwaitId, outcome: EventOutcome, timestamp: Instant,
    ): SealedAcpWaitConsumptionResult {
        assertEquals("new", expectedLeaseId)
        val wait = row ?: return SealedAcpWaitConsumptionResult(true, null)
        assertEquals(wait.awaitId, awaitId)
        assertEquals(wait.outcome, outcome)
        inbound++
        row = null
        if (crashAfterCommit) error("lost PG receipt")
        return SealedAcpWaitConsumptionResult(false, inbound)
    }
    override suspend fun closeArbitratedAcpWaits(
        closableWaits: Collection<Pair<AcpWaitScopeKey, AwaitId>>, terminationReason: String, timestamp: Instant,
    ): Set<AwaitId> {
        val wait = row ?: return emptySet()
        check((wait.scope to wait.awaitId) in closableWaits)
        row = null
        return setOf(wait.awaitId)
    }
    override suspend fun inspectManagedWait(awaitId: AwaitId): ManagedWaitSnapshot? = error("no single reads")
    var inspections = 0
    override suspend fun inspectManagedWaits(awaitIds: Collection<AwaitId>): Map<AwaitId, ManagedWaitSnapshot> {
        inspections++
        return awaitIds.associateWith { ManagedWaitSnapshot(it, testAgent, null, null, null, row?.awaitId != it) }
    }
    override suspend fun markManagedWaitTerminatedOrConsumed(awaitId: AwaitId, terminationReason: String) =
        error("not a builtin")
    override suspend fun bindPendingSpawnTerminalIfAt(
        revertClock: RevertClock, turnClock: TurnClock, expectedLeaseId: String?, pending: PendingSpawnTerminal,
        dispatchTicket: String, environmentId: String, prepareDeadline: Instant, timestamp: Instant,
    ): BoundPendingSpawnTerminal = error("unexpected terminal")
    override suspend fun replacePendingWithTerminalAwaitIfAt(
        revertClock: RevertClock, turnClock: TurnClock, expectedLeaseId: String?, oldPending: PendingSpawnTerminal,
        startedAt: Instant, timeoutSeconds: Long, timestamp: Instant,
    ): TerminalAwaitTransition = error("unexpected terminal")
    override suspend fun settleBuiltinAwaitsBatchIfAt(
        revertClock: RevertClock, turnClock: TurnClock, expectedLeaseId: String?, targets: List<PendingRecord>,
        trailingCommits: List<AgentCommit>, trailingSourceEventIds: Map<Int, String>,
        buildCompletedCommit: (PendingRecord, EventOutcome?, Instant) -> AgentCommit.CompletedTool, timestamp: Instant,
    ): BuiltinAwaitBatchSettlementResult = error("unexpected builtin")
}

val acpWaitLifecycleTest by testSuite {
    test("resume before CAS rejects B; lost A receipt recovers winner without another claim") {
        coroutineScope {
            InMemoryTurnStore().use { base ->
                val storage = WaitStorage()
                val lease = base.startTurn(testAgent, TurnLeaseId("old")).leaseId
                val (_, frontier) = storage.beginTurn(leaseId = lease.value)
                val initial = TurnState.Active(lease)
                assertTrue(base.transitionTurnState(testAgent, initial,
                    initial.copy(turnClock = frontier.turnClock, phase = TurnPhase.RequestLlm())))
                val a = AwaitId(31)
                val b = AwaitId(32)
                val attempts = mutableListOf<AwaitId>()
                val store = object : TurnStore by base {
                    override suspend fun tryClaimAcpAwaitWinner(
                        agentId: AgentId, scope: AcpPromptScope, expectedControlsVersion: Long,
                        candidateIndex: Int, candidateRawToken: String, candidateAwaitId: AwaitId,
                        candidateCommandId: String, skippedPrecedingAwaitIds: Set<AwaitId>,
                    ): AcpWinnerClaimResult {
                        attempts += candidateAwaitId
                        if (candidateAwaitId == b) {
                            assertEquals(setOf(a), skippedPrecedingAwaitIds)
                            base.armOrResumeAcpWait(agentId, scope, a, AcpWaitTicket(1, 2, "resume"), 60_000)
                        } else assertTrue(skippedPrecedingAwaitIds.isEmpty())
                        val result = base.tryClaimAcpAwaitWinner(agentId, scope, expectedControlsVersion,
                            candidateIndex, candidateRawToken, candidateAwaitId, candidateCommandId, skippedPrecedingAwaitIds)
                        if (candidateAwaitId == b) return assertIs<AcpWinnerClaimResult.Rejected>(result)
                        assertIs<AcpWinnerClaimResult.Won>(result)
                        error("lost claim receipt")
                    }
                }
                val host = RuntimeProviderHost(storage, store, testAgent, lease, frontier, coroutineContext.job,
                    ControlsMirror(store, testAgent, lease), testClock(), null)
                val scope = checkNotNull(host.openAcpPromptScope("inv", 1, frontier.revertClock))
                for (id in listOf(a, b, AwaitId(33))) {
                    val ticket = AcpWaitTicket(0, 1, "first-${id.value}")
                    base.armOrResumeAcpWait(testAgent, scope, id, ticket, 60_000)
                    val event = TurnControl.AcpAwaitEvent("wait:${id.value}", scope.epoch, id, lease,
                        scope.turnClock, scope.promptSeq, EventOutcome.DeliveryFailed("gone"))
                    assertEquals(AcpControlAdmission.Accepted, base.enqueueAcpAwaitControl(testAgent, event))
                    if (id != b) base.pauseAcpWait(testAgent, scope, id, ticket)
                }
                val won = AcpPreemptDecision.AcpAwaitWon(a, "wait:31")
                assertEquals(won, host.evaluateAcpPreemption(scope))
                assertEquals(won, host.evaluateAcpPreemption(scope))
                assertEquals(won, host.evaluateAcpPreemption(scope, a to "wait:31"))
                assertEquals(listOf(b, a), attempts)
            }
        }
    }

    test("builtin identity and structured results") {
        val pending = pendingAwait("call").copy(awaitId = AwaitId(7))
        val result = EventOutcome.Occurred("id", testNow, """{"value":42}""")
        val command = TurnControl.BuiltinAwaitEvent("wait:7", RevertClock(1), AwaitId(7), "call", result)
        assertTrue(pending.matches(command))
        assertFalse(pending.matches(command.copy(awaitId = AwaitId(8))))
        assertFalse(pending.matches(command.copy(callId = "other")))
        assertEquals(AwaitEventOutput(testNow, eventId = "id", occurredAt = testNow,
            payload = TurnControlJson.parseToJsonElement(result.payloadJson)), result.awaitOutput(testNow))
        assertEquals(AwaitEventOutput(testNow, timedOut = true, eventId = "id", occurredAt = testNow),
            EventOutcome.TimedOut("id", testNow).awaitOutput(testNow))
        assertEquals(AwaitEventOutput(testNow, eventId = "id", retiredReason = "gone"),
            EventOutcome.Retired("id", "gone").awaitOutput(testNow))
        assertEquals(AwaitEventOutput(testNow, deliveryFailedReason = "failed"),
            EventOutcome.DeliveryFailed("failed").awaitOutput(testNow))
        assertEquals(AwaitEventOutput(testNow, interrupted = true), null.awaitOutput(testNow))
    }

    for (exit in listOf("replay", "consume", "drift", "stop", "revert", "fail_turn")) {
        test("paused wait yields to Steer, same-version live wins, then $exit") {
            coroutineScope {
                InMemoryTurnStore().use { store ->
                    val storage = WaitStorage()
                    val lease = store.startTurn(testAgent, TurnLeaseId("old")).leaseId
                    val (_, frontier) = storage.beginTurn(leaseId = lease.value)
                    val initial = TurnState.Active(lease)
                    assertTrue(store.transitionTurnState(testAgent, initial,
                        initial.copy(turnClock = frontier.turnClock, phase = TurnPhase.RequestLlm())))
                    val mirror = ControlsMirror(store, testAgent, lease).also { it.refresh() }
                    val host = RuntimeProviderHost(storage, store, testAgent, lease, frontier,
                        coroutineContext.job, mirror, testClock(), null)
                    val scope = checkNotNull(host.openAcpPromptScope("inv", 9007199254740993L, frontier.revertClock))
                    val id = AwaitId(27)
                    val outcome = EventOutcome.DeliveryFailed("gone")
                    val ticket = AcpWaitTicket(0, 1, "first")
                    storage.row = UnconsumedAcpWaitRecord(id, AcpWaitScopeKey(lease.value, scope.turnClock,
                        scope.promptSeq, scope.invocationId, scope.attachmentGeneration, scope.epoch), outcome)
                    val stale = steer("stale").copy(targetEpoch = RevertClock(frontier.revertClock.value + 1))
                    store.enqueueControl(testAgent, stale)
                    store.armOrResumeAcpWait(testAgent, scope, id, ticket, 60_000)
                    val control = TurnControl.AcpAwaitEvent("wait:27", scope.epoch, id, lease, scope.turnClock,
                        scope.promptSeq, outcome)
                    assertEquals(AcpControlAdmission.Accepted, store.enqueueAcpAwaitControl(testAgent, control))
                    store.pauseAcpWait(testAgent, scope, id, ticket)
                    store.enqueueControl(testAgent, steer("later"))
                    assertEquals(AcpPreemptDecision.NormalPreempt, host.evaluateAcpPreemption(scope))
                    val observer = launch(start = CoroutineStart.UNDISPATCHED) { mirror.observe() }
                    try {
                        withTimeout(3000) { host.observePreemptingControl().first() }
                        val wake = async(start = CoroutineStart.UNDISPATCHED) {
                            withTimeout(3000) { host.observePreemptingControl().drop(1).first() }
                        }
                        store.armOrResumeAcpWait(testAgent, scope, id, AcpWaitTicket(1, 2, "second"), 60_000)
                        wake.await()
                    } finally {
                        observer.cancelAndJoin()
                    }
                    val winner = id to control.commandId
                    val won = AcpPreemptDecision.AcpAwaitWon(id, control.commandId)
                    assertEquals(won, host.evaluateAcpPreemption(scope))
                    assertEquals(won, host.evaluateAcpPreemption(scope, winner))
                    host.sealAcpPromptScope(scope, winner)
                    host.phase(TurnPhase.Running)
                    assertEquals(scope.promptSeq, (store.getTurnState(testAgent) as TurnState.Active).promptSeq)
                    if (exit in listOf("stop", "revert", "fail_turn")) {
                        if (exit == "stop") store.signalCancel(testAgent, lease)
                        host.acp.terminating(scope.epoch) {
                            assertTrue(mirror.refresh().entries.any { it is QueuedControlEntry.Valid && it.sealedScope == scope })
                            if (exit == "revert") host.revert(1)
                        }
                        assertNull(storage.row)
                        assertTrue(mirror.refresh().commands.none { it is TurnControl.AcpAwaitEvent })
                        assertEquals(0, storage.inbound)
                    } else {
                        store.releaseAndWake(testAgent, lease)
                        val next = store.startTurn(testAgent, TurnLeaseId("new")).leaseId
                        val acks = mutableListOf<Triple<Long, Int, String>>()
                        val observed = object : TurnStore by store {
                            override suspend fun ackControl(
                                agentId: AgentId, leaseId: TurnLeaseId, rawToken: String,
                                expectedVersion: Long?, expectedIndex: Int?,
                            ): Boolean {
                                acks += Triple(checkNotNull(expectedVersion), checkNotNull(expectedIndex), rawToken)
                                if (exit == "drift" && acks.size == 1) {
                                    assertEquals(1, storage.inbound)
                                    assertTrue(mirrorForNext().dequeue(store.listRawControlsWithVersion(agentId),
                                        stale, ControlSelection.Head))
                                }
                                return store.ackControl(agentId, leaseId, rawToken, expectedVersion, expectedIndex)
                            }
                            private fun mirrorForNext() = ControlsMirror(store, testAgent, next)
                        }
                        val nextQueue = ControlsMirror(observed, testAgent, next)
                        val lifecycle = AcpWaitLifecycle(storage, observed, testAgent, next, testClock(), nextQueue)
                        lifecycle.recover()
                        if (exit != "drift") assertTrue(nextQueue.dequeue(nextQueue.refresh(), stale, ControlSelection.Head))
                        val snapshot = nextQueue.refresh()
                        val entry = snapshot.entries[if (exit == "drift") 1 else 0] as QueuedControlEntry.Valid
                        assertEquals(scope, entry.sealedScope)
                        if (exit == "replay") {
                            storage.crashAfterCommit = true
                            assertFailsWith<IllegalStateException> { lifecycle.consume(entry, frontier, snapshot.version) }
                            assertEquals(entry, nextQueue.refresh().entries.first())
                        }
                        assertTrue(lifecycle.consume(entry, frontier, snapshot.version))
                        if (exit == "drift") {
                            assertEquals(listOf(Triple(snapshot.version, 1, entry.rawToken),
                                Triple(snapshot.version + 1, 0, entry.rawToken)), acks)
                            assertTrue(storage.inspections > 0)
                        }
                        assertEquals(1, storage.inbound)
                        assertEquals("later", nextQueue.refresh().commands.single().commandId)
                    }
                }
            }
        }
    }
}
