package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val agentStatusMetricsTest by testSuite {
    val sample = ResponseTpsSample(39L, 2_000_000_000L)

    test("labels degrade from full usage through compact usage to percent only") {
        val metrics = AgentStatusMetrics(64_000L, 256_000L, sample)
        assertEquals(
            listOf("64000t/256000t(25%) 20tps", "64k/256k(25%) 20tps", "25% 20tps", "25%"),
            AgentStatusMetricsFormat.entries.map(metrics::label),
        )
        val small = AgentStatusMetrics(512L, 1_500L, null)
        assertEquals("512t/2k(34%)", small.label(AgentStatusMetricsFormat.CompactK))
        assertEquals("1250t/1000t(125%)", AgentStatusMetrics(1_250L, 1_000L, null).fullLabel())
    }

    test("unknown context capacity retains the used count") {
        for (capacity in listOf(null, 0L, -1L)) {
            val metrics = AgentStatusMetrics(64_000L, capacity, sample)
            assertNull(metrics.effectiveContextWindow)
            assertEquals(
                listOf("64000t 20tps", "64k 20tps", "64k 20tps", "64k"),
                AgentStatusMetricsFormat.entries.map(metrics::label),
            )
            assertTrue("64000 tokens (context window size unknown)" in metrics.tooltipText())
        }
    }

    test("true zero remains distinct from missing measurements") {
        assertEquals("0tps", AgentStatusMetrics(null, null, ResponseTpsSample(0, 1)).fullLabel())
        assertEquals("20tps", AgentStatusMetrics(null, null, sample).fullLabel())
        assertEquals("", AgentStatusMetrics(0, null, null).fullLabel())
        assertEquals("0t/1000t(0%)", AgentStatusMetrics(0, 1_000, null).fullLabel())
        assertNull(agentPageStatusMetrics(null, OpenAiModelId("none"), emptyList(), null))
        assertFailsWith<IllegalArgumentException> { ResponseTpsSample(-1, 1) }
        assertFailsWith<IllegalArgumentException> { ResponseTpsSample(1, 0) }
    }

    test("compact token labels use k and M without changing throughput") {
        val metrics = AgentStatusMetrics(315_000, 1_050_000, sample)
        assertEquals("315k/1.05M(30%) 20tps", metrics.label(AgentStatusMetricsFormat.CompactK))
        assertEquals("999k", formatCompactTokenCount(999_499))
        assertEquals("1M", formatCompactTokenCount(999_500))
        assertEquals("2.5M", formatCompactTokenCount(2_500_000))
    }

    test("switching models uses shared resolveModelInfo including prefix match and 272k fallback") {
        val first = ModelInfo(OpenAiModelId("first"), "First", contextWindow = 320_000, effectiveContextWindowPercent = 80)
        val second = first.copy(slug = OpenAiModelId("second"), contextWindow = 160_000)
        val models = listOf(first, second)
        assertEquals("64000t/256000t(25%) 20tps", agentPageStatusMetrics(64_000, first.slug, models, sample)?.fullLabel())
        assertEquals("64000t/256000t(25%) 20tps", agentPageStatusMetrics(64_000, OpenAiModelId("first-preview"), models, sample)?.fullLabel())
        assertEquals("64000t/128000t(50%) 20tps", agentPageStatusMetrics(64_000, second.slug, models, sample)?.fullLabel())
        // Unknown model in non-empty catalog resolves via shared 272k * 95% = 258,400 fallback
        assertEquals("64000t/258400t(25%) 20tps", agentPageStatusMetrics(64_000, OpenAiModelId("unknown"), models, sample)?.fullLabel())
        // Empty catalog (not loaded yet) leaves capacity unknown
        assertEquals("64000t 20tps", agentPageStatusMetrics(64_000, OpenAiModelId("unknown"), emptyList(), sample)?.fullLabel())
    }

    test("tooltip explains effective capacity and client-observed estimated speed") {
        val zero = AgentStatusMetrics(64_000L, 256_000L, ResponseTpsSample(0, 1)).tooltipText()
        assertTrue("64000 of 256000 tokens (25% of the effective context window)" in zero)
        assertTrue("Estimated output speed of the latest completed response: 0 tps" in zero)
        assertTrue("based on client-observed response time, not live generation speed" in zero)
        assertFalse("tps" in AgentStatusMetrics(64_000L, 256_000L, null).tooltipText())
    }
}
