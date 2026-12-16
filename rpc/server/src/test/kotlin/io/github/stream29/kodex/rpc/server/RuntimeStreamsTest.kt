@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals

val runtimeStreamsTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("Head reads follow readiness and reconnects, with slow reconciliation after a missed event") {
        runTest {
            val invalidations = MutableSharedFlow<Unit>()
            val observed = mutableListOf<TimelineHead>()
            var durable = TimelineHead(RevertClock(1), 0)
            var reads = 0
            backgroundScope.launch {
                invalidations.durableHeads {
                    reads++
                    durable
                }.toList(observed)
            }
            runCurrent()
            assertEquals(0, reads)
            invalidations.emit(Unit)
            advanceTimeBy(10_000)
            assertEquals(1, reads)
            assertEquals(listOf(durable), observed)
            durable = durable.copy(headIndex = 1)
            invalidations.emit(Unit)
            runCurrent()
            assertEquals(durable, observed.last())
            invalidations.emit(Unit)
            runCurrent()
            assertEquals(3, reads)
            assertEquals(2, observed.size)
            durable = TimelineHead(RevertClock(2), 0)
            advanceTimeBy(30_001)
            assertEquals(4, reads)
            assertEquals(durable, observed.last())
        }
    }
}
