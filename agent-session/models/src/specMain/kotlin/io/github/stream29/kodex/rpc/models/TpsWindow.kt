package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.Serializable

public const val TPS_WINDOW_SIZE: Int = 20

@Serializable
public enum class TpsEstimateMode { WindowDecode, WindowEndToEnd }

public data class TpsObservation(public val outputTokens: Long, public val totalElapsedNs: Long) {
    init {
        require(outputTokens >= 0 && totalElapsedNs > 0)
    }
}

/** The effective rate is absent only for the empty window. A negative fitted intercept is omitted. */
public data class TpsEstimate(
    public val windowSampleCount: Int,
    public val effectiveE2eTps: Long?,
    public val decodeTps: Long? = null,
    public val fixedOverheadNs: Long? = null,
) {
    public val estimateMode: TpsEstimateMode
        get() = if (decodeTps == null) TpsEstimateMode.WindowEndToEnd else TpsEstimateMode.WindowDecode
}

/**
 * Estimate a common decode rate from total duration versus output size within one provider/model.
 * The effective rate includes every duration, even for zero output; only positive outputs enter the fit.
 * @throws IllegalArgumentException if [samples] exceeds [TPS_WINDOW_SIZE].
 */
public expect fun estimateTpsWindow(samples: List<TpsObservation>): TpsEstimate
