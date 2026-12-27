package io.github.stream29.kodex.rpc.models

import kotlin.math.abs
import kotlin.math.roundToLong

private const val MIN_FIT_SAMPLES = 6
private const val MIN_OUTPUT_SPAN = 300L
private const val MIN_PAIR_DELTA_TOKENS = 50L
private const val MIN_KENDALL_TAU = 0.4
private const val NS_PER_SECOND = 1_000_000_000.0

public actual fun estimateTpsWindow(samples: List<TpsObservation>): TpsEstimate {
    require(samples.size <= TPS_WINDOW_SIZE)
    val totalNs = samples.sumOf { it.totalElapsedNs.toDouble() }
    if (totalNs == 0.0) return TpsEstimate(windowSampleCount = 0, effectiveE2eTps = null)
    val fallback = TpsEstimate(
        windowSampleCount = samples.size,
        effectiveE2eTps = (samples.sumOf { it.outputTokens.toDouble() } * NS_PER_SECOND / totalNs).roundToLong(),
    )
    val fit = samples.filter { it.outputTokens > 0 }
    if (fit.size < MIN_FIT_SAMPLES || fit.maxOf { it.outputTokens } - fit.minOf { it.outputTokens } < MIN_OUTPUT_SPAN) {
        return fallback
    }

    // Subtract before conversion to preserve small differences even near Long.MAX_VALUE.
    val slopes = mutableListOf<Double>()
    var concordant = 0
    var discordant = 0
    for ((i, a) in fit.withIndex()) {
        for (j in 0 until i) {
            val b = fit[j]
            val dx = a.outputTokens - b.outputTokens
            val dy = a.totalElapsedNs - b.totalElapsedNs
            if (dx != 0L && dy != 0L) {
                if ((dx > 0) == (dy > 0)) concordant++ else discordant++
            }
            if (abs(dx) >= MIN_PAIR_DELTA_TOKENS) slopes.add(dy.toDouble() / dx)
        }
    }
    val pairs = concordant + discordant
    if (slopes.isEmpty() || pairs == 0 || (concordant - discordant).toDouble() / pairs < MIN_KENDALL_TAU) {
        return fallback
    }
    val nsPerToken = slopes.median()
    if (!nsPerToken.isFinite() || nsPerToken <= 0.0) return fallback
    val decode = NS_PER_SECOND / nsPerToken
    if (!decode.isFinite()) return fallback
    val intercept = fit.map { it.totalElapsedNs - nsPerToken * it.outputTokens }.median()
    return fallback.copy(
        decodeTps = decode.roundToLong(),
        fixedOverheadNs = intercept.roundToLong().takeIf { it >= 0 },
    )
}

private fun List<Double>.median(): Double {
    val values = sorted()
    return (values[(size - 1) / 2] + values[size / 2]) / 2
}
