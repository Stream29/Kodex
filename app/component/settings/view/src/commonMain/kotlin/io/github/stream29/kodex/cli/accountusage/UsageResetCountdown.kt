@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.accountusage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal const val SecondsPerMinute: Long = 60L
internal const val SecondsPerHour: Long = 60L * SecondsPerMinute
internal const val SecondsPerDay: Long = 24L * SecondsPerHour
private const val MaxCountdownDelayMillis: Long = 60_000L

internal fun Long.resetDelayLabel(): String {
    val seconds = coerceAtLeast(0L)
    return when {
        seconds == 0L -> "now"
        seconds >= SecondsPerDay -> "in ${seconds / SecondsPerDay}d"
        seconds >= SecondsPerHour -> "in ${seconds / SecondsPerHour}h"
        seconds >= SecondsPerMinute -> "in ${seconds / SecondsPerMinute}m"
        else -> "in ${seconds}s"
    }
}

internal fun Instant.resetDelayLabel(now: Instant): String =
    (this - now).inWholeSeconds.resetDelayLabel()

internal fun nextResetDelayTransitionMillis(resetsAt: Instant, now: Instant): Long? {
    val remaining = resetsAt - now
    if (!remaining.isFinite()) return null
    val seconds = remaining.inWholeSeconds
    if (seconds <= 0L) return null
    val unit = when {
        seconds >= SecondsPerDay -> SecondsPerDay
        seconds >= SecondsPerHour -> SecondsPerHour
        seconds >= SecondsPerMinute -> SecondsPerMinute
        else -> 1L
    }
    val thresholdSeconds = (seconds / unit) * unit
    return (remaining - thresholdSeconds.seconds).inWholeMilliseconds.coerceAtLeast(0L) + 1L
}

internal fun nextResetDelayTransitionMillis(resetTimes: Iterable<Instant>, now: Instant): Long? {
    var earliest: Long? = null
    for (resetsAt in resetTimes) {
        val delayMillis = nextResetDelayTransitionMillis(resetsAt, now) ?: continue
        if (earliest == null || delayMillis < earliest) {
            earliest = delayMillis
        }
    }
    return earliest
}

@Composable
internal fun rememberUsageCountdownNow(
    key: Any,
    resetTimes: List<Instant>,
): State<Instant> {
    val nowState = remember(key, resetTimes) { mutableStateOf(Clock.System.now()) }
    LaunchedEffect(key, resetTimes) {
        if (resetTimes.isEmpty()) return@LaunchedEffect
        while (true) {
            val current = Clock.System.now()
            if (resetTimes.any { it.resetDelayLabel(nowState.value) != it.resetDelayLabel(current) }) {
                nowState.value = current
            }
            val delayMillis = nextResetDelayTransitionMillis(resetTimes, current) ?: break
            delay(delayMillis.coerceAtMost(MaxCountdownDelayMillis))
        }
    }
    return nowState
}
