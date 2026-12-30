package io.github.stream29.kodex.agentturn.inmemory

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.agentturn.test.TurnStoreContractTests
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.userContextElement
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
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
            val deadline = store.startTurn(expired, lease, verifyBeforeStart = {}).deadlineEpochMs
            clock.advance(1)
            store.startTurn(running, lease, verifyBeforeStart = {})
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

    test("versioned arbitrary-index ack checks lease, token, index and version; only one contender wins") {
        InMemoryTurnStore().use { TurnStoreContractTests.testVersionedAckCas(it) }
    }

    test("version-fenced finishTurnIfIdle parks deferred controls without watchdog/wakeup and parked stop honors expectedControlsVersion") {
        val clock = FakeClock()
        val wakes = mutableListOf<AgentId>()
        InMemoryTurnStore(nowMs = clock::now, onWakeup = { wakes += it }).use { store ->
            TurnStoreContractTests.testVersionFencedIdleParkAndParkedStop(store, clock::advance) {
                wakes.toList().also { wakes.clear() }
            }
        }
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
        val claimTtlMs = 10_000L
        val agent = AgentId(1)
        val command = TurnControl.Resume("first")

        val markerClock = FakeClock()
        val markerWakes = mutableListOf<AgentId>()
        InMemoryTurnStore(
            nowMs = markerClock::now,
            claimTtlMs = claimTtlMs,
            onWakeup = { markerWakes.add(it) },
        ).use { store ->
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, command))
            assertEquals(listOf(agent), markerWakes.toList().also { markerWakes.clear() })
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, command))
            assertTrue(markerWakes.isEmpty(), "an idempotent duplicate does not wake again")
            assertEquals(
                ControlAdmission.PayloadConflict,
                store.enqueueControl(agent, command.copy(targetRevertClock = RevertClock(1))),
            )
            assertTrue(markerWakes.isEmpty(), "conflict did not wake")

            markerClock.advance(claimTtlMs - 1)
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("coalesced")))
            assertTrue(markerWakes.isEmpty(), "a fresh control before marker expiry is coalesced")

            markerClock.advance(1)
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("expired")))
            assertEquals(
                listOf(agent),
                markerWakes.toList().also { markerWakes.clear() },
                "marker expiry wakes a fresh control",
            )

            store.clearWakeup(agent)
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("cleared")))
            assertEquals(
                listOf(agent),
                markerWakes.toList().also { markerWakes.clear() },
                "clearWakeup wakes before natural expiry",
            )
        }

        val clock = FakeClock()
        val wakes = mutableListOf<AgentId>()
        InMemoryTurnStore(
            nowMs = clock::now,
            claimTtlMs = claimTtlMs,
            onWakeup = { wakes.add(it) },
        ).use { store ->
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, command))
            assertEquals(listOf(agent), wakes.toList().also { wakes.clear() })
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, command))
            assertTrue(wakes.isEmpty(), "an idempotent duplicate does not wake again")
            store.clearWakeup(agent)
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, command.copy(targetRevertClock = RevertClock(1))))
            assertTrue(wakes.isEmpty(), "conflict did not wake")
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, command))
            assertTrue(wakes.isEmpty(), "an idempotent duplicate does not wake again")
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("fresh")))
            assertEquals(listOf(agent), wakes.toList().also { wakes.clear() }, "a fresh control wakes after clearWakeup")

            val firstLease = store.startTurn(agent, TurnLeaseId("running"), verifyBeforeStart = {}).leaseId
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, TurnControl.Resume("second")))
            assertTrue(wakes.isEmpty(), "queued work does not wake an active turn")
            assertEquals(TurnReleasePhase.Active, store.releaseAndWake(agent, firstLease))
            assertEquals(listOf(agent), wakes.toList().also { wakes.clear() })
            assertFailsWith<TurnInvalidException> { store.releaseAndWake(agent, firstLease) }

            val stopped = store.startTurn(agent, TurnLeaseId("stopped"), verifyBeforeStart = {}).leaseId
            store.signalCancel(agent, stopped)
            assertFailsWith<TurnCancellingException> { store.releaseAndWake(agent, stopped, stopSettled = false) }
            assertEquals(TurnReleasePhase.Cancelling, store.releaseAndWake(agent, stopped, stopSettled = true))
            assertEquals(listOf(agent), wakes.toList().also { wakes.clear() }, "Stop release wakes remaining queued work")
            assertEquals(listOf("first", "fresh", "second"), store.listControlsWithVersion(agent).commands.map { it.commandId })
            clock.advance(claimTtlMs)
            val queuedOnly = store.claimExpiredWatchdog().single()
            assertEquals(null, queuedOnly.expiredTurn, "Stop release re-armed Watchdog for remaining queued work")
            assertFailsWith<TurnRecoveryPendingException> { store.startTurn(agent, TurnLeaseId("queued-claim"), verifyBeforeStart = {}) }
            assertTrue(store.wakeWatchdogWorkIfClaimed(queuedOnly))
            assertEquals(listOf(agent), wakes.toList().also { wakes.clear() })

            val cleanup = store.startTurn(agent, TurnLeaseId("cleanup"), verifyBeforeStart = {}).leaseId
            repeat(3) {
                val snap = store.listRawControlsWithVersion(agent)
                val head = assertIs<QueuedControlEntry.Valid>(snap.entries.first())
                assertTrue(store.ackControl(agent, cleanup, head.rawToken, snap.version, head.index))
            }
            assertTrue(store.finishTurnIfIdle(agent, cleanup, store.listRawControlsWithVersion(agent).version))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(agent, command))
            assertTrue(wakes.isEmpty(), "a deduplicated retry does not wake an empty queue")
        }
    }

    val owner = UserContext(UserId("00000000-0000-4000-8000-000000000001"), TenantId("00000000-0000-4000-8000-000000000011"), TenantRole.Owner)

    test("error feeds partition by tenant and user, independently of role and collection order") {
        coroutineScope {
            val store = InMemoryTurnStore()
            val feed = store.subscribeTurnErrors()
            val users = listOf(owner, owner.copy(userId = UserId("00000000-0000-4000-8000-000000000002")), owner.copy(tenantId = TenantId("00000000-0000-4000-8000-000000000012")))
            val feeds = users.map { user ->
                async(userContextElement(user), start = CoroutineStart.UNDISPATCHED) { feed.toList() }
            }
            val errors = users.indices.map { AgentTurnError(AgentId(it), TurnError("cmd", "stop", "code", "error")) }
            for (index in users.indices.reversed()) {
                withContext(userContextElement(users[index].copy(role = TenantRole.Member))) {
                    store.publishTurnError(errors[index].agentId, errors[index].error)
                }
            }
            store.close()
            assertEquals(errors.map { listOf(it) }, feeds.map { it.await() })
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
                async(userContextElement(owner), start = CoroutineStart.UNDISPATCHED) { store.subscribeTurnErrors().toList() },
            )
            store.close()
            store.close()
            withTimeout(5_000L) { collectors.forEach { it.await() } }
            assertFailsWith<IllegalStateException> { store.getTurnState(agent) }
            assertFailsWith<IllegalStateException> { store.startTurn(agent, TurnLeaseId("closed"), verifyBeforeStart = {}) }
        }
    }

}
