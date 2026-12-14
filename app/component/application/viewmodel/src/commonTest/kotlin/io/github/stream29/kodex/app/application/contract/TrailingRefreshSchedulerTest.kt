@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.application.contract

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class TrailingRefreshSchedulerTest {
    @Test
    fun singleFlightCoalescesBurstDuringInFlightReadAndRunsAtExactTrailingWindow() = runTest {
        var inFlight = 0
        var maxConcurrency = 0
        var cancelledReads = 0
        val startedReads = mutableListOf<Int>()
        val gates = ArrayDeque<CompletableDeferred<Unit>>()
        var latestValue = 0

        val scheduler = createTrailingRefreshScheduler(
            scope = backgroundScope,
            window = 200.milliseconds,
            initialActive = true,
            initialDirty = false,
        ) {
            val captured = latestValue
            inFlight++
            if (inFlight > maxConcurrency) maxConcurrency = inFlight
            startedReads += captured
            val gate = CompletableDeferred<Unit>()
            gates.addLast(gate)
            try {
                gate.await()
            } catch (cancelled: CancellationException) {
                cancelledReads++
                throw cancelled
            } finally {
                inFlight--
            }
        }

        try {
            // First eligible read starts immediately.
            latestValue = 1
            scheduler.requestRefresh()
            runCurrent()
            assertEquals(listOf(1), startedReads)
            assertEquals(1, inFlight)

            // Continuous invalidations while first read is suspended never cancel or overlap it.
            for (v in 2..10) {
                latestValue = v
                scheduler.requestRefresh()
                runCurrent()
            }
            assertEquals(listOf(1), startedReads)
            assertEquals(1, maxConcurrency)
            assertEquals(0, cancelledReads)

            // Complete first read: trailing window counts from completion.
            gates.removeFirst().complete(Unit)
            runCurrent()
            assertEquals(listOf(1), startedReads)

            // 1ms before window elapses: still no trailing read.
            advanceTimeBy(199.milliseconds)
            runCurrent()
            assertEquals(listOf(1), startedReads)

            // Additional invalidation inside the window updates latest value without resetting deadline.
            latestValue = 11
            scheduler.requestRefresh()
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(listOf(1, 11), startedReads)
            assertEquals(1, maxConcurrency)
            assertEquals(0, cancelledReads)

            // Dirtying again during the trailing read triggers another trailing round after completion.
            latestValue = 12
            scheduler.requestRefresh()
            gates.removeFirst().complete(Unit)
            runCurrent()
            assertEquals(listOf(1, 11), startedReads)
            advanceTimeBy(199.milliseconds)
            runCurrent()
            assertEquals(listOf(1, 11), startedReads)
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(listOf(1, 11, 12), startedReads)
            gates.removeFirst().complete(Unit)
            runCurrent()

            // No further dirtiness -> sleeps indefinitely.
            advanceTimeBy(5_000.milliseconds)
            runCurrent()
            assertEquals(listOf(1, 11, 12), startedReads)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun continuousStreamDoesNotStarveBecauseWindowDeadlineIsNotReset() = runTest {
        val observed = mutableListOf<Int>()
        var latest = 0
        val scheduler = createTrailingRefreshScheduler(
            scope = backgroundScope,
            window = 250.milliseconds,
            initialActive = true,
            initialDirty = true,
        ) {
            observed += latest
        }

        try {
            // Initial dirty read runs immediately.
            runCurrent()
            assertEquals(listOf(0), observed)

            // First ordinary invalidation after idle starts a fixed 250ms window.
            latest = 1
            scheduler.requestRefresh()
            runCurrent()
            assertEquals(listOf(0), observed)

            // Keep emitting every 50ms inside the 250ms window; deadline must not shift.
            repeat(4) { step ->
                advanceTimeBy(50.milliseconds)
                latest = step + 2
                scheduler.requestRefresh()
                runCurrent()
            }
            // Elapsed since first invalidation: 200ms -> still waiting.
            assertEquals(listOf(0), observed)

            advanceTimeBy(49.milliseconds)
            runCurrent()
            assertEquals(listOf(0), observed)

            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(listOf(0, 5), observed)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun forceRefreshSkipsWindowCannotBeOverwrittenByNormalRefreshAndNeverPreemptsInFlight() = runTest {
        val reads = mutableListOf<String>()
        var current = "v0"
        var gate: CompletableDeferred<Unit>? = null
        val scheduler = createTrailingRefreshScheduler(
            scope = backgroundScope,
            window = 300.milliseconds,
            initialActive = true,
            initialDirty = true,
        ) {
            reads += current
            gate?.await()
        }

        try {
            runCurrent()
            assertEquals(listOf("v0"), reads)

            // Idle ordinary invalidation enters 300ms window, then forced refresh skips remaining wait.
            current = "v1"
            scheduler.requestRefresh()
            runCurrent()
            advanceTimeBy(100.milliseconds)
            runCurrent()
            assertEquals(listOf("v0"), reads)

            current = "v2-forced"
            scheduler.requestImmediateRefresh()
            // Subsequent ordinary refresh must NOT overwrite the forced flag.
            current = "v3-after-forced"
            scheduler.requestRefresh()
            runCurrent()
            assertEquals(listOf("v0", "v3-after-forced"), reads)

            // Forced refresh during an in-flight read does NOT cancel it, and runs immediately on completion.
            val inFlightGate = CompletableDeferred<Unit>()
            gate = inFlightGate
            current = "v4-inflight"
            scheduler.requestImmediateRefresh()
            runCurrent()
            assertEquals(listOf("v0", "v3-after-forced", "v4-inflight"), reads)

            current = "v5-forced-during-read"
            scheduler.requestImmediateRefresh()
            current = "v6-normal-after-forced"
            scheduler.requestRefresh()
            runCurrent()
            assertEquals(3, reads.size, "Forced refresh must not preempt in-flight read")

            gate = null
            inFlightGate.complete(Unit)
            runCurrent()
            assertEquals(listOf("v0", "v3-after-forced", "v4-inflight", "v6-normal-after-forced"), reads)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun inactiveStateDefersNormalRefreshesPreservesInFlightAllowsForceAndFlushesDirtyOnActivate() = runTest {
        val reads = mutableListOf<String>()
        var current = "initial"
        var gate: CompletableDeferred<Unit>? = null
        val scheduler = createTrailingRefreshScheduler(
            scope = backgroundScope,
            window = 300.milliseconds,
            initialActive = false,
            initialDirty = true,
        ) {
            reads += current
            gate?.await()
        }

        try {
            // Starts inactive even though initialDirty=true -> no read while background.
            runCurrent()
            advanceTimeBy(1_000.milliseconds)
            runCurrent()
            assertTrue(reads.isEmpty())

            // Forced refresh still runs while inactive.
            current = "renamed-in-bg"
            scheduler.requestImmediateRefresh()
            runCurrent()
            assertEquals(listOf("renamed-in-bg"), reads)

            // Activating while clean does NOT read again.
            scheduler.setActive(true)
            runCurrent()
            assertEquals(listOf("renamed-in-bg"), reads)

            // Deactivating during an in-flight read does NOT cancel it; dirtiness is retained until re-activated.
            val inFlightGate = CompletableDeferred<Unit>()
            gate = inFlightGate
            current = "fg-read"
            scheduler.requestImmediateRefresh()
            runCurrent()
            assertEquals(listOf("renamed-in-bg", "fg-read"), reads)

            scheduler.setActive(false)
            current = "bg-dirty"
            scheduler.requestRefresh()
            runCurrent()
            assertFalse(inFlightGate.isCancelled)
            gate = null
            inFlightGate.complete(Unit)
            runCurrent()
            advanceTimeBy(1_000.milliseconds)
            runCurrent()
            assertEquals(listOf("renamed-in-bg", "fg-read"), reads)

            // Re-activating while dirty flushes immediately without waiting 300ms.
            scheduler.setActive(true)
            runCurrent()
            assertEquals(listOf("renamed-in-bg", "fg-read", "bg-dirty"), reads)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun closeCancelsBothInFlightReadAndPendingWindowWithoutLeaks() = runTest {
        // Case 1: close while in-flight read is suspended
        var inFlightCancelled = false
        val entered = CompletableDeferred<Unit>()
        val blocker = CompletableDeferred<Unit>()
        val inFlightScheduler = createTrailingRefreshScheduler(
            scope = backgroundScope,
            window = 200.milliseconds,
            initialActive = true,
            initialDirty = true,
        ) {
            entered.complete(Unit)
            try {
                blocker.await()
            } catch (cancelled: CancellationException) {
                inFlightCancelled = true
                throw cancelled
            }
        }
        runCurrent()
        assertTrue(entered.isCompleted)
        inFlightScheduler.close()
        runCurrent()
        assertTrue(inFlightCancelled)

        // Case 2: close while waiting in trailing window leaves zero pending callbacks
        var count = 0
        val waitingScheduler = createTrailingRefreshScheduler(
            scope = backgroundScope,
            window = 200.milliseconds,
            initialActive = true,
            initialDirty = true,
        ) {
            count++
        }
        runCurrent()
        assertEquals(1, count)
        waitingScheduler.requestRefresh()
        runCurrent()
        advanceTimeBy(100.milliseconds)
        runCurrent()
        waitingScheduler.close()
        waitingScheduler.requestRefresh()
        waitingScheduler.requestImmediateRefresh()
        advanceTimeBy(1_000.milliseconds)
        runCurrent()
        assertEquals(1, count)
    }
}
