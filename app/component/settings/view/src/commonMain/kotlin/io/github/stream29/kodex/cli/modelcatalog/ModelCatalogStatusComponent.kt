package io.github.stream29.kodex.cli.modelcatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.providerssettings.ProviderModelRefreshState
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.openai.ModelCatalogAttemptDiagnostic
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import kotlinx.datetime.TimeZone

internal const val GeminiCandidateRisk =
    "Tool calls and conversation continuation are unverified. Requests may fail, incur charges or return unexpected content."

@Composable
public actual fun ModelCatalogStatusContent(
    status: ModelCatalogStatus,
    refreshState: ProviderModelRefreshState?,
    gemini: Boolean,
    onRefresh: () -> Unit,
) {
    val isRefreshing = refreshState is ProviderModelRefreshState.Refreshing || status.refreshing

    UiColumn {
        UiText("Model catalog", UiTextRole.Title)
        UiText(status.sourceLine(gemini))
        val zone = TimeZone.currentSystemDefault()
        if (gemini) {
            UiText("Refresh checks Google's model list, not permission to run a model.", UiTextRole.Supporting)
            UiProse(GeminiCandidateRisk, UiTextRole.Supporting)
            val last = status.lastSucceededAt?.let { formatPopupTimestamp(it, zone) } ?: "never"
            val next = status.nextAutoRefreshAt?.let { formatPopupTimestamp(it, zone) }
                ?: if (status.refreshing) "in progress" else "not scheduled"
            UiText("Last success: $last; next automatic refresh: $next", UiTextRole.Supporting)
        }
        if (!isRefreshing || gemini) {
            val failedAttempt = status.lastAttempt?.takeUnless { it.succeeded }
            if (failedAttempt != null) {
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
            when (refreshState) {
                is ProviderModelRefreshState.Cooldown -> {
                    val until = refreshState.retryAfterAt
                    val detail = if (until != null) {
                        "Refresh cooling down; retry after ${formatPopupTimestamp(until, zone)}."
                    } else {
                        "Refresh cooling down; try again shortly."
                    }
                    UiText(detail, UiTextRole.Supporting)
                }
                ProviderModelRefreshState.Unavailable ->
                    UiText("Catalog refresh is currently unavailable for this provider.", UiTextRole.Supporting)
                ProviderModelRefreshState.Superseded ->
                    UiText("Refresh superseded by a provider credentials or connection update.", UiTextRole.Supporting)
                is ProviderModelRefreshState.Failed -> UiProse(refreshState.message, UiTextRole.Error)
                ProviderModelRefreshState.Refreshing, null -> Unit
            }
        }
        UiActions {
            UiAction(
                label = if (isRefreshing) "Refreshing…" else "Refresh model list",
                enabled = !isRefreshing,
                onClick = onRefresh,
            )
        }
    }
}

private fun ModelCatalogStatus.sourceLine(gemini: Boolean): String {
    val noun = if (gemini) "candidate" else "model"
    val countLabel = if (modelCount == 1) "1 $noun" else "$modelCount ${noun}s"
    return when (source) {
        ModelCatalogSource.Remote -> "Source: Remote ($countLabel)"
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
