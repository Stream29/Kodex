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

/** Whether the current runner applies a host auto-compaction threshold to context usage. */
public enum class CompactionThresholdPolicy {
    Applicable,
    Disabled,
    Unknown,
    NotApplicable,
}

public class AgentStatusMetrics(
    usedTokens: Long?,
    effectiveContextWindow: Long?,
    public val latestResponseTpsSample: ResponseTpsSample?,
    compactionThreshold: Long? = null,
    public val compactionThresholdPolicy: CompactionThresholdPolicy = CompactionThresholdPolicy.Unknown,
) {
    /** Raw reported usage, preserving known zero even when [effectiveContextWindow] is unavailable. */
    public val rawUsedTokens: Long? = usedTokens
    public val effectiveContextWindow: Long? = effectiveContextWindow?.takeIf { it > 0L }
    public val compactionThreshold: Long? = compactionThreshold?.takeIf { it > 0L }
    /** Capacity-bar usage view, hiding zero when [effectiveContextWindow] is unavailable. */
    public val usedTokens: Long? = usedTokens?.takeUnless { it == 0L && this.effectiveContextWindow == null }

    /** Positive threshold usable for context-usage projection when [compactionThresholdPolicy] is [CompactionThresholdPolicy.Applicable]. */
    public val activeCompactionThreshold: Long? =
        this.compactionThreshold?.takeIf { compactionThresholdPolicy == CompactionThresholdPolicy.Applicable }

    /** Usage-panel denominator: applicable positive threshold, else positive effective window, else null. */
    public val usageDenominator: Long? = activeCompactionThreshold ?: this.effectiveContextWindow

    override fun equals(other: Any?): Boolean = other is AgentStatusMetrics &&
        rawUsedTokens == other.rawUsedTokens &&
        effectiveContextWindow == other.effectiveContextWindow &&
        compactionThreshold == other.compactionThreshold &&
        compactionThresholdPolicy == other.compactionThresholdPolicy &&
        latestResponseTpsSample == other.latestResponseTpsSample

    override fun hashCode(): Int {
        var result = rawUsedTokens.hashCode()
        result = 31 * result + effectiveContextWindow.hashCode()
        result = 31 * result + compactionThreshold.hashCode()
        result = 31 * result + compactionThresholdPolicy.hashCode()
        result = 31 * result + latestResponseTpsSample.hashCode()
        return result
    }

    public val contextUsagePercentLabel: String? = this.effectiveContextWindow?.let { window ->
        this.usedTokens?.let { "${(it * 100.0 / window).roundToLong()}%" }
    }
    /** Usage-panel percent against [usageDenominator], retaining known zero usage. */
    public val usagePercentLabel: String? = usageDenominator?.let { denominator ->
        rawUsedTokens?.let { "${(it * 100.0 / denominator).roundToLong()}%" }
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
        outputSpeedTooltipText(),
    ).joinToString("\n")

    /** Usage-panel tooltip separating threshold applicability from the capacity-based [tooltipText]. */
    public fun usageTooltipText(): String = listOfNotNull(
        rawUsedTokens?.let { used ->
            val threshold = activeCompactionThreshold
            val window = effectiveContextWindow
            when {
                threshold != null -> {
                    val windowLine = window?.let { "Effective context window: $it tokens." }
                        ?: "Effective context window: unknown."
                    "Current context: $used of $threshold tokens ($usagePercentLabel of the auto-compaction threshold).\n" +
                        windowLine
                }
                window != null ->
                    "Current context: $used of $window tokens ($usagePercentLabel of the effective context window).\n" +
                        compactionThresholdStatusLine()
                else ->
                    "Current context: $used tokens (effective context window unknown; ${compactionThresholdReason()})."
            }
        },
        outputSpeedTooltipText(),
    ).joinToString("\n")

    private fun compactionThresholdStatusLine(): String = when (compactionThresholdPolicy) {
        CompactionThresholdPolicy.Applicable -> "Auto-compaction threshold: unavailable."
        CompactionThresholdPolicy.Disabled -> "Auto-compaction: disabled by provider policy."
        CompactionThresholdPolicy.Unknown -> "Auto-compaction threshold: unknown."
        CompactionThresholdPolicy.NotApplicable -> "Auto-compaction: not applicable."
    }

    private fun compactionThresholdReason(): String = when (compactionThresholdPolicy) {
        CompactionThresholdPolicy.Applicable -> "auto-compaction threshold unavailable"
        CompactionThresholdPolicy.Disabled -> "auto-compaction disabled by provider policy"
        CompactionThresholdPolicy.Unknown -> "auto-compaction threshold unknown"
        CompactionThresholdPolicy.NotApplicable -> "auto-compaction not applicable"
    }

    private fun outputSpeedTooltipText(): String? = outputSpeedLabel?.let { label ->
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
    }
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
