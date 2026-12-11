package io.github.stream29.kodex.cli.modelcatalog

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import io.github.stream29.kodex.app.modelcatalog.ModelCatalogSettingsState
import io.github.stream29.kodex.app.modelcatalog.ModelCatalogSettingsViewModel
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.openai.ModelCatalogAttemptDiagnostic
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus

@Composable
public actual fun ModelCatalogStatusComponent(viewModel: ModelCatalogSettingsViewModel) {
    val state by viewModel.state.collectAsState()
    ModelCatalogStatusContent(state, viewModel::refresh)
}

@Composable
public actual fun ModelCatalogStatusContent(
    state: ModelCatalogSettingsState,
    onRefresh: () -> Unit,
) {
    if (state.closed) return
    val status = state.status
    val isRefreshing = state.refreshing || status?.refreshing == true

    UiColumn {
        UiText("Model catalog", UiTextRole.Title)
        when {
            status != null -> {
                UiText(status.sourceLine())
                status.lastSucceededAt?.let { syncedAt ->
                    UiText("Last synced: $syncedAt", UiTextRole.Supporting)
                }
                when {
                    isRefreshing -> UiText("Refreshing model list…", UiTextRole.Supporting)
                    state.lastRefreshOutcome == ModelCatalogRefreshOutcome.Cooldown -> {
                        val until = state.retryAfterAt ?: status.nextAutoRefreshAt
                        val detail = if (until != null) {
                            "Refresh cooling down; retry after $until."
                        } else {
                            "Refresh cooling down; try again shortly."
                        }
                        UiText(detail, UiTextRole.Supporting)
                    }
                    state.lastRefreshOutcome == ModelCatalogRefreshOutcome.Unavailable ->
                        UiText("Account authentication is unavailable; using built-in fallback.", UiTextRole.Supporting)
                    state.lastRefreshOutcome == ModelCatalogRefreshOutcome.Superseded ->
                        UiText("Refresh superseded by an account change.", UiTextRole.Supporting)
                    status.lastAttempt != null -> {
                        val attempt = status.lastAttempt!!
                        if (attempt.succeeded) {
                            UiText("Last check: succeeded at ${attempt.attemptedAt}.", UiTextRole.Supporting)
                        } else {
                            val activeCatalog = when (status.source) {
                                ModelCatalogSource.Remote -> "using last successful catalog"
                                ModelCatalogSource.BuiltIn -> "using built-in fallback"
                            }
                            UiText(
                                "Last check failed (${attempt.reasonLabel()}) at ${attempt.attemptedAt}; $activeCatalog.",
                                UiTextRole.Error,
                            )
                        }
                    }
                }
                status.nextAutoRefreshAt?.let { nextAt ->
                    UiText("Next automatic check: $nextAt", UiTextRole.Supporting)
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
