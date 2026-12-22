@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.accountusage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpQuotaBucket
import io.github.stream29.kodex.acp.contract.AcpQuotaRemaining
import io.github.stream29.kodex.acp.contract.canRefresh
import io.github.stream29.kodex.acp.contract.isStaticallyUnsupported
import io.github.stream29.kodex.acp.contract.snapshotOrNull
import io.github.stream29.kodex.acp.contract.toRemainingPercentRounded
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiBadgeTone
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiProgressBar
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import kotlinx.coroutines.delay
import kotlinx.datetime.TimeZone
import kotlin.time.Clock
import kotlin.time.Instant

@Composable
public actual fun AcpAccountUsageContent(
    state: AcpAccountUsageState,
    onRefresh: () -> Unit,
    showHeading: Boolean,
) {
    if (state is AcpAccountUsageState.Unavailable && state.reason == AcpAccountUsageUnavailableReason.UnsupportedClient) return
    val snapshot = state.snapshotOrNull()
    val zone = TimeZone.currentSystemDefault()
    UiColumn {
        if (showHeading) UiText("Account usage", UiTextRole.Title)
        when (state) {
            AcpAccountUsageState.Idle -> UiText("Usage has not been loaded yet.", UiTextRole.Supporting)
            is AcpAccountUsageState.Loading ->
                UiText(if (snapshot == null) "Loading usage…" else "Refreshing usage…", UiTextRole.Supporting)
            is AcpAccountUsageState.Failed -> UiProse(state.message, UiTextRole.Error)
            is AcpAccountUsageState.Available -> Unit
            is AcpAccountUsageState.Unavailable -> {
                UiProse(when (state.reason) {
                    AcpAccountUsageUnavailableReason.UnsupportedClient -> "This ACP client does not report usage."
                    AcpAccountUsageUnavailableReason.UnsupportedProfileArgs ->
                        "Account usage is unavailable when custom agy profile or endpoint flags are configured."
                    AcpAccountUsageUnavailableReason.EnvironmentOffline -> if (snapshot != null) {
                        "Environment is offline. Showing last known usage."
                    } else {
                        "Environment is offline. Connect it to view usage."
                    }
                    AcpAccountUsageUnavailableReason.NotAuthenticated -> "Sign in to agy on this environment to view usage."
                    AcpAccountUsageUnavailableReason.UnsupportedCliVersion ->
                        "Upgrade agy to 1.5.22 or newer on this environment to view usage."
                }, UiTextRole.Supporting)
                state.message?.let { UiProse(it, UiTextRole.Supporting) }
            }
        }
        if (snapshot != null) {
            var now by remember(snapshot) { mutableStateOf(Clock.System.now()) }
            LaunchedEffect(snapshot) {
                val lastReset = snapshot.groups.flatMap { it.buckets }.mapNotNull { it.resetsAt }.maxOrNull()
                if (lastReset != null) {
                    while (now < lastReset) {
                        delay(1_000L)
                        now = Clock.System.now()
                    }
                }
            }
            snapshot.description?.let { UiProse(it, UiTextRole.Supporting) }
            if (snapshot.groups.isEmpty()) UiText("No quota groups reported.", UiTextRole.Supporting)
            snapshot.groups.forEach { group ->
                UiText(group.name, UiTextRole.Title)
                group.description?.let { UiProse(it, UiTextRole.Supporting) }
                group.buckets.forEach { bucket ->
                    AcpQuotaBucketRow(bucket, now)
                }
            }
            UiText("Fetched at ${formatPopupTimestamp(snapshot.fetchedAt, zone)}", UiTextRole.Supporting)
        }
        if (!state.isStaticallyUnsupported()) {
            UiActions { UiAction("Refresh", enabled = state.canRefresh(), onClick = onRefresh) }
        }
    }
}

@Composable
private fun AcpQuotaBucketRow(bucket: AcpQuotaBucket, now: Instant) {
    val resetSuffix = bucket.resetsAt?.let { " (resets ${(it - now).inWholeSeconds.resetDelayLabel()})" }.orEmpty()
    when (val balance = bucket.remaining) {
        AcpQuotaRemaining.Unavailable -> UiProse(bucket.usageLabel(now))
        is AcpQuotaRemaining.Fraction -> {
            val fraction = balance.remainingFraction.coerceIn(0.0, 1.0).toFloat()
            val percent = balance.remainingFraction.toRemainingPercentRounded()
            val exhausted = if (balance.remainingFraction == 0.0) " (exhausted)" else ""
            UiProgressBar(
                label = "${bucket.name}$resetSuffix",
                valueText = "$percent% remaining$exhausted",
                fraction = fraction,
                tone = remainingQuotaTone(fraction),
            )
        }
        is AcpQuotaRemaining.Count -> {
            val fractionValue = balance.remainingFraction
            if (fractionValue == null) {
                UiProse(bucket.usageLabel(now))
            } else {
                val fraction = fractionValue.coerceIn(0.0, 1.0).toFloat()
                val percent = fractionValue.toRemainingPercentRounded()
                UiProgressBar(
                    label = "${bucket.name}$resetSuffix",
                    valueText = "${balance.remainingAmount} remaining ($percent%)",
                    fraction = fraction,
                    tone = remainingQuotaTone(fraction),
                )
            }
        }
    }
}

private fun remainingQuotaTone(remainingFraction: Float): UiBadgeTone = when {
    remainingFraction <= 0.05f -> UiBadgeTone.Error
    remainingFraction <= 0.20f -> UiBadgeTone.Warning
    else -> UiBadgeTone.Positive
}

private fun AcpQuotaBucket.usageLabel(now: Instant): String = buildString {
    append(name).append(": ")
    when (val balance = remaining) {
        AcpQuotaRemaining.Unavailable -> {
            append("Quota info unavailable")
            return@buildString
        }
        is AcpQuotaRemaining.Fraction -> {
            append("${balance.remainingFraction.toRemainingPercentRounded()}% remaining")
            if (balance.remainingFraction == 0.0) append(" (exhausted)")
        }
        is AcpQuotaRemaining.Count -> {
            append("${balance.remainingAmount} remaining")
            balance.remainingFraction?.let { append(" (${it.toRemainingPercentRounded()}%)") }
        }
    }
    resetsAt?.let { append(" (resets ${(it - now).inWholeSeconds.resetDelayLabel()})") }
}
