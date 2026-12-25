@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.accountusage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import io.github.stream29.kodex.app.accountusage.AccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.snapshotOrNull
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiBadgeTone
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProgressBar
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.openai.accountusage.CodexAccountRateLimit
import io.github.stream29.kodex.openai.accountusage.CodexAccountRateLimitWindow
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageSection
import io.github.stream29.kodex.openai.accountusage.CodexAccountUsageSnapshot
import kotlin.time.Instant

@Composable
public actual fun AccountUsageContent(
    state: AccountUsageState,
    onRefresh: (() -> Unit)?,
    onUseReset: (() -> Unit)?,
) {
    val usage = state.usage
    val snapshot = usage.snapshotOrNull()
    UiColumn {
        UiText("Codex usage", UiTextRole.Title)
        when {
            snapshot != null -> AccountUsageSnapshotContent(snapshot, showResetCredits = onUseReset != null)
            usage is SettingsAccountUsageState.Unavailable ->
                UiText(if (onRefresh == null) "Usage unavailable." else "Sign in to view Codex usage.", UiTextRole.Supporting)
            usage is SettingsAccountUsageState.Loading ->
                UiText("Loading usage…", UiTextRole.Supporting)
            usage is SettingsAccountUsageState.Failed ->
                UiText(usage.message, UiTextRole.Error)
        }
        when (usage) {
            is SettingsAccountUsageState.Loading -> if (snapshot != null) {
                UiText("Refreshing usage…", UiTextRole.Supporting)
            }
            is SettingsAccountUsageState.Failed -> if (snapshot != null) {
                UiText(usage.message, UiTextRole.Error)
            }
            is SettingsAccountUsageState.Redeeming -> UiText("Using a reset…", UiTextRole.Supporting)
            is SettingsAccountUsageState.Available, SettingsAccountUsageState.Unavailable -> Unit
        }
        if (state.actionsVisible && (onRefresh != null || onUseReset != null)) {
            UiActions {
                if (onRefresh != null) UiAction("Refresh", enabled = state.refreshEnabled, onClick = onRefresh)
                if (onUseReset != null) UiAction("Use reset", enabled = state.resetEnabled, onClick = onUseReset)
            }
        }
    }
}

@Composable
private fun AccountUsageSnapshotContent(snapshot: CodexAccountUsageSnapshot, showResetCredits: Boolean) {
    val resetTimes = remember(snapshot) {
        snapshot.rateLimits
            .asSequence()
            .flatMap { sequenceOf(it.primaryWindow, it.secondaryWindow) }
            .filterNotNull()
            .map { it.resetsAt }
            .distinct()
            .sorted()
            .toList()
    }
    val countdownNow = rememberUsageCountdownNow(snapshot, resetTimes)
    if (snapshot.rateLimits.isEmpty()) {
        UiText("Rate limits unavailable")
    } else {
        snapshot.rateLimits.forEach { limit ->
            val windows = listOfNotNull(limit.primaryWindow, limit.secondaryWindow)
            if (windows.isEmpty()) {
                UiText("${limit.name}: unavailable")
            } else {
                windows.forEach { window ->
                    CodexRateLimitWindowRow(
                        limit = limit,
                        window = window,
                        countdownNow = countdownNow,
                    )
                }
            }
        }
    }
    val tokens = snapshot.tokenUsage?.lifetimeTokens
    UiText(tokens?.let { "Lifetime tokens: ${it.groupedDecimal()}" } ?: "Lifetime tokens: unavailable")
    if (showResetCredits) {
        UiText(snapshot.resetCredits.availableCount?.let { "Usage limit resets: ${it.groupedDecimal()} available" }
            ?: "Usage limit resets: unavailable")
        if (snapshot.resetCredits.availableCount?.let { it > 0L } == true &&
            (snapshot.resetCredits.credits == null ||
                CodexAccountUsageSection.ResetCreditDetails in snapshot.unavailableSections)) {
            UiText("Reset details unavailable. Refresh usage to view available reset credits.", UiTextRole.Supporting)
        }
    }
    if (CodexAccountUsageSection.TokenUsage in snapshot.unavailableSections) {
        UiText("Token activity details unavailable.", UiTextRole.Supporting)
    }
}

@Composable
private fun CodexRateLimitWindowRow(
    limit: CodexAccountRateLimit,
    window: CodexAccountRateLimitWindow,
    countdownNow: State<Instant>,
) {
    val reachedSuffix = if (limit.limitReached || !limit.allowed) " (limit reached)" else ""
    val fraction = (window.usedPercent.toFloat() / 100f).coerceIn(0f, 1f)
    val tone = when {
        limit.limitReached || !limit.allowed || window.usedPercent >= 95 -> UiBadgeTone.Error
        window.usedPercent >= 80 -> UiBadgeTone.Warning
        else -> UiBadgeTone.Positive
    }
    UiProgressBar(
        label = "${limit.name} ${window.durationSeconds.limitDurationLabel()} (resets ${window.resetsAt.resetDelayLabel(countdownNow.value)})$reachedSuffix",
        valueText = "${window.usedPercent}% used",
        fraction = fraction,
        tone = tone,
    )
}

private fun Long.limitDurationLabel(): String {
    val seconds = coerceAtLeast(0L)
    return when {
        seconds > 0L && seconds % SecondsPerDay == 0L -> "${seconds / SecondsPerDay}d"
        seconds > 0L && seconds % SecondsPerHour == 0L -> "${seconds / SecondsPerHour}h"
        seconds > 0L && seconds % SecondsPerMinute == 0L -> "${seconds / SecondsPerMinute}m"
        else -> "${seconds}s"
    }
}

internal fun Long.groupedDecimal(): String {
    val raw = toString()
    val sign = raw.takeWhile { it == '-' }
    val digits = raw.removePrefix(sign)
    return sign + digits.reversed().chunked(3).joinToString(",").reversed()
}
