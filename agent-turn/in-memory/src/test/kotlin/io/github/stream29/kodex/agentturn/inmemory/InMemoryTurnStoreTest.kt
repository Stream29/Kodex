package io.github.stream29.kodex.agentturn.inmemory

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.test.TurnStoreContractTests
import kotlin.test.assertFailsWith

private class FakeClock(var currentMs: Long = 1_000_000L) {
    fun now(): Long = currentMs
    fun advance(deltaMs: Long) {
        currentMs += deltaMs
    }
}

val inMemoryTurnStoreTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("FIFO claims, lease-bound Stop, crash recovery and release") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use { store ->
            TurnStoreContractTests.testFifoClaimsAndScopedStop(store) { clock.advance(it) }
        }
    }

    test("startTurn uniqueness and heartbeatTurn renewal") {
        val clock = FakeClock()
        val store = InMemoryTurnStore(leaseTtlMs = 5_000L, claimTtlMs = 10_000L, nowMs = clock::now)
        try {
            TurnStoreContractTests.testStartTurnAndHeartbeat(store) { delta -> clock.advance(delta) }
        } finally {
            store.close()
        }
    }

    test("enqueueControl idempotency and control/steer subscriptions") {
        val store = InMemoryTurnStore()
        try {
            TurnStoreContractTests.testEnqueueControlIdempotencyAndSubscriptions(store)
        } finally {
            store.close()
        }
    }

    test("enqueueControlIfIdle only enqueues when no active turn") {
        val store = InMemoryTurnStore()
        try {
            TurnStoreContractTests.testEnqueueControlIfIdle(store)
        } finally {
            store.close()
        }
    }

    test("signalCancel checks exact turnId and finishTurn(false) rejects cancelling") {
        val store = InMemoryTurnStore()
        try {
            TurnStoreContractTests.testSignalCancelWithExactTurnId(store)
        } finally {
            store.close()
        }
    }

    test("finishTurn pending-controls guard and force re-arm") {
        val clock = FakeClock()
        val store = InMemoryTurnStore(leaseTtlMs = 5_000L, claimTtlMs = 10_000L, nowMs = clock::now)
        try {
            TurnStoreContractTests.testFinishTurnPendingControlsAndForceRearm(store) { delta -> clock.advance(delta) }
        } finally {
            store.close()
        }
    }

    test("recovery handoff is immediately claimable and respects explicit Stop") {
        val clock = FakeClock()
        InMemoryTurnStore(nowMs = clock::now).use { store ->
            TurnStoreContractTests.testReleaseTurnForRecovery(store) { clock.advance(it) }
        }
    }

    test("ackControlHead, removeControlMatching, removeControlsBatch, lossless 64-bit pruneControls, clearControls") {
        val store = InMemoryTurnStore()
        try {
            TurnStoreContractTests.testControlQueueAckRemoveBatchPruneClear(store)
        } finally {
            store.close()
        }
    }

    test("claimExpiredWatchdog eviction and removeWatchdogIfClaimed conditional cleanup") {
        val clock = FakeClock()
        val store = InMemoryTurnStore(leaseTtlMs = 5_000L, claimTtlMs = 10_000L, nowMs = clock::now)
        try {
            TurnStoreContractTests.testWatchdogClaimAndConditionalRemove(store) { delta -> clock.advance(delta) }
        } finally {
            store.close()
        }
    }

    test("terminal watchdog cleanup discards both work queues only under the current idle claim") {
        val clock = FakeClock()
        InMemoryTurnStore(leaseTtlMs = 5_000L, claimTtlMs = 10_000L, nowMs = clock::now).use { store ->
            TurnStoreContractTests.testWatchdogDiscardFencesStaleClaims(store) { clock.advance(it) }
        }
    }

    test("subscribeActiveTurnAgents, cancelling stays active, queued-only stays idle, deleteAgentState") {
        val store = InMemoryTurnStore()
        try {
            TurnStoreContractTests.testActiveTurnAgentsSubscriptionAndDelete(store)
        } finally {
            store.close()
        }
    }

    test("closed InMemoryTurnStore rejects subsequent operations") {
        val store = InMemoryTurnStore()
        store.close()
        store.close()
        assertFailsWith<IllegalStateException> {
            store.getTurnState(AgentId(1))
        }
        assertFailsWith<IllegalStateException> {
            store.startTurn(AgentId(1), "t")
        }
    }
}
