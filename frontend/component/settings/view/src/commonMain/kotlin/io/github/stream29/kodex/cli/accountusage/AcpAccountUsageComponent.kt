@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.accountusage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpQuotaBucket
import io.github.stream29.kodex.acp.contract.AcpQuotaRemaining
import io.github.stream29.kodex.acp.contract.canRefresh
import io.github.stream29.kodex.acp.contract.isStaticallyUnsupported
import io.github.stream29.kodex.acp.contract.snapshotOrNull
import io.github.stream29.kodex.acp.contract.toRemainingPercentRounded
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiBadgeTone
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProgressBar
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.frontend.component.widgets.components.formatPopupTimestamp
import kotlinx.datetime.TimeZone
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
            val resetTimes = remember(snapshot) {
                snapshot.groups
                    .asSequence()
                    .flatMap { it.buckets.asSequence() }
                    .filter { it.remaining !is AcpQuotaRemaining.Unavailable }
                    .mapNotNull { it.resetsAt }
                    .distinct()
                    .sorted()
                    .toList()
            }
            val countdownNow = rememberUsageCountdownNow(snapshot, resetTimes)
            snapshot.description?.let { UiProse(it, UiTextRole.Supporting) }
            if (snapshot.groups.isEmpty()) UiText("No quota groups reported.", UiTextRole.Supporting)
            snapshot.groups.forEach { group ->
                UiText(group.name, UiTextRole.Title)
                group.description?.let { UiProse(it, UiTextRole.Supporting) }
                group.buckets.forEach { bucket ->
                    AcpQuotaBucketRow(bucket, countdownNow)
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
private fun AcpQuotaBucketRow(bucket: AcpQuotaBucket, countdownNow: State<Instant>) {
    when (val balance = bucket.remaining) {
        AcpQuotaRemaining.Unavailable -> UiProse("${bucket.name}: Quota info unavailable")
        is AcpQuotaRemaining.Fraction -> {
            val resetSuffix = bucket.resetsAt?.let { " (resets ${it.resetDelayLabel(countdownNow.value)})" }.orEmpty()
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
            val resetSuffix = bucket.resetsAt?.let { " (resets ${it.resetDelayLabel(countdownNow.value)})" }.orEmpty()
            val fractionValue = balance.remainingFraction
            if (fractionValue == null) {
                UiProse("${bucket.name}: ${balance.remainingAmount} remaining$resetSuffix")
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
