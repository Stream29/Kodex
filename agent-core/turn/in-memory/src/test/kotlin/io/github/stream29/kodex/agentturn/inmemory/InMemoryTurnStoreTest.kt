package io.github.stream29.kodex.agentturn.inmemory

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.*
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertIs
import kotlin.test.assertNull
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.test.TurnStoreContractTests
import io.github.stream29.kodex.agentturn.test.toDequeueCandidate
import io.github.stream29.kodex.openai.ContentItem
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class FakeClock(var currentMs: Long = 1_000_000L) {
    fun now(): Long = currentMs
    fun advance(deltaMs: Long) {
        currentMs += deltaMs
    }
}

val inMemoryTurnStoreTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("active set invalidates on acquisition and release, not phase changes") {
        InMemoryTurnStore().use { TurnStoreContractTests.testActiveAgentInvalidations(it) }
    }

    test("first Watchdog eviction invalidates the active set once per batch") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use { TurnStoreContractTests.testActiveAgentEviction(it, clock::advance) }
    }

    test("a slow active set collector receives the trailing invalidation") {
        InMemoryTurnStore().use { TurnStoreContractTests.testSlowActiveAgentCollector(it) }
    }

    test("active lease snapshot matches per-agent observations at the deadline") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use { store ->
            val ids = (1..1_000).map(::AgentId)
            val expired = ids.first()
            val running = ids.last()
            val lease = TurnLeaseId("lease")
            val deadline = store.startTurn(expired, lease).deadlineEpochMs
            clock.advance(1)
            store.startTurn(running, lease)
            store.signalCancel(running, lease)
            clock.currentMs = deadline
            assertEquals(setOf(running), ids.filter { store.getTurnState(it) is TurnState.Active }.toSet())
            assertEquals(setOf(running), store.listActiveAgents())
            assertEquals(setOf(running), store.listActiveAgents(ids))
            assertEquals(emptySet(), store.listActiveAgents(listOf(expired)))
            assertEquals(emptySet(), store.listActiveAgents(emptyList()))
        }
    }

    test("fingerprint deduplication ignores queue observations and survives dequeue") {
        InMemoryTurnStore().use { TurnStoreContractTests.testAdmissionFingerprint(it) }
    }

    test("fingerprint deduplication expires") {
        val clock = FakeClock()
        val dedupTtl = 1_000L
        InMemoryTurnStore(nowMs = clock::now, dedupTtlMs = dedupTtl).use {
            TurnStoreContractTests.testDeduplicationExpires(it, dedupTtl, clock::advance)
        }
    }

    test("dequeue checks lease, selected command and version; only one contender wins") {
        InMemoryTurnStore().use { TurnStoreContractTests.testDequeueCas(it) }
    }

    test("Resume bypasses a leading Steer prefix but cannot cross a blocking control") {
        InMemoryTurnStore().use { TurnStoreContractTests.testResumeBehindSteers(it) }
    }

    test("Resume bypasses AwaitTimeout followed by Steer") {
        assertResumeBypassesMixedPrefix(awaitTimeoutFirst = true)
    }

    test("Resume bypasses Steer followed by AwaitTimeout") {
        assertResumeBypassesMixedPrefix(awaitTimeoutFirst = false)
    }

    test("Stop parks the FIFO without moving or restoring commands") {
        InMemoryTurnStore().use { TurnStoreContractTests.testPureStop(it) }
    }

    test("parked stop lease validates prefix and rejects contention from active lease, queue, retained state or claim") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use {
            TurnStoreContractTests.testParkedStopLeaseAcquisitionAndContention(it, clock::advance)
        }
    }

    test("parked stop lease rejects concurrent signalCancel and wakes queued controls on release") {
        val clock = FakeClock()
        val wakes = mutableListOf<AgentId>()
        InMemoryTurnStore(nowMs = clock::now, onWakeup = { wakes += it }).use { store ->
            TurnStoreContractTests.testParkedStopLeaseRejectsSignalCancelAndReleases(store, clock::advance) {
                wakes.toList().also { wakes.clear() }
            }
        }
    }

    test("expired parked stop lease disarms when idle and wakes queued work without Cancelling") {
        val clock = FakeClock()
        val wakes = mutableListOf<AgentId>()
        InMemoryTurnStore(nowMs = clock::now, onWakeup = { wakes += it }).use { store ->
            TurnStoreContractTests.testParkedStopLeaseExpiryWatchdogCleanup(store, clock::advance) {
                wakes.toList().also { wakes.clear() }
            }
        }
    }

    test("controls subscription preserves the version across an observation gap") {
        InMemoryTurnStore().use { TurnStoreContractTests.testVersionedControls(it) }
    }

    test("prune is one versioned mutation and keeps admission fingerprints") {
        InMemoryTurnStore().use { TurnStoreContractTests.testPruneControls(it) }
    }

    test("TurnState CAS fences lease, phase and durable clock") {
        InMemoryTurnStore().use { TurnStoreContractTests.testTurnStateCas(it) }
    }

    test("Head merges monotonically by revert clock and index") {
        InMemoryTurnStore().use { TurnStoreContractTests.testHeadMerge(it) }
    }

    test("Head delivery never regresses under reentrant publication") {
        coroutineScope {
            InMemoryTurnStore().use { store ->
                val agent = AgentId(17)
                val first = TimelineHead(RevertClock(1), 9)
                val second = TimelineHead(RevertClock(2), 0)
                val publisher = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    assertEquals(first, store.subscribeHead(agent).first())
                    store.publishHead(agent, second)
                }
                val observer = async(start = CoroutineStart.UNDISPATCHED) { store.subscribeHead(agent).toList() }
                store.publishHead(agent, first)
                publisher.await()
                store.close()
                assertEquals(second, observer.await().last())
            }
        }
    }

    test("lease is exclusive and heartbeat renews it") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use {
            TurnStoreContractTests.testStartTurnAndHeartbeat(it, clock::advance)
        }
    }

    test("Watchdog fences expired claims, recovers and discards through the versioned FIFO") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use {
            TurnStoreContractTests.testWatchdogRecovery(it, clock::advance)
        }
    }

    test("Watchdog preserves stopped work unless fresh admission supersedes the claim") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use {
            TurnStoreContractTests.testStoppedWatchdogAndReadmission(it, clock::advance)
        }
    }

    test("idle wakeups coalesce; duplicates and conflicts do not wake; Stop release wakes remaining work") {
        val clock = FakeClock()
        val wakes = mutableListOf<AgentId>()
        val agent = AgentId(1)
        val command = TurnControl.Resume("first")
        InMemoryTurnStore(nowMs = clock::now, onWakeup = { wakes.add(it) }).use { store ->
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, command))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, command))
            assertEquals(listOf(agent), wakes)
            store.clearWakeup(agent)
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, command.copy(targetEpoch = RevertClock(1))))
            assertEquals(listOf(agent), wakes, "conflict did not wake")
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, command))
            assertEquals(listOf(agent), wakes, "an idempotent duplicate does not wake again")
            clock.advance(10_000L)
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("fresh")))
            assertEquals(2, wakes.size, "a fresh control wakes after marker expiry")

            val firstLease = store.startTurn(agent, TurnLeaseId("running")).leaseId
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("second")))
            assertEquals(2, wakes.size)
            assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, firstLease))
            assertFailsWith<TurnInvalidException> { store.releaseAndWake(agent, firstLease) }
            assertEquals(3, wakes.size)

            val stopped = store.startTurn(agent, TurnLeaseId("stopped")).leaseId
            store.signalCancel(agent, stopped)
            assertFailsWith<TurnCancellingException> { store.releaseAndWake(agent, stopped, stopSettled = false) }
            assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, stopped, stopSettled = true))
            assertEquals(4, wakes.size, "Stop release wakes remaining queued work")
            assertEquals(listOf("first", "fresh", "second"), store.listControlsWithVersion(agent).commands.map { it.commandId })
            clock.advance(10_000L)
            val queuedOnly = store.claimExpiredWatchdog().single()
            assertEquals(null, queuedOnly.expiredTurn, "Stop release re-armed Watchdog for remaining queued work")
            assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("queued-claim")) }
            assertTrue(store.wakeWatchdogWorkIfClaimed(queuedOnly))

            val cleanup = store.startTurn(agent, TurnLeaseId("cleanup")).leaseId
            repeat(3) { assertTrue(store.dequeueHead(agent, cleanup, assertNotNull(store.peekHeadEntry(agent, cleanup)).toDequeueCandidate())) }
            assertTrue(store.finishTurnIfIdle(agent, cleanup))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, command))
            assertEquals(5, wakes.size, "a deduplicated retry does not wake an empty queue")
        }
    }

    test("legacy unscoped admission fallback is read-only without extending TTL or guessing prefixes") {
        val clock = FakeClock()
        val wakes = mutableListOf<AgentId>()
        val legacyTtlMs = 2_000L
        InMemoryTurnStore(nowMs = clock::now, dedupTtlMs = 60_000L, onWakeup = { wakes += it }).use { store ->
            TurnStoreContractTests.testLegacyUnscopedAdmissionFallback(
                store = store,
                legacyTtlMs = legacyTtlMs,
                seedLegacyUnscoped = { agent, control, ttlMs -> store.seedLegacyUnscopedAdmission(agent, control, ttlMs) },
                readLegacyTtlMs = { agent, commandId -> store.legacyAdmissionRemainingTtlMs(agent, commandId) },
                hasScopedAdmission = { agent, scope, commandId -> store.hasScopedAdmission(agent, scope, commandId) },
                advanceMs = { ms -> clock.advance(ms) },
            )
            // Wakeups only happened after expiry when the 4 agents finally had fresh controls accepted.
            assertEquals(setOf(AgentId(117), AgentId(118), AgentId(119), AgentId(120)), wakes.toSet())
        }
    }

    test("close ends all subscriptions, is idempotent, and rejects further operations") {
        coroutineScope {
            val store = InMemoryTurnStore()
            val agent = AgentId(2)
            val collectors = listOf(
                async(start = CoroutineStart.UNDISPATCHED) { store.subscribeTurnState(agent).toList() },
                async(start = CoroutineStart.UNDISPATCHED) { store.subscribeControls(agent).toList() },
                async(start = CoroutineStart.UNDISPATCHED) { store.subscribeHead(agent).toList() },
                async(start = CoroutineStart.UNDISPATCHED) { store.subscribeTurnErrors().toList() },
            )
            store.close()
            store.close()
            withTimeout(5_000L) { collectors.forEach { it.await() } }
            assertFailsWith<IllegalStateException> { store.getTurnState(agent) }
            assertFailsWith<IllegalStateException> { store.startTurn(agent, TurnLeaseId("closed")) }
        }
    }

}

private suspend fun assertResumeBypassesMixedPrefix(awaitTimeoutFirst: Boolean) {
    InMemoryTurnStore().use { store ->
        val agent = AgentId(1)
        val lease = store.startTurn(agent, TurnLeaseId("mixed-prefix")).leaseId
        val timeout = TurnControl.AwaitTimeout("timeout", RevertClock(1L), AwaitTimeoutAnchor.Builtin(1, "call-1"))
        val steer = TurnControl.Steer(
            commandId = "steer",
            events = listOf(StableUserMessage(content = listOf(ContentItem.InputText("steer")))),
        )
        val prefix = if (awaitTimeoutFirst) listOf(timeout, steer) else listOf(steer, timeout)
        val resume = TurnControl.Resume("resume")
        val queue = prefix + resume
        for (control in queue) assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, control))

        val head = assertNotNull(store.peekHeadEntry(agent, lease)).toDequeueCandidate()
        assertEquals(prefix.first(), head.control)
        val bypass = assertNotNull(store.peekHeadEntry(agent, lease, ControlSelection.ResumeBehindSteers)).toDequeueCandidate()
        assertEquals(resume, bypass.control)
        assertEquals(queue, store.listControlsWithVersion(agent).commands)
        assertTrue(store.dequeueHead(agent, lease, bypass))
        assertEquals(prefix, store.listControlsWithVersion(agent).commands)
    }
}
