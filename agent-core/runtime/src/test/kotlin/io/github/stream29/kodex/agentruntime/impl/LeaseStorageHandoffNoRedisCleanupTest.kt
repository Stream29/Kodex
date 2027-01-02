package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStateTransitionResult
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoffObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class RecordingTurnStore(
    private val delegate: InMemoryTurnStore,
) : TurnStore by delegate {
    var revokeSealedStreamCount: Int = 0
    var releaseAndWakeCount: Int = 0
    var finishTurnIfIdleCount: Int = 0
    var transitionTurnStateCount: Int = 0
    var publishHeadCount: Int = 0
    var publishTurnErrorCount: Int = 0
    var ackControlCount: Int = 0
    var pruneControlsCount: Int = 0

    fun resetCounters() {
        revokeSealedStreamCount = 0
        releaseAndWakeCount = 0
        finishTurnIfIdleCount = 0
        transitionTurnStateCount = 0
        publishHeadCount = 0
        publishTurnErrorCount = 0
        ackControlCount = 0
        pruneControlsCount = 0
    }

    override suspend fun revokeSealedStream(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        expectedRevertClock: RevertClock?,
        expectedTurnClock: TurnClock?,
        expectedFlowId: String?,
    ): Boolean {
        revokeSealedStreamCount++
        return delegate.revokeSealedStream(
            agentId,
            expectedLeaseId,
            expectedRevertClock,
            expectedTurnClock,
            expectedFlowId,
        )
    }

    override suspend fun releaseAndWake(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stopSettled: Boolean,
        wakeEvenIfIdle: Boolean,
        preserveSealedStream: Boolean,
    ): TurnReleasePhase {
        releaseAndWakeCount++
        return delegate.releaseAndWake(agentId, leaseId, stopSettled, wakeEvenIfIdle, preserveSealedStream)
    }

    override suspend fun finishTurnIfIdle(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        expectedControlsVersion: Long,
        preserveSealedStream: Boolean,
    ): Boolean {
        finishTurnIfIdleCount++
        return delegate.finishTurnIfIdle(agentId, leaseId, expectedControlsVersion, preserveSealedStream)
    }

    override suspend fun transitionTurnStateWithCompanion(
        agentId: AgentId,
        expected: TurnState.Active,
        next: TurnState.Active,
        confirmIssued: Boolean,
    ): TurnStateTransitionResult {
        transitionTurnStateCount++
        return delegate.transitionTurnStateWithCompanion(agentId, expected, next, confirmIssued)
    }

    override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
        publishHeadCount++
        delegate.publishHead(agentId, head)
    }

    override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
        publishTurnErrorCount++
        delegate.publishTurnError(agentId, error)
    }

    override suspend fun ackControl(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        rawToken: String,
        expectedVersion: Long?,
        expectedIndex: Int?,
    ): Boolean {
        ackControlCount++
        return delegate.ackControl(agentId, leaseId, rawToken, expectedVersion, expectedIndex)
    }

    override suspend fun pruneControls(agentId: AgentId, oldRevertClock: RevertClock): List<TurnControl> {
        pruneControlsCount++
        return delegate.pruneControls(agentId, oldRevertClock)
    }
}

private class RecordingNotificationCallbacks : TurnNotificationCallbacks {
    var completedCount: Int = 0
    var terminatedCount: Int = 0
    var failedCount: Int = 0

    fun reset() {
        completedCount = 0
        terminatedCount = 0
        failedCount = 0
    }

    override fun onTurnFailed(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        revertClock: RevertClock,
        error: TurnError,
    ) {
        failedCount++
    }

    override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) {
        completedCount++
    }

    override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) {
        terminatedCount++
    }
}

val leaseStorageHandoffNoRedisCleanupTest by testSuite {
    test("direct StorageHandoff skips revokeSealedStream and all shared Redis mutations") {
        val rawStore = InMemoryTurnStore(leaseTtlMs = 30_000L)
        val store = RecordingTurnStore(rawStore)
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val callbacks = RecordingNotificationCallbacks()
        store.enqueueControl(testAgent, steer("handoff-direct"))

        val provider = ScriptedProvider { _, _ ->
            store.resetCounters()
            callbacks.reset()
            throw StorageHandoff()
        }
        val runtime = runtimeForTest(storage, store, provider, callbacks)
        try {
            assertFailsWith<StorageHandoff> {
                runtime.drainControls()
            }
            assertEquals(0, store.revokeSealedStreamCount)
            assertEquals(0, store.releaseAndWakeCount)
            assertEquals(0, store.finishTurnIfIdleCount)
            assertEquals(0, store.transitionTurnStateCount)
            assertEquals(0, store.publishHeadCount)
            assertEquals(0, store.publishTurnErrorCount)
            assertEquals(0, store.ackControlCount)
            assertEquals(0, store.pruneControlsCount)
            assertEquals(0, callbacks.completedCount)
            assertEquals(0, callbacks.terminatedCount)
            assertEquals(0, callbacks.failedCount)
            assertTrue(rawStore.getTurnState(testAgent) is TurnState.Active)
        } finally {
            rawStore.close()
        }
    }

    test("cancel-race with StorageHandoffObserver marked skips revokeSealedStream and all shared Redis mutations") {
        val rawStore = InMemoryTurnStore(leaseTtlMs = 30_000L)
        val store = RecordingTurnStore(rawStore)
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val callbacks = RecordingNotificationCallbacks()
        store.enqueueControl(testAgent, steer("handoff-cancel-race"))

        val provider = ScriptedProvider { _, _ ->
            val observer = checkNotNull(currentCoroutineContext()[StorageHandoffObserver]) {
                "LeaseAndLifecycleLayer must install StorageHandoffObserver into worker context."
            }
            store.resetCounters()
            callbacks.reset()
            observer.markObserved()
            throw CancellationException("cancelled concurrently after PG handoff")
        }
        val runtime = runtimeForTest(storage, store, provider, callbacks)
        try {
            assertFailsWith<CancellationException> {
                runtime.drainControls()
            }
            assertEquals(0, store.revokeSealedStreamCount)
            assertEquals(0, store.releaseAndWakeCount)
            assertEquals(0, store.finishTurnIfIdleCount)
            assertEquals(0, store.transitionTurnStateCount)
            assertEquals(0, store.publishHeadCount)
            assertEquals(0, store.publishTurnErrorCount)
            assertEquals(0, store.ackControlCount)
            assertEquals(0, store.pruneControlsCount)
            assertEquals(0, callbacks.completedCount)
            assertEquals(0, callbacks.terminatedCount)
            assertEquals(0, callbacks.failedCount)
            assertTrue(rawStore.getTurnState(testAgent) is TurnState.Active)
        } finally {
            rawStore.close()
        }
    }

    test("wrapped StorageHandoff cause skips revokeSealedStream and all shared Redis mutations") {
        val rawStore = InMemoryTurnStore(leaseTtlMs = 30_000L)
        val store = RecordingTurnStore(rawStore)
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val callbacks = RecordingNotificationCallbacks()
        store.enqueueControl(testAgent, steer("handoff-wrapped"))

        val provider = ScriptedProvider { _, _ ->
            store.resetCounters()
            callbacks.reset()
            throw IllegalStateException("outer wrapper", StorageHandoff())
        }
        val runtime = runtimeForTest(storage, store, provider, callbacks)
        try {
            assertFailsWith<IllegalStateException> {
                runtime.drainControls()
            }
            assertEquals(0, store.revokeSealedStreamCount)
            assertEquals(0, store.releaseAndWakeCount)
            assertEquals(0, store.finishTurnIfIdleCount)
            assertEquals(0, store.transitionTurnStateCount)
            assertEquals(0, store.publishHeadCount)
            assertEquals(0, store.publishTurnErrorCount)
            assertEquals(0, store.ackControlCount)
            assertEquals(0, store.pruneControlsCount)
            assertEquals(0, callbacks.completedCount)
            assertEquals(0, callbacks.terminatedCount)
            assertEquals(0, callbacks.failedCount)
            assertTrue(rawStore.getTurnState(testAgent) is TurnState.Active)
        } finally {
            rawStore.close()
        }
    }

    test("ordinary non-handoff failure still performs normal cleanup settlement") {
        val rawStore = InMemoryTurnStore(leaseTtlMs = 30_000L)
        val store = RecordingTurnStore(rawStore)
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val callbacks = RecordingNotificationCallbacks()
        store.enqueueControl(testAgent, steer("ordinary-failure"))

        val provider = ScriptedProvider { _, _ ->
            store.resetCounters()
            callbacks.reset()
            throw IllegalStateException("ordinary-provider-crash")
        }
        val runtime = runtimeForTest(storage, store, provider, callbacks)
        try {
            runCatching { runtime.drainControls() }
            assertTrue(
                store.releaseAndWakeCount + store.finishTurnIfIdleCount > 0,
                "Normal failure must settle and release the lease.",
            )
            assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))
        } finally {
            rawStore.close()
        }
    }
}
