package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.frontend.component.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.rpc.models.TpsEstimateMode
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.nanoseconds

/** Projects the current context usage and latest speed sample for all session renderers. */
public expect fun agentPageStatusMetrics(
    usedTokens: Long?,
    runner: AgentRunnerSettings,
    sample: ResponseTpsSample?,
    llmRequestMeta: LlmRequestMeta? = null,
    providerCatalog: List<ProviderCatalogEntry> = emptyList(),
): AgentStatusMetrics?

public class AgentStatusMetrics(
    usedTokens: Long?,
    effectiveContextWindow: Long?,
    public val latestResponseTpsSample: ResponseTpsSample?,
) {
    public val effectiveContextWindow: Long? = effectiveContextWindow?.takeIf { it > 0L }
    public val usedTokens: Long? = usedTokens?.takeUnless { it == 0L && this.effectiveContextWindow == null }

    override fun equals(other: Any?): Boolean = other is AgentStatusMetrics &&
        usedTokens == other.usedTokens && effectiveContextWindow == other.effectiveContextWindow &&
        latestResponseTpsSample == other.latestResponseTpsSample

    override fun hashCode(): Int =
        31 * (31 * usedTokens.hashCode() + effectiveContextWindow.hashCode()) + latestResponseTpsSample.hashCode()

    public val contextUsagePercentLabel: String? = this.effectiveContextWindow?.let { window ->
        usedTokens?.let { "${(it * 100.0 / window).roundToLong()}%" }
    }
    private val tps: Long? = latestResponseTpsSample?.let {
        when (it.estimateMode) {
            TpsEstimateMode.WindowDecode -> it.decodeTps
            TpsEstimateMode.WindowEndToEnd -> it.effectiveE2eTps
            null -> (it.outputTokens * 1_000_000_000.0 / it.elapsedNanoseconds).roundToLong()
        }
    }
    private val isPromptTurn: Boolean = latestResponseTpsSample?.timingScope == LlmRequestMeta.ResponseTimingScope.PromptTurn
    public val outputSpeedTitle: String
        get() = when (latestResponseTpsSample?.estimateMode) {
            TpsEstimateMode.WindowDecode -> "Estimated decode speed"
            TpsEstimateMode.WindowEndToEnd -> "Effective end-to-end speed"
            null -> if (isPromptTurn) "Latest turn output speed" else "Latest output speed"
        }
    public val outputSpeedLabel: String?
        get() = tps?.let { "$it tps" }

    public fun fullLabel(): String = label(AgentStatusMetricsFormat.Full)

    public fun label(format: AgentStatusMetricsFormat): String {
        val compact = format != AgentStatusMetricsFormat.Full
        val usage = when (format) {
            AgentStatusMetricsFormat.Full, AgentStatusMetricsFormat.CompactK -> usedTokens?.let { used ->
                effectiveContextWindow?.let { window ->
                    "${used.tokens(compact)}/${window.tokens(compact)}($contextUsagePercentLabel)"
                } ?: used.tokens(compact)
            }
            AgentStatusMetricsFormat.PercentAndTps, AgentStatusMetricsFormat.PercentOnly ->
                contextUsagePercentLabel ?: usedTokens?.tokens(compact)
        }
        return listOfNotNull(
            usage,
            tps?.takeIf { format != AgentStatusMetricsFormat.PercentOnly }?.let { "${it}tps" },
        ).joinToString(" ")
    }

    public fun tooltipText(): String = listOfNotNull(
        usedTokens?.let { used ->
            effectiveContextWindow?.let {
                "Current context: $used of $it tokens ($contextUsagePercentLabel of the effective context window)."
            } ?: "Current context: $used tokens (context window size unknown)."
        },
        outputSpeedLabel?.let { label ->
            val sample = latestResponseTpsSample
            when (sample?.estimateMode) {
                TpsEstimateMode.WindowDecode -> buildString {
                    append("Estimated decode speed: $label")
                    sample.fixedOverheadNs?.let { append("\nFixed overhead (T₀): ${it.nanoseconds}") }
                    append("\nEffective end-to-end speed: ${sample.effectiveE2eTps} tps (n=${sample.windowSampleCount}).")
                }
                TpsEstimateMode.WindowEndToEnd ->
                    "Effective end-to-end speed: $label (n=${sample.windowSampleCount}).\n" +
                        "Too few distinct samples or too much latency variation to isolate fixed overhead."
                null -> if (isPromptTurn) {
                    "Average output speed of the latest completed turn: $label " +
                        "(reported output tokens divided by the time from sending the prompt request to receiving its reply)."
                } else {
                    "Estimated output speed of the latest completed response: $label " +
                        "(based on client-observed response time, not live generation speed)."
                }
            }
        },
    ).joinToString("\n")
}

public enum class AgentStatusMetricsFormat { Full, CompactK, PercentAndTps, PercentOnly }

private fun Long.tokens(compact: Boolean): String =
    if (compact || this >= 999_500L) formatCompactTokenCount(this) else "${this}t"

public fun formatCompactTokenCount(tokens: Long): String {
    if (tokens < 1_000L) return "${tokens}t"
    if (tokens < 999_500L) return "${(tokens + 500L) / 1_000L}k"
    val hundredths = tokens / 10_000 + if (tokens % 10_000 >= 5_000) 1 else 0
    val decimal = (hundredths % 100).toString().padStart(2, '0').trimEnd('0')
    val whole = hundredths / 100
    return if (decimal.isEmpty()) "${whole}M" else "$whole.${decimal}M"
}
