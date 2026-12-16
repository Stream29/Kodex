package io.github.stream29.kodex.agentturn.redis

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryStatus
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.test.toDequeueCandidate
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.lettuce.core.KillArgs
import io.lettuce.core.XAddArgs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun faultSteer(id: String, epoch: RevertClock? = null, text: String = id): TurnControl.Steer =
    TurnControl.Steer(id, epoch, listOf(StableUserMessage(listOf(ContentItem.InputText(text)))))

private fun openFaultRedisClient(): SharedRedisClient {
    val uri = sequenceOf(System.getProperty("kodex.test.redis.uri"), System.getenv("KODEX_TEST_REDIS_URI"))
        .filterNotNull()
        .firstOrNull { it.isNotBlank() }
        ?: error("KODEX_TEST_REDIS_URI must be set to run RedisTurnFaultInjectionTest.")
    val password = System.getenv("KODEX_TEST_REDIS_PASSWORD")?.takeIf(String::isNotBlank)
    return SharedRedisClient.open(RedisConnectionConfig(uri = uri, password = password))
}

private fun faultKeys(): RedisTurnKeys = RedisTurnKeys("kodex:q05c:turn:${UUID.randomUUID()}")

private suspend fun cleanupAgentKeys(client: SharedRedisClient, keys: RedisTurnKeys, agents: List<AgentId>) {
    client.connectStrings().let { conn ->
        val toDelete = buildList {
            add(keys.watchdogKey)
            add(keys.watchdogStatesKey)
            add(keys.watchdogClaimsKey)
            add(keys.wakeupStreamKey)
            for (agent in agents) {
                add(keys.turnKey(agent))
                add(keys.controlsKey(agent))
                add(keys.controlsVersionKey(agent))
                add(keys.headKey(agent))
                add(keys.wakeupQueuedKey(agent))
            }
        }
        if (toDelete.isNotEmpty()) {
            conn.async().del(*toDelete.toTypedArray()).awaitRedisCancellable()
        }
    }
}

val redisTurnFaultInjectionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val sharedClient = testFixture { openFaultRedisClient() } closeWith { close() }

    test("crash before dequeue retains FIFO queue and Watchdog re-wakes replacement owner") {
        val client = sharedClient()
        val keys = faultKeys()
        val now = AtomicLong(1_000_000L)
        val leaseTtlMs = 5_000L
        val agent = AgentId(301)
        val first = faultSteer("cmd-before-1", RevertClock(1))
        val second = faultSteer("cmd-before-2", RevertClock(1))

        try {
            client.connectStrings().let { conn ->
                val raw = conn.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, leaseTtlMs = leaseTtlMs, nowMs = now::get).use { store ->
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, first))
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, second))
                    assertEquals(1L, raw.xlen(keys.wakeupStreamKey).awaitRedisCancellable())

                    val lease1 = store.startTurn(agent, TurnLeaseId("owner-1")).leaseId
                    val claimed = assertNotNull(store.peekHeadEntry(agent, lease1)).toDequeueCandidate()
                    assertEquals(first, claimed.control)
                    // Crash before dequeueHead: queue stays untouched and lease eventually expires.
                    assertEquals(listOf(first, second), store.listControlsWithVersion(agent).commands)

                    now.addAndGet(leaseTtlMs)
                    val expired = store.claimExpiredWatchdog().single()
                    assertEquals(agent, expired.agentId)
                    assertEquals(TurnState.Active(lease1), expired.expiredTurn)
                    assertEquals(listOf(first, second), store.listControlsWithVersion(agent).commands)

                    // Crashed owner-1 is fenced out of heartbeat and dequeue.
                    assertFailsWith<TurnInvalidException> { store.heartbeatTurn(agent, lease1) }
                    assertFailsWith<TurnInvalidException> { store.dequeueHead(agent, lease1, claimed) }

                    // Watchdog wakes replacement owner; owner-2 drains both commands in FIFO order.
                    assertTrue(store.wakeWatchdogWorkIfClaimed(expired))
                    assertEquals(2L, raw.xlen(keys.wakeupStreamKey).awaitRedisCancellable())

                    val lease2 = store.startTurn(agent, TurnLeaseId("owner-2")).leaseId
                    val c1 = assertNotNull(store.peekHeadEntry(agent, lease2)).toDequeueCandidate()
                    assertEquals(first, c1.control)
                    assertTrue(store.dequeueHead(agent, lease2, c1))

                    val c2 = assertNotNull(store.peekHeadEntry(agent, lease2)).toDequeueCandidate()
                    assertEquals(second, c2.control)
                    assertTrue(store.dequeueHead(agent, lease2, c2))

                    assertTrue(store.finishTurnIfIdle(agent, lease2))
                    assertEquals(TurnState.NotActive, store.getTurnState(agent))
                    assertEquals(emptyList(), store.listControlsWithVersion(agent).commands)
                }
            }
        } finally {
            cleanupAgentKeys(client, keys, listOf(agent))
        }
    }

    test("crash after dequeue before PG commit never replays command and Watchdog recovery avoids duplicates") {
        val client = sharedClient()
        val keys = faultKeys()
        val now = AtomicLong(2_000_000L)
        val leaseTtlMs = 5_000L
        val agent = AgentId(302)
        val original = faultSteer("cmd-at-most-once", RevertClock(1), text = "payload-v1")
        val conflicting = faultSteer("cmd-at-most-once", RevertClock(1), text = "payload-v2")

        try {
            RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, leaseTtlMs = leaseTtlMs, nowMs = now::get).use { store ->
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, original))
                val lease1 = store.startTurn(agent, TurnLeaseId("owner-crash")).leaseId
                val running = TurnState.Active(lease1, TurnClock(1), TurnPhase.RequestLlm())
                assertTrue(store.transitionTurnState(agent, TurnState.Active(lease1), running))

                val claim = assertNotNull(store.peekHeadEntry(agent, lease1)).toDequeueCandidate()
                assertTrue(store.dequeueHead(agent, lease1, claim))
                assertEquals(emptyList(), store.listControlsWithVersion(agent).commands)

                // Crash after dequeue before PG commit: dedup retains fingerprint without re-queuing.
                assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, original.copy(traceparent = "retry-1")))
                assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, conflicting))
                assertEquals(emptyList(), store.listControlsWithVersion(agent).commands)

                // Watchdog reclaims expired turn; without a recovery Resume, empty queue does not wake.
                now.addAndGet(leaseTtlMs)
                val entry = store.claimExpiredWatchdog().single()
                assertEquals(running, entry.expiredTurn)
                assertFalse(store.wakeWatchdogWorkIfClaimed(entry, recovery = null))

                // If durable PG history shows interrupted work, Watchdog injects one explicit recovery Resume and hands off.
                val recovery = TurnControl.Resume("recover-1", targetEpoch = RevertClock(1), interruptedAtIndex = 1)
                assertTrue(store.wakeWatchdogWorkIfClaimed(entry, recovery = recovery))
                assertEquals(listOf(recovery), store.listControlsWithVersion(agent).commands)

                // The handed-off claim is no longer active so reusing it returns false without duplicating recovery.
                val duplicateRecovery = TurnControl.Resume("recover-2", targetEpoch = RevertClock(1), interruptedAtIndex = 1)
                assertFalse(store.wakeWatchdogWorkIfClaimed(entry, recovery = duplicateRecovery))
                assertEquals(listOf(recovery), store.listControlsWithVersion(agent).commands)

                // A later Watchdog claim for the same epoch sees the existing Resume as already covered (no duplicate).
                now.addAndGet(10_000L)
                val reclaimed = store.claimExpiredWatchdog().single()
                assertNull(reclaimed.expiredTurn)
                assertTrue(store.wakeWatchdogWorkIfClaimed(reclaimed, recovery = duplicateRecovery))
                assertEquals(listOf(recovery), store.listControlsWithVersion(agent).commands)
            }
        } finally {
            cleanupAgentKeys(client, keys, listOf(agent))
        }
    }

    test("crash after PG commit before lease release blocks concurrent startTurn until Watchdog handoff and fences zombie") {
        val client = sharedClient()
        val keys = faultKeys()
        val now = AtomicLong(3_000_000L)
        val leaseTtlMs = 5_000L
        val agent = AgentId(303)
        val committedCmd = faultSteer("cmd-committed", RevertClock(1))
        val followUpCmd = faultSteer("cmd-followup", RevertClock(1))

        try {
            RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, leaseTtlMs = leaseTtlMs, nowMs = now::get).use { store ->
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, committedCmd))
                val lease1 = store.startTurn(agent, TurnLeaseId("owner-1")).leaseId
                val committedPhase = TurnState.Active(lease1, TurnClock(5), TurnPhase.ExecuteTool)
                assertTrue(store.transitionTurnState(agent, TurnState.Active(lease1), committedPhase))
                val c1 = assertNotNull(store.peekHeadEntry(agent, lease1)).toDequeueCandidate()
                assertTrue(store.dequeueHead(agent, lease1, c1))

                // Follow-up command arrives while owner-1 commits PG and then crashes before lease release.
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, followUpCmd))
                now.addAndGet(leaseTtlMs)
                // Even before Watchdog claims, an unrecovered expired state blocks concurrent startTurn.
                assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("owner-early")) }

                val claimed = store.claimExpiredWatchdog().single()
                assertEquals(committedPhase, claimed.expiredTurn)
                assertEquals(
                    TurnRecoveryStatus(liveTurn = null, retainedState = committedPhase, hasActiveClaim = true),
                    store.inspectTurnRecoveryState(agent),
                )
                // While Watchdog holds the expired turn claim, new owners are fenced with TurnRecoveryPendingException.
                assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("owner-blocked")) }

                // Watchdog hands off queued work atomically, clearing retained state & claim.
                assertTrue(store.wakeWatchdogWorkIfClaimed(claimed))
                assertEquals(
                    TurnRecoveryStatus(liveTurn = null, retainedState = null, hasActiveClaim = false),
                    store.inspectTurnRecoveryState(agent),
                )

                // Replacement owner-2 acquires lease immediately after Watchdog handoff.
                val lease2 = store.startTurn(agent, TurnLeaseId("owner-2")).leaseId
                assertEquals(TurnState.Active(lease2), store.getTurnState(agent))

                // Stale Watchdog claim actions are all fenced and cannot disturb owner-2.
                assertFalse(store.wakeWatchdogWorkIfClaimed(claimed))
                assertFalse(store.removeWatchdogIfClaimed(claimed))
                assertFalse(store.discardWatchdogWorkIfClaimed(claimed))

                // Zombie owner-1 cannot release, finish, transition, or dequeue under owner-2's lease.
                assertFailsWith<TurnInvalidException> { store.releaseAndWake(agent, lease1) }
                assertFailsWith<TurnInvalidException> { store.finishTurnIfIdle(agent, lease1) }
                assertFalse(store.transitionTurnState(agent, committedPhase, committedPhase.copy(phase = TurnPhase.Running)))
                assertFailsWith<TurnInvalidException> { store.peekHeadEntry(agent, lease1) }

                // Owner-2 consumes only followUpCmd (never committedCmd) and finishes cleanly.
                val c2 = assertNotNull(store.peekHeadEntry(agent, lease2)).toDequeueCandidate()
                assertEquals(followUpCmd, c2.control)
                assertTrue(store.dequeueHead(agent, lease2, c2))
                assertTrue(store.finishTurnIfIdle(agent, lease2))
            }
        } finally {
            cleanupAgentKeys(client, keys, listOf(agent))
        }
    }

    test("missing Agent discard clears queue and Watchdog while concurrent admission preserves active claim for expiry reclaim") {
        val client = sharedClient()
        val keys = faultKeys()
        val now = AtomicLong(4_000_000L)
        val leaseTtlMs = 5_000L
        val claimTtlMs = 2_000L
        val deletedAgent = AgentId(304)
        val racingAgent = AgentId(305)

        try {
            RedisTurnStore(
                client, keys.prefix, keys.wakeupStreamKey,
                leaseTtlMs = leaseTtlMs, claimTtlMs = claimTtlMs, nowMs = now::get,
            ).use { store ->
                // A deleted Agent has stale queued controls; Watchdog discards them atomically.
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(deletedAgent, faultSteer("stale-1")))
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(deletedAgent, faultSteer("stale-2")))
                val versionBefore = store.listControlsWithVersion(deletedAgent).version
                now.addAndGet(claimTtlMs)

                val winners = coroutineScope {
                    val start = CompletableDeferred<Unit>()
                    List(24) {
                        async {
                            start.await()
                            store.claimExpiredWatchdog()
                        }
                    }.also { start.complete(Unit) }.awaitAll().flatten()
                }
                val deletedClaim = winners.single()
                assertEquals(deletedAgent, deletedClaim.agentId)
                assertTrue(store.discardWatchdogWorkIfClaimed(deletedClaim))
                val afterDiscard = store.listControlsWithVersion(deletedAgent)
                assertEquals(emptyList(), afterDiscard.commands)
                assertEquals(versionBefore + 1, afterDiscard.version)

                // No further Watchdog claims once disarmed.
                now.addAndGet(claimTtlMs * 2)
                assertTrue(store.claimExpiredWatchdog().isEmpty())

                // Concurrent admission while Watchdog holds a claim only enqueues without clearing the claim.
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(racingAgent, faultSteer("old-work")))
                now.addAndGet(claimTtlMs)
                val staleClaim = store.claimExpiredWatchdog().single()
                assertEquals(racingAgent, staleClaim.agentId)

                val freshCmd = faultSteer("fresh-work")
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(racingAgent, freshCmd))
                // Queue is non-empty so disarm must refuse; controls remain intact.
                assertFalse(store.removeWatchdogIfClaimed(staleClaim))
                assertEquals(listOf(faultSteer("old-work"), freshCmd), store.listControlsWithVersion(racingAgent).commands)

                // If the Watchdog worker crashes holding staleClaim, another worker reclaims it after claimTtlMs,
                // fencing out staleClaim from both discard and wake.
                now.addAndGet(claimTtlMs)
                val reclaimed = store.claimExpiredWatchdog().single()
                assertEquals(racingAgent, reclaimed.agentId)
                assertFalse(store.discardWatchdogWorkIfClaimed(staleClaim))
                assertFalse(store.wakeWatchdogWorkIfClaimed(staleClaim))
                assertTrue(store.wakeWatchdogWorkIfClaimed(reclaimed))
                assertEquals(listOf(faultSteer("old-work"), freshCmd), store.listControlsWithVersion(racingAgent).commands)
            }
        } finally {
            cleanupAgentKeys(client, keys, listOf(deletedAgent, racingAgent))
        }
    }

    test("ToolPending ResumeBehindSteers bypass, Cancelling preemption, and Stop queue preservation hold under faults") {
        val client = sharedClient()
        val keys = faultKeys()
        val now = AtomicLong(5_000_000L)
        val leaseTtlMs = 5_000L
        val agent = AgentId(306)
        val blockedAgent = AgentId(307)

        try {
            client.connectStrings().let { conn ->
                val raw = conn.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey, leaseTtlMs = leaseTtlMs, nowMs = now::get).use { store ->
                    val s1 = faultSteer("s1")
                    val s2 = faultSteer("s2")
                    val r1 = TurnControl.Resume("r1")
                    val s3 = faultSteer("s3")
                    val r2 = TurnControl.Resume("r2")
                    for (cmd in listOf(s1, s2, r1, s3, r2)) {
                        assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, cmd))
                    }

                    val lease = store.startTurn(agent, TurnLeaseId("tool-owner")).leaseId
                    val bypass = assertNotNull(store.peekHeadEntry(agent, lease, ControlSelection.ResumeBehindSteers)).toDequeueCandidate()
                    assertEquals(r1, bypass.control)
                    assertTrue(store.dequeueHead(agent, lease, bypass))
                    assertEquals(listOf(s1, s2, s3, r2), store.listControlsWithVersion(agent).commands)

                    // A non-Steer (Compact) before Resume blocks ResumeBehindSteers.
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(blockedAgent, faultSteer("bs1")))
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(blockedAgent, TurnControl.Compact("bc1", null)))
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(blockedAgent, TurnControl.Resume("br1")))
                    val blockedLease = store.startTurn(blockedAgent, TurnLeaseId("blocked-owner")).leaseId
                    assertNull(store.peekHeadEntry(blockedAgent, blockedLease, ControlSelection.ResumeBehindSteers))
                    assertEquals(TurnReleasePhase.Active, store.releaseAndWake(blockedAgent, blockedLease))

                    // Signal cancel preempts peeks, dequeues, and finishTurnIfIdle immediately.
                    assertEquals(StopResult.Requested, store.signalCancel(agent, lease))
                    assertEquals(StopResult.AlreadyRequested, store.signalCancel(agent, lease))
                    assertFailsWith<TurnCancellingException> { store.peekHeadEntry(agent, lease) }
                    assertFailsWith<TurnCancellingException> { store.peekHeadEntry(agent, lease, ControlSelection.ResumeBehindSteers) }
                    assertFailsWith<TurnCancellingException> { store.finishTurnIfIdle(agent, lease) }

                    // Simulate crash while Cancelling (without releaseAndWake): Watchdog refuses Resume recovery,
                    // rejects disarm while queued controls remain, and wakes remaining controls once Stop is settled.
                    val streamBeforeExpiry = raw.xlen(keys.wakeupStreamKey).awaitRedisCancellable()
                    now.addAndGet(leaseTtlMs)
                    val expiredCancelled = store.claimExpiredWatchdog().single { it.agentId == agent }
                    assertEquals(TurnPhase.Cancelling, expiredCancelled.expiredTurn?.phase)
                    assertFalse(store.wakeWatchdogWorkIfClaimed(expiredCancelled, TurnControl.Resume("disallowed-resume")))
                    assertFalse(store.removeWatchdogIfClaimed(expiredCancelled))
                    assertEquals(streamBeforeExpiry, raw.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    assertTrue(store.wakeWatchdogWorkIfClaimed(expiredCancelled, recovery = null))
                    assertEquals(streamBeforeExpiry + 1, raw.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    assertEquals(listOf(s1, s2, s3, r2), store.listControlsWithVersion(agent).commands)
                }
            }
        } finally {
            cleanupAgentKeys(client, keys, listOf(agent, blockedAgent))
        }
    }

    test("connection interruption recovers cleanly and publishHead compares 64-bit RevertClock beyond double precision") {
        val client = sharedClient()
        val keys = faultKeys()
        val agent = AgentId(308)

        try {
            RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                val lease = store.startTurn(agent, TurnLeaseId("reconnect-owner")).leaseId
                val cmd = faultSteer("survives-drop")
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, cmd))

                val storeId = client.connectStrings().async().clientId().awaitRedisCancellable()
                client.connectDedicatedStrings().use { admin ->
                    val killed = admin.async()
                        .clientKill(KillArgs.Builder.id(storeId))
                        .awaitRedisCancellable()
                    assertEquals(1L, killed)
                }

                // Store must reconnect transparently and preserve exact lease and queue state.
                withTimeout(5.seconds) {
                    while (runCatching { store.getTurnState(agent) }.isFailure) delay(15.milliseconds)
                }
                assertEquals(TurnState.Active(lease), store.getTurnState(agent))
                val claim = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
                assertEquals(cmd, claim.control)
                assertTrue(store.dequeueHead(agent, lease, claim))
                assertTrue(store.finishTurnIfIdle(agent, lease))

                // Verify publishHead monotonic merge for RevertClock values > 2^53 (9_007_199_254_740_992).
                val bigA = TimelineHead(RevertClock(9_007_199_254_740_993L), headIndex = 2)
                val bigB = TimelineHead(RevertClock(9_007_199_254_740_994L), headIndex = 0)
                val stale = TimelineHead(RevertClock(9_007_199_254_740_993L), headIndex = 99)
                store.publishHead(agent, bigA)
                assertEquals(bigA, store.subscribeHead(agent).first())
                store.publishHead(agent, bigB)
                assertEquals(bigB, store.subscribeHead(agent).first())
                // Older big RevertClock with larger headIndex must NOT overwrite newer big RevertClock.
                store.publishHead(agent, stale)
                assertEquals(bigB, store.subscribeHead(agent).first())
            }
        } finally {
            cleanupAgentKeys(client, keys, listOf(agent))
        }
    }

    test("crash during Stop and loss of the first Watchdog claim allow only the new claim to wake tool cleanup") {
        val client = sharedClient()
        val keys = faultKeys()
        val now = AtomicLong(6_000_000L)
        val leaseTtlMs = 5_000L
        val claimTtlMs = 2_000L
        val agent = AgentId(309)
        val epoch = RevertClock(4)
        val resume = TurnControl.Resume("recovery", epoch, interruptedAtIndex = 1)
        val clear = TurnControl.FailTurn("fail-turn", epoch, "Turn cancelled.")

        try {
            client.connectStrings().let { conn ->
                val raw = conn.async()
                RedisTurnStore(
                    client, keys.prefix, keys.wakeupStreamKey,
                    leaseTtlMs = leaseTtlMs, claimTtlMs = claimTtlMs, nowMs = now::get,
                ).use { store ->
                    val lease = store.startTurn(agent, TurnLeaseId("tool-owner")).leaseId
                    val executing = TurnState.Active(lease, TurnClock(5), TurnPhase.ExecuteTool)
                    assertTrue(store.transitionTurnState(agent, TurnState.Active(lease), executing))
                    assertEquals(StopResult.Requested, store.signalCancel(agent, lease))

                    now.addAndGet(leaseTtlMs)
                    val stale = store.claimExpiredWatchdog().single()
                    now.addAndGet(claimTtlMs)
                    val current = store.claimExpiredWatchdog().single()
                    assertEquals(executing.copy(phase = TurnPhase.Cancelling), current.expiredTurn)
                    assertFalse(store.wakeWatchdogWorkIfClaimed(stale, clear))
                    assertFalse(store.wakeWatchdogWorkIfClaimed(current, resume))
                    assertFalse(store.wakeWatchdogWorkIfClaimed(current))
                    assertTrue(store.listControlsWithVersion(agent).commands.isEmpty())
                    assertEquals(0L, raw.xlen(keys.wakeupStreamKey).awaitRedisCancellable())

                    assertTrue(store.wakeWatchdogWorkIfClaimed(current, clear))
                    assertEquals(1L, raw.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    val replacement = store.startTurn(agent, TurnLeaseId("cleanup-owner")).leaseId
                    val cleanup = assertNotNull(store.peekHeadEntry(agent, replacement)).toDequeueCandidate()
                    assertEquals(clear, cleanup.control)
                    // Non-destructive verification: dequeueFailTurn preserves the head element and keeps phase Running.
                    assertTrue(store.dequeueFailTurn(agent, replacement, cleanup))
                    assertEquals(TurnPhase.Running, (store.getTurnState(agent) as TurnState.Active).phase)
                    assertEquals(listOf(clear), store.listControlsWithVersion(agent).commands)
                    assertFalse(store.wakeWatchdogWorkIfClaimed(current, clear))
                    // After durable PG error commit, caller removes the exact head via ackControl.
                    assertTrue(store.ackControl(agent, replacement, cleanup.rawToken))
                    assertTrue(store.listControlsWithVersion(agent).commands.isEmpty())
                    // An independent Stop on replacement must not be disarmed when stopSettled=false.
                    assertEquals(StopResult.Requested, store.signalCancel(agent, replacement))
                    assertFailsWith<TurnCancellingException> {
                        store.releaseAndWake(agent, replacement, stopSettled = false)
                    }
                    assertEquals(TurnPhase.Cancelling, (store.getTurnState(agent) as TurnState.Active).phase)
                    assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, replacement, stopSettled = true))
                    assertEquals(TurnState.NotActive, store.getTurnState(agent))
                    assertTrue(store.listControlsWithVersion(agent).commands.isEmpty())
                }
            }
        } finally {
            cleanupAgentKeys(client, keys, listOf(agent))
        }
    }

    test("Redis non-destructive dequeueFailTurn, stopSettled fence, no implicit FailTurn popping, and scope isolation") {
        val client = sharedClient()
        val keys = faultKeys()
        val now = AtomicLong(7_000_000L)
        val leaseTtlMs = 5_000L
        val claimTtlMs = 2_000L
        val agent = AgentId(310)
        val epoch = RevertClock(9)

        try {
            client.connectStrings().let { conn ->
                val raw = conn.async()
                RedisTurnStore(
                    client, keys.prefix, keys.wakeupStreamKey,
                    leaseTtlMs = leaseTtlMs, claimTtlMs = claimTtlMs, nowMs = now::get,
                ).use { store ->
                    val lease1 = store.startTurn(agent, TurnLeaseId("stopping-1")).leaseId
                    assertEquals(StopResult.Requested, store.signalCancel(agent, lease1))
                    now.addAndGet(leaseTtlMs)
                    val claim = store.claimExpiredWatchdog().single()
                    assertEquals(TurnPhase.Cancelling, claim.expiredTurn?.phase)

                    // Concurrent client enqueue preserves Cancelling claim without waking prematurely.
                    val clientCmd = faultSteer("shared-cmd-id", epoch)
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, clientCmd, ControlDeduplicationScope.Client))
                    assertEquals(0L, raw.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    assertFalse(store.removeWatchdogIfClaimed(claim))

                    // System-scoped FailTurn uses the same commandId without conflict and lands at head.
                    val failCmd = TurnControl.FailTurn("shared-cmd-id", epoch, "Turn cancelled.")
                    assertTrue(store.wakeWatchdogWorkIfClaimed(claim, failCmd))
                    assertEquals(1L, raw.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                    assertEquals(listOf(failCmd, clientCmd), store.listControlsWithVersion(agent).commands)

                    // dequeueFailTurn does not pop extraFail or flip lease2 to Cancelling; releaseAndWake never pops FailTurns.
                    val lease2 = store.startTurn(agent, TurnLeaseId("stopping-2")).leaseId
                    val extraFail = TurnControl.FailTurn("extra-fail", epoch, "Turn cancelled.")
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, extraFail, ControlDeduplicationScope.System))
                    val headClaim = assertNotNull(store.peekHeadEntry(agent, lease2)).toDequeueCandidate()
                    assertEquals(extraFail, headClaim.control)
                    assertTrue(store.dequeueFailTurn(agent, lease2, headClaim))
                    assertEquals(TurnPhase.Running, (store.getTurnState(agent) as TurnState.Active).phase)
                    assertEquals(listOf(extraFail, failCmd, clientCmd), store.listControlsWithVersion(agent).commands)
                    // Explicitly ACK both FailTurns after PG settlement, leaving clientCmd intact.
                    assertTrue(store.ackControl(agent, lease2, headClaim.rawToken))
                    val nextPeek = assertNotNull(store.peekHeadEntry(agent, lease2))
                    val nextValid = assertIs<QueuedControlEntry.Valid>(nextPeek.entry)
                    assertEquals(failCmd, nextValid.control)
                    assertTrue(store.ackControl(agent, lease2, nextValid.rawToken))
                    assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, lease2))
                    assertEquals(listOf(clientCmd), store.listControlsWithVersion(agent).commands)
                    assertEquals(2L, raw.xlen(keys.wakeupStreamKey).awaitRedisCancellable())

                    // Watchdog wake(stopped, null) does not pop queued FailTurns; non-empty queue hands off & wakes.
                    val lease3 = store.startTurn(agent, TurnLeaseId("stopping-3")).leaseId
                    val c = assertNotNull(store.peekHeadEntry(agent, lease3)).toDequeueCandidate()
                    assertTrue(store.dequeueHead(agent, lease3, c))
                    assertEquals(StopResult.Requested, store.signalCancel(agent, lease3))
                    val staleF1 = TurnControl.FailTurn("stale-f1", epoch, "old")
                    val staleF2 = TurnControl.FailTurn("stale-f2", epoch, "old")
                    assertEquals(
                        ControlAdmission.Accepted,
                        store.enqueueControl(agent, staleF1, ControlDeduplicationScope.System),
                    )
                    assertEquals(
                        ControlAdmission.Accepted,
                        store.enqueueControl(agent, staleF2, ControlDeduplicationScope.System),
                    )
                    now.addAndGet(leaseTtlMs)
                    val settledClaim = store.claimExpiredWatchdog().single()
                    assertFalse(store.removeWatchdogIfClaimed(settledClaim))
                    assertTrue(store.wakeWatchdogWorkIfClaimed(settledClaim, recovery = null))
                    assertEquals(listOf(staleF2, staleF1), store.listControlsWithVersion(agent).commands)
                    assertEquals(3L, raw.xlen(keys.wakeupStreamKey).awaitRedisCancellable())
                }
            }
        } finally {
            cleanupAgentKeys(client, keys, listOf(agent))
        }
    }

    test("corrupted queue head is isolated by peekHeadEntry and evicted via ackControl without losing valid tail") {
        val client = sharedClient()
        val keys = faultKeys()
        val agent = AgentId(313)
        val validTail = faultSteer("after-corrupt", RevertClock(1))
        val badJson = """{"type":"builtin_await_event","commandId":"wait:9007199254740999","await_id":"9007199254740999","corrupt":1}"""

        try {
            client.connectStrings().let { conn ->
                val raw = conn.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                    raw.rpush(keys.controlsKey(agent), badJson).awaitRedisCancellable()
                    assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, validTail))

                    val rawSnapshot = store.listRawControlsWithVersion(agent)
                    assertEquals(2, rawSnapshot.entries.size)
                    val badEntry = assertIs<QueuedControlEntry.Corrupted>(rawSnapshot.entries[0])
                    assertEquals(badJson, badEntry.rawToken)
                    assertEquals("wait:9007199254740999", badEntry.commandId)
                    assertEquals(AwaitId(9_007_199_254_740_999L), badEntry.awaitId)
                    assertEquals(validTail, assertIs<QueuedControlEntry.Valid>(rawSnapshot.entries[1]).control)

                    val lease = store.startTurn(agent, TurnLeaseId("corrupt-cleaner")).leaseId
                    // ResumeBehindSteers returns null cleanly instead of throwing when hitting corrupted head.
                    assertNull(store.peekHeadEntry(agent, lease, ControlSelection.ResumeBehindSteers))
                    val peeked = assertNotNull(store.peekHeadEntry(agent, lease, ControlSelection.Head))
                    val peekedBad = assertIs<QueuedControlEntry.Corrupted>(peeked.entry)
                    assertEquals(badJson, peekedBad.rawToken)
                    assertTrue(store.ackControl(agent, lease, peekedBad.rawToken, expectedVersion = peeked.version))

                    // Subsequent valid control is preserved and dequeues cleanly.
                    val nextPeek = assertNotNull(store.peekHeadEntry(agent, lease))
                    val nextValid = assertIs<QueuedControlEntry.Valid>(nextPeek.entry)
                    assertEquals(validTail, nextValid.control)
                    assertTrue(store.ackControl(agent, lease, nextValid.rawToken))
                    assertTrue(store.finishTurnIfIdle(agent, lease))
                }
            }
        } finally {
            cleanupAgentKeys(client, keys, listOf(agent))
        }
    }

    test("subscribeTurnErrors bounds slow consumers with DROP_OLDEST capacity 16 without OOM") {
        val client = sharedClient()
        val keys = faultKeys()
        val agent = AgentId(311)

        try {
            RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                coroutineScope {
                    val firstReceived = CompletableDeferred<Unit>()
                    val releaseConsumer = CompletableDeferred<Unit>()
                    val collected = async(start = CoroutineStart.UNDISPATCHED) {
                        val list = mutableListOf<TurnError>()
                        store.subscribeTurnErrors().take(17).collect { event ->
                            assertEquals(agent, event.agentId)
                            list += event.error
                            if (list.size == 1) {
                                firstReceived.complete(Unit)
                                releaseConsumer.await()
                            }
                        }
                        list
                    }
                    // Wait until Redis wire subscription receives the probe message.
                    withTimeout(5.seconds) {
                        while (!firstReceived.isCompleted) {
                            store.publishTurnError(agent, TurnError("probe", "turn", "CODE", "probe"))
                            delay(10.milliseconds)
                        }
                    }
                    // Burst 64 errors while consumer is blocked: bounded capacity 16 must drop oldest.
                    for (i in 1..64) {
                        store.publishTurnError(agent, TurnError("burst-$i", "turn", "CODE", "msg-$i"))
                    }
                    delay(100.milliseconds)
                    releaseConsumer.complete(Unit)
                    val items = withTimeout(5.seconds) { collected.await() }
                    assertEquals(17, items.size)
                    assertEquals("probe", items.first().commandId)
                    assertEquals((49..64).map { "burst-$it" }, items.drop(1).map { it.commandId })
                }
            }
        } finally {
            cleanupAgentKeys(client, keys, listOf(agent))
        }
    }

    test("appendTurnStreamBatch classifies transport/execution faults as UnknownTransportFailure and keeps frozen retry idempotent") {
        val client = sharedClient()
        val keys = faultKeys()
        val agent = AgentId(312)
        val lease = TurnLeaseId("fault-stream-lease")
        val stream = TurnStream(RevertClock(9_007_199_254_740_993L), TurnClock(9_007_199_254_740_995L), "fault-flow", 1)
        val streamKey = "${keys.prefix}:stream:${agent.value}:${stream.revertClock.value}:${stream.turnClock.value}:${stream.flowId}"
        val wakeupChannel = "$streamKey:wakeup"

        try {
            client.connectStrings().let { conn ->
                val raw = conn.async()
                RedisTurnStore(client, keys.prefix, keys.wakeupStreamKey).use { store ->
                    store.startTurn(agent, lease)
                    val active = TurnState.Active(lease, stream.turnClock, TurnPhase.RequestLlm(stream))
                    assertTrue(store.transitionTurnState(agent, TurnState.Active(lease), active))

                    // Inject a Redis command execution failure (WRONGTYPE on streamKey) -> UnknownTransportFailure.
                    raw.set(streamKey, "corrupted-non-stream-type").awaitRedisCancellable()
                    val frozenBatch = listOf("frozen-0", "frozen-1")
                    val fault = assertIs<RedisTurnStreamAppendResult.UnknownTransportFailure>(
                        store.appendTurnStreamBatch(
                            agent, lease, stream.flowId, streamKey, wakeupChannel,
                            0uL, frozenBatch, 60_000L,
                        ),
                    )
                    assertNotNull(fault.cause)

                    // Restore stream header and replay exact frozen batch -> succeeds cleanly, then duplicate retry is idempotent.
                    raw.del(streamKey).awaitRedisCancellable()
                    raw.xadd(streamKey, XAddArgs().id("1-0"), mapOf("header" to "1")).awaitRedisCancellable()
                    raw.pexpire(streamKey, 60_000L).awaitRedisCancellable()
                    assertEquals(
                        RedisTurnStreamAppendResult.Appended(2uL),
                        store.appendTurnStreamBatch(
                            agent, lease, stream.flowId, streamKey, wakeupChannel,
                            0uL, frozenBatch, 60_000L,
                        ),
                    )
                    assertEquals(
                        RedisTurnStreamAppendResult.DuplicateIdempotent(2uL),
                        store.appendTurnStreamBatch(
                            agent, lease, stream.flowId, streamKey, wakeupChannel,
                            0uL, frozenBatch, 60_000L,
                        ),
                    )
                    assertEquals(3L, raw.xlen(streamKey).awaitRedisCancellable())
                }
            }
        } finally {
            client.connectStrings().async().del(streamKey).awaitRedisCancellable()
            cleanupAgentKeys(client, keys, listOf(agent))
        }
    }
}
