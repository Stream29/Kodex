package io.github.stream29.kodex.agentturn.test

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.StopInputPolicy
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnHasPendingControlsException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseState
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnReleaseResult
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

private fun assertEq(expected: Any?, actual: Any?, label: String = "") {
    if (expected != actual) {
        val prefix = if (label.isNotEmpty()) "$label: " else ""
        throw AssertionError("${prefix}expected <$expected> but was <$actual>")
    }
}

private fun assertTrueCheck(condition: Boolean, message: String) {
    if (!condition) throw AssertionError(message)
}

private suspend inline fun <reified T : Throwable> assertThrows(
    label: String = "",
    block: () -> Unit,
): T {
    try {
        block()
    } catch (e: Throwable) {
        if (e is T) return e
        throw AssertionError("$label: expected ${T::class.simpleName} but caught ${e::class.simpleName}: ${e.message}", e)
    }
    throw AssertionError("$label: expected ${T::class.simpleName} but nothing was thrown")
}

private fun userSteer(cmdId: String, text: String, targetEpoch: Long? = null): TurnControl.Steer =
    TurnControl.Steer(
        commandId = cmdId,
        targetEpoch = targetEpoch,
        events = listOf(StableUserMessage(content = listOf(ContentItem.InputText(text)))),
    )

/**
 * Reusable contract verification scenarios shared across `InMemoryTurnStore` and external
 * [TurnStore] implementations (such as Redis).
 */
public object TurnStoreContractTests {
    public suspend fun testFifoClaimsAndScopedStop(store: TurnStore, advanceMs: suspend (Long) -> Unit) {
        val agent = AgentId(117)
        val epoch = 9_007_199_254_740_993L
        val first = userSteer("first", "a", epoch)
        val compact = TurnControl.Compact("compact", epoch)
        val second = userSteer("second", "b", epoch)
        val third = userSteer("third", "c", epoch)
        val later = userSteer("later", "d", epoch)
        val secondRaw = TurnControlJson.encodeToString(TurnControl.serializer(), second)
        assertEq(ControlAdmission.Accepted, store.submitControl(agent, first))
        assertEq(ControlAdmission.Accepted, store.submitControl(agent, compact))
        val old = store.startTurn(agent, "first-lease").leaseId
        assertEq(ControlAdmission.Accepted, store.submitControl(agent, second))
        assertEq(ControlAdmission.Accepted, store.submitControl(agent, third))
        assertEq(ControlAdmission.PayloadConflict, store.submitControl(agent, second.copy(targetEpoch = epoch - 1)))
        assertEq(ControlAdmission.Accepted, store.submitControl(agent, second))
        assertEq(listOf(first), store.claimLeadingSteers(agent, old).map { it.control })
        assertEq(first, store.claimHead(agent, old)?.control)
        assertEq(false, store.ackHead(agent, old, compact.commandId))
        assertEq(false, store.ackHead(agent, TurnLeaseId("stale"), first.commandId))
        assertEq(TurnReleaseResult.PendingWork, store.releaseIfIdle(agent, old))
        assertEq(true, store.ackHead(agent, old, first.commandId))
        assertEq(compact, store.peekHead(agent)?.control)
        assertEq(emptyList<TurnControl>(), store.claimLeadingSteers(agent, old).map { it.control })
        assertEq(StopResult.LeaseChanged, store.stop(agent, null))
        assertEq(StopResult.LeaseChanged, store.stop(agent, TurnLeaseId("stale")))
        assertEq(StopResult.Requested, store.stop(agent, old, StopInputPolicy.CancelQueuedUserInputs))
        assertEq(second, store.peekStoppedInput(agent, old)?.control)
        assertEq(secondRaw, store.peekStoppedInput(agent, old)?.raw, "Stop preserves raw queued JSON")
        assertEq(false, store.ackStoppedInput(agent, old, third.commandId))
        assertEq(ControlAdmission.PayloadConflict, store.submitControl(agent, second.copy(targetEpoch = null)))
        assertEq(ControlAdmission.Accepted, store.submitControl(agent, later))
        assertEq(StopResult.AlreadyRequested, store.stop(agent, old, StopInputPolicy.CancelQueuedUserInputs))
        assertThrows<TurnCancellingException> { store.claimHead(agent, old) }
        assertEq(listOf(compact, later), store.observeControls(agent).first().commands)
        advanceMs(15_000L)
        assertTrueCheck(store.claimExpiredWatchdog().any { it.agentId == agent }, "Stop receipts survive owner eviction")
        val replacement = store.startTurn(agent, "replacement-lease").leaseId
        assertEq(false, store.ackStoppedInput(agent, old, second.commandId))
        assertEq(false, store.ackHead(agent, old, compact.commandId))
        assertThrows<TurnInvalidException> { store.claimHead(agent, old) }
        assertEq(true, store.ackStoppedInput(agent, replacement, second.commandId))
        assertEq(true, store.ackStoppedInput(agent, replacement, third.commandId))
        assertEq(true, store.ackHead(agent, replacement, compact.commandId))
        assertEq(listOf(later), store.claimLeadingSteers(agent, replacement).map { it.control })
        assertEq(TurnReleaseResult.ReleasedAndWoken, store.releaseAndWake(agent, replacement))
        val last = store.startTurn(agent, "last-lease").leaseId
        assertEq(true, store.ackHead(agent, last, later.commandId))
        assertEq(TurnReleaseResult.Released, store.releaseIfIdle(agent, last))
        assertEq(StopResult.NoActiveLease, store.stop(agent, last))
    }

    public suspend fun testStartTurnAndHeartbeat(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    ) {
        val agent = AgentId(101)
        assertEq(null, store.getTurnState(agent), "initial state")

        val lease1 = store.startTurn(agent, "turn-1")
        assertEq("turn-1", lease1.turnId, "lease turnId")
        assertEq(TurnLeaseState("turn-1", cancelling = false), store.getTurnState(agent), "state after start")

        assertThrows<TurnAlreadyActiveException>("duplicate startTurn") {
            store.startTurn(agent, "turn-2")
        }
        assertThrows<TurnInvalidException>("heartbeat wrong turnId") {
            store.heartbeatTurn(agent, "turn-2")
        }

        advanceMs(1_000L)
        val lease2 = store.heartbeatTurn(agent, "turn-1")
        assertEq("turn-1", lease2.turnId, "heartbeat turnId")
        assertTrueCheck(
            lease2.deadlineEpochMs > lease1.deadlineEpochMs,
            "heartbeat should advance deadline (${lease2.deadlineEpochMs} > ${lease1.deadlineEpochMs})",
        )

        store.finishTurn(agent, "turn-1", force = false)
        assertEq(null, store.getTurnState(agent), "state after finish")
        assertThrows<TurnInvalidException>("heartbeat after finish") {
            store.heartbeatTurn(agent, "turn-1")
        }
    }

    public suspend fun testEnqueueControlIdempotencyAndSubscriptions(store: TurnStore): Unit = coroutineScope {
        val agent = AgentId(104)
        val traceparent = "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01"
        val steer1 = userSteer("cmd-1", "first").copy(traceparent = traceparent)
        val steer2 = userSteer("cmd-2", "second")

        val subscribed = CompletableDeferred<Unit>()
        val sawTwoControls = CompletableDeferred<List<String>>()
        val collector = async {
            store.subscribeControls(agent).collect { list ->
                if (!subscribed.isCompleted) subscribed.complete(Unit)
                if (list.size == 2) {
                    sawTwoControls.complete(list.map { it.control.commandId })
                }
            }
        }
        try {
            withTimeout(5.seconds) { subscribed.await() }
            val raw1 = store.enqueueControl(agent, steer1)
            // Idempotent retry with same commandId must not duplicate.
            val raw1Dup = store.enqueueControl(agent, steer1.copy(
                traceparent = "00-1123456789abcdef0123456789abcdef-0123456789abcdef-01",
            ))
            assertEq(raw1, raw1Dup, "idempotent retry preserves original raw and traceparent")
            assertEq(traceparent,
                store.peekControl(agent)?.control?.traceparent, "original traceparent is retained")
            assertEq(1, store.listControls(agent).size, "no duplicate queued")

            store.enqueueControl(agent, steer2)
            val ids = withTimeout(5.seconds) { sawTwoControls.await() }
            assertEq(listOf("cmd-1", "cmd-2"), ids, "control subscription saw both")
            assertEq(2, store.listPendingSteers(agent).size, "listPendingSteers count")
        } finally {
            collector.cancel()
        }
    }

    public suspend fun testEnqueueControlIfIdle(store: TurnStore) {
        val agent = AgentId(105)
        val resume = TurnControl.Resume(commandId = "resume-1", targetEpoch = 1L)
        assertTrueCheck(store.enqueueControlIfIdle(agent, resume), "enqueue when idle")
        assertEq(1, store.listControls(agent).size, "queued when idle")

        store.startTurn(agent, "active-turn")
        val resume2 = TurnControl.Resume(commandId = "resume-2", targetEpoch = 1L)
        assertEq(false, store.enqueueControlIfIdle(agent, resume2), "rejected when active")
        assertEq(1, store.listControls(agent).size, "not enqueued when active")
        store.finishTurn(agent, "active-turn", force = true)
    }

    public suspend fun testSignalCancelWithExactTurnId(store: TurnStore): Unit = coroutineScope {
        val agent = AgentId(106)
        assertEq(false, store.signalCancel(agent), "cancel when idle returns false")

        store.startTurn(agent, "turn-a")
        // Wrong expectedTurnId must NOT cancel.
        assertEq(false, store.signalCancel(agent, expectedTurnId = "turn-other"), "wrong turnId rejected")
        assertEq(TurnLeaseState("turn-a", cancelling = false), store.getTurnState(agent), "still not cancelling")

        val subscribed = CompletableDeferred<Unit>()
        val sawCancelling = CompletableDeferred<TurnLeaseState>()
        val watcher = async {
            store.subscribeTurnState(agent).collect { st ->
                if (!subscribed.isCompleted) subscribed.complete(Unit)
                if (st?.cancelling == true) sawCancelling.complete(st)
            }
        }
        try {
            withTimeout(5.seconds) { subscribed.await() }
            assertEq(true, store.signalCancel(agent, expectedTurnId = "turn-a"), "matching turnId cancels")
            assertEq(false, store.signalCancel(agent, expectedTurnId = "turn-a"), "second cancel is no-op")
            val observed = withTimeout(5.seconds) { sawCancelling.await() }
            assertEq(TurnLeaseState("turn-a", cancelling = true), observed, "observed cancelling state")
        } finally {
            watcher.cancel()
        }

        // finishTurn(force = false) rejects cancelling lease.
        assertThrows<TurnCancellingException>("finishTurn(false) rejects cancelling") {
            store.finishTurn(agent, "turn-a", force = false)
        }
        store.finishTurn(agent, "turn-a", force = true)
        assertEq(null, store.getTurnState(agent), "idle after force finish")
    }

    public suspend fun testFinishTurnPendingControlsAndForceRearm(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    ) {
        val agent = AgentId(107)
        store.startTurn(agent, "turn-fin")
        store.enqueueControl(agent, userSteer("cmd-pending", "wait"))

        assertThrows<TurnHasPendingControlsException>("finishTurn(false) rejects pending controls") {
            store.finishTurn(agent, "turn-fin", force = false)
        }
        assertEq(TurnLeaseState("turn-fin", cancelling = false), store.getTurnState(agent), "still active")

        // Force finish releases lease AND re-arms watchdog because controls remain.
        store.finishTurn(agent, "turn-fin", force = true)
        assertEq(null, store.getTurnState(agent), "idle after force finish")
        assertTrueCheck(store.hasPendingControls(agent), "controls preserved")

        // Queued-only agent must NOT appear in listActiveAgentIds.
        assertTrueCheck(agent !in store.listActiveAgentIds(), "queued-only agent is idle")

        // Advance past claimTtlMs -> watchdog should claim this agent because force-finish re-armed it!
        advanceMs(15_000L)
        val claimed = store.claimExpiredWatchdog()
        assertTrueCheck(claimed.any { it.agentId == agent }, "re-armed agent claimed by watchdog")
    }

    public suspend fun testReleaseTurnForRecovery(store: TurnStore, advanceMs: suspend (Long) -> Unit) {
        val interrupted = AgentId(113)
        val stopped = AgentId(114)
        val stoppedWithControls = AgentId(115)
        val active = AgentId(116)
        store.startTurn(interrupted, "interrupted")
        store.startTurn(stopped, "stopped")
        store.startTurn(stoppedWithControls, "stopped-with-controls")
        store.startTurn(active, "replacement")

        assertThrows<TurnInvalidException>("stale release cannot hand back a replacement lease") {
            store.releaseTurnForRecovery(active, "stale")
        }
        store.signalCancel(stopped, "stopped")
        assertThrows<TurnCancellingException>("stop wins over recovery release") {
            store.releaseTurnForRecovery(stopped, "stopped")
        }
        store.signalCancel(stoppedWithControls, "stopped-with-controls")
        val next = userSteer("next", "queued next input")
        store.enqueueControl(stoppedWithControls, next)

        store.releaseTurnForRecovery(interrupted, "interrupted")
        assertEq(null, store.getTurnState(interrupted), "interrupted lease is released")
        assertTrueCheck(store.listControls(interrupted).isEmpty(), "handoff queues no command")
        val immediate = store.claimExpiredWatchdog().single()
        assertEq(interrupted, immediate.agentId, "handoff can be claimed before original lease expiry")
        assertTrueCheck(store.removeWatchdogIfClaimed(immediate), "immediate claim is valid")
        assertEq(TurnLeaseState("replacement", false), store.getTurnState(active), "replacement still owns lease")

        advanceMs(15_000)
        assertEq(
            setOf(active, stoppedWithControls),
            store.claimExpiredWatchdog().map { it.agentId }.toSet(),
            "an expired Stop is not recovered, but separately queued input is retained",
        )
        assertEq(null, store.getTurnState(stopped), "expired Stop lease is evicted")
        assertEq(listOf(next), store.listControls(stoppedWithControls).map { it.control }, "queued work survives")
    }

    public suspend fun testControlQueueAckRemoveBatchPruneClear(store: TurnStore) {
        val agent = AgentId(108)
        val largeEpochLow = 9_007_199_254_740_992L // 2^53
        val largeEpochHigh = 9_007_199_254_740_993L // 2^53 + 1 (identical in IEEE 754 double!)

        val r1 = store.enqueueControl(agent, userSteer("c1", "one", targetEpoch = 1L))
        val r2 = store.enqueueControl(agent, userSteer("c2", "two", targetEpoch = largeEpochLow))
        val r3 = store.enqueueControl(agent, userSteer("c3", "three", targetEpoch = largeEpochHigh))
        val r4 = store.enqueueControl(agent, TurnControl.Resume(commandId = "c4", targetEpoch = null))

        assertEq("c1", store.peekControl(agent)?.control?.commandId, "peek head")
        assertEq(false, store.ackControlHead(agent, r2), "ack wrong head fails")
        assertEq(true, store.ackControlHead(agent, r1), "ack matching head succeeds")
        assertEq(3, store.listControls(agent).size, "3 remain")

        // Lossless 64-bit decimal prune: maxEpoch = 2^53 drops 2^53 but MUST KEEP 2^53 + 1 and null!
        val pruned = store.pruneControls(agent, maxEpoch = largeEpochLow)
        assertEq(listOf("c2"), pruned.map { it.control.commandId }, "lossless 64-bit prune")
        assertEq(listOf("c3", "c4"), store.listControls(agent).map { it.control.commandId }, "kept newer & null")

        assertEq(true, store.removeControlMatching(agent, r3), "remove matching")
        assertEq(false, store.removeControlMatching(agent, r3), "remove again returns false")
        assertEq(1, store.removeControlsBatch(agent, listOf(r4, "missing")), "batch remove")
        assertEq(false, store.hasPendingControls(agent), "empty after batch remove")

        store.enqueueControl(agent, userSteer("c5", "five"))
        val cleared = store.clearControls(agent)
        assertEq(listOf("c5"), cleared.map { it.control.commandId }, "clear returns drained")
        assertEq(false, store.hasPendingControls(agent), "empty after clear")
    }

    public suspend fun testWatchdogClaimAndConditionalRemove(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    ) {
        val agent = AgentId(109)
        store.startTurn(agent, "expiring-turn")
        advanceMs(6_000L)

        val claimed = store.claimExpiredWatchdog()
        val entry = claimed.firstOrNull { it.agentId == agent }
            ?: throw AssertionError("Expected $agent in claimed watchdog entries: $claimed")
        assertEq(null, store.getTurnState(agent), "evicted to idle")

        // If controls exist, removeWatchdogIfClaimed must return false (LLEN > 0).
        val raw = store.enqueueControl(agent, TurnControl.Resume(commandId = "r-guard"))
        assertEq(false, store.removeWatchdogIfClaimed(entry), "cannot remove watchdog when controls pending")

        store.removeControlMatching(agent, raw)
        assertEq(false, store.removeWatchdogIfClaimed(WatchdogEntry(agent, entry.expectedDeadlineMs + 1)), "wrong score")
        assertEq(true, store.removeWatchdogIfClaimed(entry), "remove succeeds when idle and no controls")
    }

    public suspend fun testWatchdogDiscardFencesStaleClaims(
        store: TurnStore,
        advanceMs: suspend (Long) -> Unit,
    ) {
        val agent = AgentId(113)
        val original = store.startTurn(agent, "expired")
        val input = userSteer("legacy-input", "awaiting Stop settlement")
        val resume = TurnControl.Resume("old-resume")
        store.enqueueControl(agent, input)
        assertEq(StopResult.Requested, store.stop(agent, original.leaseId, StopInputPolicy.CancelQueuedUserInputs))
        store.enqueueControl(agent, resume)

        advanceMs(6_000L)
        val stale = store.claimExpiredWatchdog().single()
        val fresh = store.startTurn(agent, "fresh")
        assertEq(false, store.discardWatchdogWorkIfClaimed(stale), "cannot discard a live owner's work")
        assertEq(input, store.peekStoppedInput(agent, fresh.leaseId)?.control)
        assertEq(resume, store.peekControl(agent)?.control)
        store.releaseAndWake(agent, fresh.leaseId)
        assertEq(false, store.discardWatchdogWorkIfClaimed(stale), "same deadline does not restore a stale claim")
        assertEq(true, store.hasPendingControls(agent))

        advanceMs(11_000L)
        val claimed = store.claimExpiredWatchdog().single()
        assertEq(true, store.discardWatchdogWorkIfClaimed(claimed))
        assertEq(false, store.hasPendingControls(agent))
        assertEq(false, store.discardWatchdogWorkIfClaimed(claimed), "the claim was disarmed")
        advanceMs(11_000L)
        assertEq(emptyList<WatchdogEntry>(), store.claimExpiredWatchdog())
    }

    public suspend fun testActiveTurnAgentsSubscriptionAndDelete(store: TurnStore): Unit = coroutineScope {
        val a1 = AgentId(110)
        val a2 = AgentId(111)
        val queuedOnly = AgentId(112)

        store.enqueueControl(queuedOnly, TurnControl.Resume(commandId = "q-only"))
        assertEq(emptySet<AgentId>(), store.listActiveAgentIds(), "queued-only is not active")

        val subscribed = CompletableDeferred<Unit>()
        val sawA1 = CompletableDeferred<Set<AgentId>>()
        val sawEmpty = CompletableDeferred<Set<AgentId>>()
        val sub = async {
            var hadA1 = false
            store.subscribeActiveTurnAgents().collect { active ->
                if (!subscribed.isCompleted) subscribed.complete(Unit)
                if (a1 in active) {
                    hadA1 = true
                    sawA1.complete(active)
                } else if (hadA1 && active.isEmpty()) {
                    sawEmpty.complete(active)
                }
            }
        }
        try {
            withTimeout(5.seconds) { subscribed.await() }
            store.startTurn(a1, "t1")
            val active1 = withTimeout(5.seconds) { sawA1.await() }
            assertTrueCheck(a1 in active1 && queuedOnly !in active1, "a1 active, queuedOnly idle")

            // Cancelling lease remains active until finished/deleted.
            store.signalCancel(a1, "t1")
            assertTrueCheck(a1 in store.listActiveAgentIds(), "cancelling lease stays active")

            store.deleteAgentState(a1)
            val empty = withTimeout(5.seconds) { sawEmpty.await() }
            assertEq(emptySet<AgentId>(), empty, "deleteAgentState clears active set")

            store.startTurn(a2, "t2")
            assertTrueCheck(a2 in store.listActiveAgentIds(), "a2 isolated and active")
            store.finishTurn(a2, "t2", force = true)
            assertEq(emptySet<AgentId>(), store.listActiveAgentIds(), "empty after finish")
        } finally {
            sub.cancel()
        }
    }
}
