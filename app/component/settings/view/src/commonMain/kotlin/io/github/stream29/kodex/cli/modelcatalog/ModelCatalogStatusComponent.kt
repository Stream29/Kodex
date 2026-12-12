package io.github.stream29.kodex.cli.modelcatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.modelcatalog.ModelCatalogSettingsState
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.openai.ModelCatalogAttemptDiagnostic
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import kotlinx.datetime.TimeZone

@Composable
public actual fun ModelCatalogStatusContent(
    state: ModelCatalogSettingsState,
    onRefresh: () -> Unit,
) {
    if (state.closed) return
    val status = state.status
    val isRefreshing = state.refreshing || status?.refreshing == true
    val zone = TimeZone.currentSystemDefault()

    UiColumn {
        UiText("Model catalog", UiTextRole.Title)
        when {
            status != null -> {
                UiText(status.sourceLine())
                val failedAttempt = status.lastAttempt?.takeUnless { it.succeeded }
                when {
                    isRefreshing -> Unit
                    state.lastRefreshOutcome == ModelCatalogRefreshOutcome.Cooldown -> {
                        val until = state.retryAfterAt ?: status.nextAutoRefreshAt
                        val detail = if (until != null) {
                            "Refresh cooling down; retry after ${formatPopupTimestamp(until, zone)}."
                        } else {
                            "Refresh cooling down; try again shortly."
                        }
                        UiText(detail, UiTextRole.Supporting)
                    }
                    state.lastRefreshOutcome == ModelCatalogRefreshOutcome.Unavailable ->
                        UiText("Account authentication is unavailable; using built-in fallback.", UiTextRole.Supporting)
                    state.lastRefreshOutcome == ModelCatalogRefreshOutcome.Superseded ->
                        UiText("Refresh superseded by an account change.", UiTextRole.Supporting)
                    failedAttempt != null -> {
                        val activeCatalog = when (status.source) {
                            ModelCatalogSource.Remote -> "using last successful catalog"
                            ModelCatalogSource.BuiltIn -> "using built-in fallback"
                        }
                        UiText(
                            "Last check failed (${failedAttempt.reasonLabel()}) at " +
                                "${formatPopupTimestamp(failedAttempt.attemptedAt, zone)}; $activeCatalog.",
                            UiTextRole.Error,
                        )
                    }
                }
            }
            state.loadingStatus -> UiText("Loading model catalog status…", UiTextRole.Supporting)
            state.statusLoadDiagnostic != null -> Unit
            state.statusLoadFailed -> UiText("Could not load model catalog status.", UiTextRole.Error)
            else -> UiText("Model catalog status not loaded yet.", UiTextRole.Supporting)
        }
        state.statusLoadDiagnostic?.let {
            UiProse("Could not load model catalog status: $it", UiTextRole.Error)
        }
        UiActions {
            UiAction(
                label = if (isRefreshing) "Refreshing…" else "Refresh model list",
                enabled = state.refreshEnabled,
                onClick = onRefresh,
            )
        }
    }
}

private fun ModelCatalogStatus.sourceLine(): String {
    val countLabel = if (modelCount == 1) "1 model" else "$modelCount models"
    return when (source) {
        ModelCatalogSource.Remote -> "Source: Current account remote ($countLabel)"
        ModelCatalogSource.BuiltIn -> "Source: Built-in fallback ($countLabel)"
    }
}

private fun ModelCatalogAttemptDiagnostic.reasonLabel(): String = when (failureReason) {
    ModelCatalogFailureReason.AuthUnavailable -> "authentication unavailable"
    ModelCatalogFailureReason.HttpStatus -> httpStatus?.let { "HTTP $it" } ?: "HTTP error"
    ModelCatalogFailureReason.ConnectionFailed -> "connection failed"
    ModelCatalogFailureReason.Timeout -> "timed out"
    ModelCatalogFailureReason.DecodeFailed -> "decode failed"
    null -> "unknown error"
}
