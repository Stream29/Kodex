package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private const val SECOND = 1_000_000_000L

private fun assertEffective(expected: Long?, samples: List<TpsObservation>) {
    val estimate = estimateTpsWindow(samples)
    assertEquals(TpsEstimateMode.WindowEndToEnd, estimate.estimateMode)
    assertEquals(samples.size, estimate.windowSampleCount)
    assertEquals(expected, estimate.effectiveE2eTps)
    assertNull(estimate.decodeTps)
    assertNull(estimate.fixedOverheadNs)
}

val tpsWindowTest by testSuite {
    test("the pooled rate includes zero output durations and distinguishes an empty window") {
        assertEffective(null, emptyList())
        assertEffective(0, listOf(TpsObservation(0, SECOND)))
        assertEffective(33, listOf(TpsObservation(100, 3 * SECOND)))
        // Five positive observations, 1500 tokens in 25 seconds including the zero.
        assertEffective(60, (1L..5L).map { TpsObservation(100 * it, it * SECOND) } + TpsObservation(0, 10 * SECOND))
    }

    test("span and sample count gates include their exact lower bounds") {
        assertEffective(100, List(6) { TpsObservation(100, SECOND) })
        val line = (1L..6L).map { TpsObservation(60 * it, (2 + it) * SECOND) }
        assertEffective(38, line.dropLast(1) + TpsObservation(359, 8 * SECOND))
        for (ordered in listOf(line, line.reversed())) {
            val estimate = estimateTpsWindow(ordered)
            assertEquals(TpsEstimateMode.WindowDecode, estimate.estimateMode)
            assertEquals(60, estimate.decodeTps)
            assertEquals(2 * SECOND, estimate.fixedOverheadNs)
            assertEquals(38, estimate.effectiveE2eTps)
        }
    }

    test("two tenfold latency spikes cannot move the median slope or intercept") {
        val samples = (1L..20L).map {
            val factor = if (it == 4L || it == 17L) 10 else 1
            TpsObservation(100 * it, (3 + it) * SECOND * factor)
        }
        // 21000 tokens in 270 + 9 * (7 + 20) seconds.
        assertEquals(TpsEstimate(20, 41, 100, 3 * SECOND), estimateTpsWindow(samples))
    }

    test("close pairs count for rank correlation but not slope; negative overhead is absent") {
        val cluster = (0L..4L).map { TpsObservation(100 + it * 10, (it + 1) * SECOND) }
        val far = TpsObservation(420, 63 * SECOND)
        // Only cross-cluster slopes qualify; the middle pair takes 60 seconds for 300 tokens.
        val result = estimateTpsWindow(cluster + far)
        assertEquals(5, result.decodeTps)
        assertNull(result.fixedOverheadNs)
        assertEffective(13, cluster.mapIndexed { i, point -> point.copy(totalElapsedNs = (5 - i) * SECOND) } + far)
    }

    test("weak correlation, negative slopes and a zero median slope all use the pooled rate") {
        fun observations(vararg seconds: Int) =
            seconds.mapIndexed { i, t -> TpsObservation((i + 1) * 100L, t * SECOND) }
        assertEffective(100, observations(6, 1, 4, 2, 5, 3))
        assertEffective(100, observations(6, 5, 4, 3, 2, 1))
        assertEffective(300, observations(1, 1, 1, 1, 1, 2))
    }

    test("sums need not fit in Long and near-limit differences keep their sign") {
        assertEffective(SECOND, List(6) { TpsObservation(Long.MAX_VALUE, Long.MAX_VALUE) })
        val huge = (0L..5L).map { TpsObservation(Long.MAX_VALUE - 60 * it, Long.MAX_VALUE - 60 * it) }
        assertEquals(TpsEstimate(6, SECOND, SECOND, 0), estimateTpsWindow(huge))
        assertFailsWith<IllegalArgumentException> { estimateTpsWindow(List(21) { TpsObservation(1, 1) }) }
    }
}
