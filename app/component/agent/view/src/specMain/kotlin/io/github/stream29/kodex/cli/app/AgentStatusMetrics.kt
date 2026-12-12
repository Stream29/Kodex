package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.openai.ModelInfo
import kotlin.math.roundToLong

/** Projects the current context usage and latest speed sample for all session renderers. */
public expect fun agentPageStatusMetrics(
    usedTokens: Long?,
    runner: AgentRunnerSettings,
    models: List<ModelInfo>,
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
        (it.outputTokens * 1_000_000_000.0 / it.elapsedNanoseconds).roundToLong()
    }
    private val isPromptTurn: Boolean = latestResponseTpsSample?.timingScope == LlmRequestMeta.ResponseTimingScope.PromptTurn
    public val outputSpeedTitle: String
        get() = if (isPromptTurn) "Latest turn output speed" else "Latest output speed"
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
        outputSpeedLabel?.let {
            if (isPromptTurn) {
                "Average output speed of the latest completed turn: $it " +
                    "(reported output tokens divided by the time from sending the prompt request to receiving its reply)."
            } else {
                "Estimated output speed of the latest completed response: $it " +
                    "(based on client-observed response time, not live generation speed)."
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
