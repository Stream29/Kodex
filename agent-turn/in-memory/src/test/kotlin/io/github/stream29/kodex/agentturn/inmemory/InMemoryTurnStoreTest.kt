package io.github.stream29.kodex.agentturn.inmemory

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.test.TurnStoreContractTests
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    test("TurnError delivers live without replay") {
        InMemoryTurnStore().use { TurnStoreContractTests.testLiveTurnErrors(it) }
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

    test("Watchdog wakes tools-only ClearPending after Stop, but rejects Resume and bare wakeups") {
        val clock = FakeClock()
        var wakeups = 0L
        InMemoryTurnStore(nowMs = clock::now, onWakeup = { wakeups++ }).use {
            TurnStoreContractTests.testStoppedWatchdogClearPending(it, clock::advance) { wakeups }
        }
    }

    test("idle wakeups are coalesced; conflicts, active enqueues, and Stop do not wake") {
        val clock = FakeClock()
        val wakes = mutableListOf<AgentId>()
        val agent = AgentId(1)
        val command = TurnControl.Resume("first")
        InMemoryTurnStore(nowMs = clock::now, onWakeup = { wakes.add(it) }).use { store ->
            store.enqueueControl(agent, command)
            store.enqueueControl(agent, command)
            assertEquals(listOf(agent), wakes)
            store.clearPendingWakeup(agent)
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(agent, command.copy(targetEpoch = RevertClock(1))))
            assertEquals(listOf(agent), wakes, "conflict did not wake")
            store.enqueueControl(agent, command)
            assertEquals(listOf(agent, agent), wakes, "an idempotent retry can wake outstanding work")
            clock.advance(10_000L)
            store.enqueueControl(agent, command)
            assertEquals(3, wakes.size, "the marker is not permanent if the wakeup consumer disappears")

            val firstLease = store.startTurn(agent, TurnLeaseId("running")).leaseId
            store.enqueueControl(agent, TurnControl.Resume("second"))
            assertEquals(3, wakes.size)
            store.releaseAndWake(agent, firstLease)
            assertEquals(4, wakes.size)

            val stopped = store.startTurn(agent, TurnLeaseId("stopped")).leaseId
            store.signalCancel(agent, stopped)
            store.releaseAndWake(agent, stopped)
            assertEquals(4, wakes.size)
            clock.advance(10_000L)
            assertTrue(store.claimExpiredWatchdog().isEmpty(), "clean Stop disarms Watchdog")
            assertEquals(listOf("first", "second"), store.listControlsWithVersion(agent).commands.map { it.commandId })

            val cleanup = store.startTurn(agent, TurnLeaseId("cleanup")).leaseId
            repeat(2) { assertTrue(store.dequeueHead(agent, cleanup, assertNotNull(store.claimHead(agent, cleanup)))) }
            assertTrue(store.finishTurnIfIdle(agent, cleanup))
            store.enqueueControl(agent, command)
            assertEquals(4, wakes.size, "a deduplicated retry does not wake an empty queue")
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
                async(start = CoroutineStart.UNDISPATCHED) { store.subscribeTurnErrors(agent).toList() },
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
        val timeout = TurnControl.AwaitTimeout("timeout", RevertClock(1L), "call-1")
        val steer = TurnControl.Steer(
            commandId = "steer",
            events = listOf(StableUserMessage(content = listOf(ContentItem.InputText("steer")))),
        )
        val prefix = if (awaitTimeoutFirst) listOf(timeout, steer) else listOf(steer, timeout)
        val resume = TurnControl.Resume("resume")
        val queue = prefix + resume
        for (control in queue) assertEquals(ControlAdmission.Accepted, store.enqueueControl(agent, control))

        val head = assertNotNull(store.claimHead(agent, lease))
        assertEquals(prefix.first(), head.control)
        val bypass = assertNotNull(store.claimHead(agent, lease, ControlSelection.ResumeBehindSteers))
        assertEquals(resume, bypass.control)
        assertEquals(queue, store.listControlsWithVersion(agent).commands)
        assertTrue(store.dequeueHead(agent, lease, bypass))
        assertEquals(prefix, store.listControlsWithVersion(agent).commands)
    }
}
