package io.github.stream29.kodex.agentturn.inmemory

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnState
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
    test("startTurn uniqueness and heartbeatTurn renewal") {
        val clock = FakeClock()
        val store = InMemoryTurnStore(leaseTtlMs = 5_000L, claimTtlMs = 10_000L, nowMs = clock::now)
        try {
            TurnStoreContractTests.testStartTurnAndHeartbeat(store) { delta -> clock.advance(delta) }
        } finally {
            store.close()
        }
    }

    test("transitionTurnState CAS semantics") {
        val store = InMemoryTurnStore()
        try {
            TurnStoreContractTests.testTransitionTurnStateCas(store)
        } finally {
            store.close()
        }
    }

    test("openStreaming, appendStreamChunk, subscribeStreamChunks replay and invalidation") {
        val store = InMemoryTurnStore()
        try {
            TurnStoreContractTests.testStreamingReplayAndInvalidation(store)
        } finally {
            store.close()
        }
    }

    test("enqueueControl interrupt modes and control/steer subscriptions") {
        val store = InMemoryTurnStore()
        try {
            TurnStoreContractTests.testEnqueueControlInterruptModesAndSubscriptions(store)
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

    test("signalCancel transitions every active non-cancelling state and is no-op when idle") {
        val store = InMemoryTurnStore()
        try {
            TurnStoreContractTests.testSignalCancelAcrossStates(store)
        } finally {
            store.close()
        }
    }

    test("finishTurn pending-controls guard and force release") {
        val store = InMemoryTurnStore()
        try {
            TurnStoreContractTests.testFinishTurnAndPendingControlsGuard(store)
        } finally {
            store.close()
        }
    }

    test("ackControlHead, removeControlMatching, removeControlsBatch, pruneControls, clearControls") {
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

    test("publishCommandReply and awaitCommandReply before/after/timeout") {
        val store = InMemoryTurnStore()
        try {
            TurnStoreContractTests.testCommandReplyBeforeAndAfterAwait(store)
        } finally {
            store.close()
        }
    }

    test("listActiveAgentIds and multi-agent isolation") {
        val clock = FakeClock()
        val store = InMemoryTurnStore(leaseTtlMs = 5_000L, claimTtlMs = 10_000L, nowMs = clock::now)
        try {
            TurnStoreContractTests.testListActiveAgentIdsAndMultiAgentIsolation(store) { delta -> clock.advance(delta) }
        } finally {
            store.close()
        }
    }

    test("closed InMemoryTurnStore rejects subsequent operations") {
        val store = InMemoryTurnStore()
        store.close()
        store.close() // idempotent
        assertFailsWith<IllegalStateException> {
            store.getTurnState(AgentId(1))
        }
        assertFailsWith<IllegalStateException> {
            store.startTurn(AgentId(1), "t", TurnState.RequestLlm.Streaming(1L, 0))
        }
    }
}
