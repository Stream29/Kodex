package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import kotlin.math.roundToLong

public class AgentStatusMetrics(
    public val usedTokens: Long?,
    effectiveContextWindow: Long?,
    public val latestResponseTpsSample: ResponseTpsSample?,
) {
    public val effectiveContextWindow: Long? = effectiveContextWindow?.takeIf { it > 0L }

    private val percent: String? = this.effectiveContextWindow?.let { window ->
        usedTokens?.let { "${(it * 100.0 / window).roundToLong()}%" }
    }
    private val tps: Long? = latestResponseTpsSample?.let {
        (it.outputTokens * 1_000_000_000.0 / it.elapsedNanoseconds).roundToLong()
    }

    public fun fullLabel(): String = label(AgentStatusMetricsFormat.Full)

    public fun label(format: AgentStatusMetricsFormat): String {
        val compact = format != AgentStatusMetricsFormat.Full
        val usage = when (format) {
            AgentStatusMetricsFormat.Full, AgentStatusMetricsFormat.CompactK -> usedTokens?.let { used ->
                effectiveContextWindow?.let { window -> "${used.tokens(compact)}/${window.tokens(compact)}($percent)" }
                    ?: used.tokens(compact)
            }
            AgentStatusMetricsFormat.PercentAndTps, AgentStatusMetricsFormat.PercentOnly ->
                percent ?: usedTokens?.tokens(compact)
        }
        return listOfNotNull(
            usage,
            tps?.takeIf { format != AgentStatusMetricsFormat.PercentOnly }?.let { "${it}tps" },
        ).joinToString(" ")
    }

    public fun tooltipText(): String = listOfNotNull(
        usedTokens?.let { used ->
            effectiveContextWindow?.let { "Current context: $used of $it tokens ($percent of the effective context window)." }
                ?: "Current context: $used tokens (context window size unknown)."
        },
        tps?.let {
            "Estimated output speed of the latest completed response: $it tps " +
                "(based on client-observed response time, not live generation speed)."
        },
    ).joinToString("\n")
}

public enum class AgentStatusMetricsFormat { Full, CompactK, PercentAndTps, PercentOnly }

private fun Long.tokens(compact: Boolean): String =
    if (compact && this >= 1_000L) "${this / 1_000L + if (this % 1_000L >= 500L) 1 else 0}k" else "${this}t"
