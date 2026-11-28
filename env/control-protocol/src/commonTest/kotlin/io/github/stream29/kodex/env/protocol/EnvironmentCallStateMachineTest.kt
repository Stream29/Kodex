package io.github.stream29.kodex.env.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnvironmentCallStateMachineTest {

    private val envA = EnvironmentId("env-a")
    private val envB = EnvironmentId("env-b")
    private val shellOp = EnvironmentOperation.ExecCommand(command = "echo hi", workingDirectory = "/repo")
    private val patchOp = EnvironmentOperation.ApplyPatch(workingDirectory = "/repo", patch = "*** Begin Patch")

    @Test
    fun offlineMissingCapabilityAndConcurrencyLimitFailImmediatelyWithoutSideEffects() {
        val tracker = EnvironmentCallTracker()

        // Offline environment fails immediately (no queueing)
        val offlineState = tracker.beginCall(ExecutionCallId("call-offline"), envA, shellOp)
        val offlineFailed = assertIs<RemoteCallState.FailedNotDispatched>(offlineState)
        assertEquals(NotDispatchedReason.EnvironmentOffline, offlineFailed.reason)
        assertTrue(offlineFailed.isTerminal)
        assertFalse(offlineFailed.sideEffectsPossible)

        // Attach with only Shell capability and maxConcurrentCalls = 1
        val attached = tracker.attachConnection(
            environmentId = envA,
            capabilities = EnvironmentCapabilities(
                capabilities = setOf(EnvironmentCapability.Shell),
                maxConcurrentCalls = 1,
            ),
        )
        assertEquals(ConnectionGeneration(1L), attached.generation)
        assertTrue(attached.terminatedCalls.isEmpty())

        // Missing capability fails immediately
        val unsupportedState = tracker.beginCall(ExecutionCallId("call-patch"), envA, patchOp)
        val unsupportedFailed = assertIs<RemoteCallState.FailedNotDispatched>(unsupportedState)
        assertEquals(NotDispatchedReason.CapabilityUnsupported, unsupportedFailed.reason)
        assertTrue(unsupportedFailed.isTerminal)
        assertFalse(unsupportedFailed.sideEffectsPossible)

        // First call succeeds dispatch
        val call1 = ExecutionCallId("call-1")
        assertEquals(RemoteCallState.Dispatched(ConnectionGeneration(1L)), tracker.beginCall(call1, envA, shellOp))
        assertEquals(1, tracker.activeCallCount(envA))

        // Duplicate callId does not clobber existing active call
        val duplicateState = tracker.beginCall(call1, envA, shellOp)
        val duplicateFailed = assertIs<RemoteCallState.FailedNotDispatched>(duplicateState)
        assertEquals(NotDispatchedReason.DuplicateCallId, duplicateFailed.reason)
        assertEquals(RemoteCallState.Dispatched(ConnectionGeneration(1L)), tracker.callState(call1))

        // Second concurrent call hits concurrency limit immediately
        val call2 = ExecutionCallId("call-2")
        val limitState = tracker.beginCall(call2, envA, shellOp)
        val limitFailed = assertIs<RemoteCallState.FailedNotDispatched>(limitState)
        assertEquals(NotDispatchedReason.ConcurrencyLimitReached, limitFailed.reason)
        assertFalse(limitFailed.sideEffectsPossible)

        // Completing call1 frees slot for call3
        val result = EnvironmentOperationResult.ShellOutput(
            sessionId = null,
            registrationNonce = null,
            output = "hi",
            exitCode = 0,
            running = false,
        )
        val done = tracker.onResult(call1, ConnectionGeneration(1L), EnvironmentCallOutcome.Succeeded(result))
        assertEquals(RemoteCallState.Succeeded(result), done)
        assertEquals(0, tracker.activeCallCount(envA))

        val call3 = ExecutionCallId("call-3")
        assertEquals(RemoteCallState.Dispatched(ConnectionGeneration(1L)), tracker.beginCall(call3, envA, shellOp))
    }

    @Test
    fun happyPathStreamingAndCancellationTransitionsWorkAsSpecified() {
        val tracker = EnvironmentCallTracker()
        val gen1 = tracker.attachConnection(
            envA,
            EnvironmentCapabilities(EnvironmentCapability.entries.toSet()),
        ).generation

        // Dispatched -> Streaming -> Succeeded
        val call1 = ExecutionCallId("call-stream")
        assertEquals(RemoteCallState.Dispatched(gen1), tracker.beginCall(call1, envA, shellOp))
        assertTrue(tracker.onChunk(call1, gen1))
        assertEquals(RemoteCallState.Streaming(gen1, chunksReceived = 1L), tracker.callState(call1))
        assertTrue(tracker.onChunk(call1, gen1))
        assertEquals(RemoteCallState.Streaming(gen1, chunksReceived = 2L), tracker.callState(call1))

        val expectedResult = EnvironmentOperationResult.ShellOutput(
            sessionId = 1,
            registrationNonce = "n1",
            output = "ok",
            exitCode = 0,
            running = false,
        )
        val terminal = tracker.onResult(call1, gen1, EnvironmentCallOutcome.Succeeded(expectedResult))
        assertEquals(RemoteCallState.Succeeded(expectedResult), terminal)

        // Late chunk or duplicate result on terminal call is silently rejected and never mutates state
        assertFalse(tracker.onChunk(call1, gen1))
        assertNull(tracker.onCancelRequested(call1))
        assertNull(
            tracker.onResult(
                call1,
                gen1,
                EnvironmentCallOutcome.ToolError(message = "late forged error"),
            ),
        )
        assertEquals(RemoteCallState.Succeeded(expectedResult), tracker.callState(call1))

        // Dispatched -> Cancelling -> CancelledByBackend
        val call2 = ExecutionCallId("call-cancel")
        tracker.beginCall(call2, envA, shellOp)
        assertEquals(gen1, tracker.onCancelRequested(call2))
        assertEquals(RemoteCallState.Cancelling(gen1), tracker.callState(call2))
        // In-flight chunk on valid generation is tolerated without leaving Cancelling
        assertTrue(tracker.onChunk(call2, gen1))
        assertEquals(RemoteCallState.Cancelling(gen1), tracker.callState(call2))

        val cancelled = tracker.onResult(call2, gen1, EnvironmentCallOutcome.Cancelled("user stopped"))
        assertEquals(RemoteCallState.CancelledByBackend("user stopped"), cancelled)
        assertTrue(cancelled!!.isTerminal)
    }

    @Test
    fun socketDropHeartbeatTimeoutAndStaleDetachHandleDisconnectsSafely() {
        val tracker = EnvironmentCallTracker()
        val gen1 = tracker.attachConnection(
            envA,
            EnvironmentCapabilities(setOf(EnvironmentCapability.Shell)),
        ).generation
        val call1 = ExecutionCallId("call-drop")
        tracker.beginCall(call1, envA, shellOp)

        val dropped = tracker.detachConnection(envA, gen1, DisconnectReason.HeartbeatTimeout)
        assertEquals(setOf(call1), dropped.keys)
        val failed = dropped.getValue(call1)
        assertEquals(gen1, failed.generation)
        assertEquals(DisconnectReason.HeartbeatTimeout, failed.reason)
        assertTrue(failed.isTerminal)
        assertTrue(failed.sideEffectsPossible)
        assertNull(tracker.activeGeneration(envA))

        // Reconnect assigns monotonic generation 2 (never resets to 1)
        val gen2 = tracker.attachConnection(
            envA,
            EnvironmentCapabilities(setOf(EnvironmentCapability.Shell)),
        ).generation
        assertEquals(ConnectionGeneration(2L), gen2)
        val call2 = ExecutionCallId("call-gen2")
        tracker.beginCall(call2, envA, shellOp)

        // Stale detach for gen1 is a strict no-op and does not harm gen2
        val staleDetach = tracker.detachConnection(envA, gen1, DisconnectReason.SocketClosed)
        assertTrue(staleDetach.isEmpty())
        assertEquals(gen2, tracker.activeGeneration(envA))
        assertEquals(RemoteCallState.Dispatched(gen2), tracker.callState(call2))
    }

    @Test
    fun generationPreemptionTerminatesOldCallsAndDropsLateFramesFromSupersededGeneration() {
        val tracker = EnvironmentCallTracker()
        val caps = EnvironmentCapabilities(setOf(EnvironmentCapability.Shell))
        val gen1 = tracker.attachConnection(envA, caps).generation
        val genB = tracker.attachConnection(envB, caps).generation

        val oldCall1 = ExecutionCallId("call-old-1")
        val oldCall2 = ExecutionCallId("call-old-2")
        val unrelatedCall = ExecutionCallId("call-env-b")
        tracker.beginCall(oldCall1, envA, shellOp)
        tracker.beginCall(oldCall2, envA, shellOp)
        tracker.onChunk(oldCall2, gen1)
        tracker.beginCall(unrelatedCall, envB, shellOp)

        // New connection on envA preempts gen1 -> gen2
        val reattached = tracker.attachConnection(envA, caps)
        assertEquals(ConnectionGeneration(2L), reattached.generation)
        assertEquals(setOf(oldCall1, oldCall2), reattached.terminatedCalls.keys)

        for (callId in listOf(oldCall1, oldCall2)) {
            val terminated = reattached.terminatedCalls.getValue(callId)
            assertEquals(gen1, terminated.generation)
            assertEquals(DisconnectReason.GenerationSuperseded, terminated.reason)
            assertTrue(terminated.isTerminal)
            assertTrue(terminated.sideEffectsPossible)
            assertEquals(terminated, tracker.callState(callId))
        }

        // Unrelated environment envB is untouched
        assertEquals(RemoteCallState.Dispatched(genB), tracker.callState(unrelatedCall))

        // Late/forged frames from superseded gen1 are dropped without mutating terminal state
        val forgedResult = EnvironmentCallOutcome.Succeeded(
            EnvironmentOperationResult.ShellOutput(
                sessionId = null,
                registrationNonce = null,
                output = "forged",
                exitCode = 0,
                running = false,
            ),
        )
        assertFalse(tracker.onChunk(oldCall1, gen1))
        assertNull(tracker.onResult(oldCall1, gen1, forgedResult))
        assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(tracker.callState(oldCall1))

        // Active call on gen2 rejects forged chunks/results claiming gen1
        val newCall = ExecutionCallId("call-new-1")
        assertEquals(RemoteCallState.Dispatched(reattached.generation), tracker.beginCall(newCall, envA, shellOp))
        assertFalse(tracker.onChunk(newCall, gen1))
        assertNull(tracker.onResult(newCall, gen1, forgedResult))
        assertEquals(RemoteCallState.Dispatched(reattached.generation), tracker.callState(newCall))
    }

    @Test
    fun lifecycleCallDeduplicatorRejectsDuplicatesResetsOnNewGenerationAndEvictsFifo() {
        assertFailsWith<IllegalArgumentException> { LifecycleCallDeduplicator(maxEntries = 0) }

        val deduplicator = LifecycleCallDeduplicator(maxEntries = 3)
        val gen1 = ConnectionGeneration(1L)
        val gen2 = ConnectionGeneration(2L)

        val c1 = ExecutionCallId("c-1")
        val c2 = ExecutionCallId("c-2")
        val c3 = ExecutionCallId("c-3")
        val c4 = ExecutionCallId("c-4")

        assertTrue(deduplicator.tryClaim(gen1, c1))
        assertFalse(deduplicator.tryClaim(gen1, c1))
        assertTrue(deduplicator.tryClaim(gen1, c2))
        assertTrue(deduplicator.tryClaim(gen1, c3))
        assertEquals(3, deduplicator.trackedCount)
        assertEquals(gen1, deduplicator.currentGeneration)

        // Adding 4th entry evicts oldest (c1) in FIFO order
        assertTrue(deduplicator.tryClaim(gen1, c4))
        assertEquals(3, deduplicator.trackedCount)
        assertFalse(deduplicator.tryClaim(gen1, c2))
        assertFalse(deduplicator.tryClaim(gen1, c3))
        assertFalse(deduplicator.tryClaim(gen1, c4))
        assertTrue(deduplicator.tryClaim(gen1, c1))

        // Newer generation automatically resets tracked set
        assertTrue(deduplicator.tryClaim(gen2, c4))
        assertEquals(gen2, deduplicator.currentGeneration)
        assertEquals(1, deduplicator.trackedCount)
        assertFalse(deduplicator.tryClaim(gen2, c4))

        // Older generation frame is rejected without regressing currentGeneration
        assertFalse(deduplicator.tryClaim(gen1, ExecutionCallId("c-stale")))
        assertEquals(gen2, deduplicator.currentGeneration)
        assertEquals(1, deduplicator.trackedCount)

        deduplicator.reset()
        assertNull(deduplicator.currentGeneration)
        assertEquals(0, deduplicator.trackedCount)
    }
}
