@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.stream29.kodex.utils.testmodeldsl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Independent concurrency probe verifying that sibling tests under [TestCompartment.Concurrent]
 * truly overlap in monotonic wall-clock time (`peakConcurrency >= 2` and positive interval overlap)
 * and that a shared worker-level [Semaphore] caps peak active workers cleanly without custom
 * per-suite compartments.
 *
 * Uses bounded [CompletableDeferred] rendezvous barriers instead of thread-blocking spin waits so
 * the probe verifies true concurrency on multi-core hosts (`jvm`, Native) without deadlocking the
 * single-threaded `wasmJs` event loop.
 */
val concurrentOverlapProbeTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    val overlapState = OverlapProbeState()
    val boundedState = BoundedLimiterProbeState(limit = 2, totalWorkers = 3)

    test("worker A overlaps with worker B in wall-clock time and reaches peakConcurrency >= 2") {
        runOverlapWorker(
            state = overlapState,
            myEntered = overlapState.enteredA,
            otherEntered = overlapState.enteredB,
            myFinished = overlapState.finishedA,
            otherFinished = overlapState.finishedB,
            myInterval = overlapState.intervalA,
        )
    }

    test("worker B overlaps with worker A in wall-clock time and reaches peakConcurrency >= 2") {
        runOverlapWorker(
            state = overlapState,
            myEntered = overlapState.enteredB,
            otherEntered = overlapState.enteredA,
            myFinished = overlapState.finishedB,
            otherFinished = overlapState.finishedA,
            myInterval = overlapState.intervalB,
        )
    }

    test("shared semaphore worker 1 respects bounded concurrency cap of 2") {
        runBoundedLimiterWorker(boundedState)
    }

    test("shared semaphore worker 2 respects bounded concurrency cap of 2") {
        runBoundedLimiterWorker(boundedState)
    }

    test("shared semaphore worker 3 respects bounded concurrency cap of 2") {
        runBoundedLimiterWorker(boundedState)
    }
}

private data class ProbeInterval(
    val start: Duration,
    val end: Duration,
)

private class OverlapProbeState {
    val epoch: TimeMark = TimeSource.Monotonic.markNow()
    val activeCount: AtomicInt = AtomicInt(0)
    val peakConcurrency: AtomicInt = AtomicInt(0)
    val enteredA: CompletableDeferred<Unit> = CompletableDeferred()
    val enteredB: CompletableDeferred<Unit> = CompletableDeferred()
    val finishedA: CompletableDeferred<Unit> = CompletableDeferred()
    val finishedB: CompletableDeferred<Unit> = CompletableDeferred()
    val intervalA: AtomicReference<ProbeInterval?> = AtomicReference(null)
    val intervalB: AtomicReference<ProbeInterval?> = AtomicReference(null)
}

private class BoundedLimiterProbeState(
    val limit: Int,
    val totalWorkers: Int,
) {
    val limiter: Semaphore = Semaphore(limit)
    val activeCount: AtomicInt = AtomicInt(0)
    val peakConcurrency: AtomicInt = AtomicInt(0)
    val completedWorkers: AtomicInt = AtomicInt(0)
    val limitReached: CompletableDeferred<Unit> = CompletableDeferred()
    val allFinished: CompletableDeferred<Unit> = CompletableDeferred()
}

private suspend fun runOverlapWorker(
    state: OverlapProbeState,
    myEntered: CompletableDeferred<Unit>,
    otherEntered: CompletableDeferred<Unit>,
    myFinished: CompletableDeferred<Unit>,
    otherFinished: CompletableDeferred<Unit>,
    myInterval: AtomicReference<ProbeInterval?>,
) {
    val start = state.epoch.elapsedNow()
    val activeNow = state.activeCount.incrementAndFetch()
    recordPeak(state.peakConcurrency, activeNow)
    try {
        myEntered.complete(Unit)
        withTimeout(5.seconds) {
            otherEntered.await()
        }
        delay(30.milliseconds)
    } finally {
        val end = state.epoch.elapsedNow()
        myInterval.store(ProbeInterval(start = start, end = end))
        state.activeCount.decrementAndFetch()
        myFinished.complete(Unit)
    }

    withTimeout(5.seconds) {
        otherFinished.await()
    }

    val observedPeak = state.peakConcurrency.load()
    assertTrue(
        observedPeak >= 2,
        "Expected atomic peakConcurrency >= 2 under TestCompartment.Concurrent, observed $observedPeak",
    )
    val first = assertNotNull(state.intervalA.load(), "Worker A wall-clock interval was not recorded")
    val second = assertNotNull(state.intervalB.load(), "Worker B wall-clock interval was not recorded")
    val overlapStart = if (first.start >= second.start) first.start else second.start
    val overlapEnd = if (first.end <= second.end) first.end else second.end
    assertTrue(
        overlapEnd > overlapStart,
        "Expected strictly positive monotonic wall-clock overlap between worker A ($first) and worker B ($second), peak=$observedPeak",
    )
}

private suspend fun runBoundedLimiterWorker(state: BoundedLimiterProbeState) {
    try {
        state.limiter.withPermit {
            val activeNow = state.activeCount.incrementAndFetch()
            recordPeak(state.peakConcurrency, activeNow)
            try {
                assertTrue(
                    activeNow <= state.limit,
                    "Shared Semaphore(${state.limit}) exceeded cap with $activeNow active workers",
                )
                if (activeNow >= state.limit) {
                    state.limitReached.complete(Unit)
                } else {
                    withTimeout(5.seconds) {
                        state.limitReached.await()
                    }
                }
                delay(20.milliseconds)
            } finally {
                state.activeCount.decrementAndFetch()
            }
        }
    } finally {
        if (state.completedWorkers.incrementAndFetch() >= state.totalWorkers) {
            state.allFinished.complete(Unit)
        }
    }

    withTimeout(5.seconds) {
        state.allFinished.await()
    }
    assertEquals(
        state.limit,
        state.peakConcurrency.load(),
        "Expected shared Semaphore(${state.limit}) peak concurrency to equal ${state.limit}",
    )
}

private fun recordPeak(peak: AtomicInt, candidate: Int) {
    while (true) {
        val current = peak.load()
        if (candidate <= current) return
        if (peak.compareAndSet(current, candidate)) return
    }
}
