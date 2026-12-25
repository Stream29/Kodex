package io.github.stream29.kodex.cli.modelcatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.providerssettings.ProviderModelRefreshState
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.frontend.component.widgets.components.formatPopupTimestamp
import io.github.stream29.kodex.openai.ModelCatalogAttemptDiagnostic
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import kotlinx.datetime.TimeZone

@Composable
public actual fun ModelCatalogStatusContent(
    status: ModelCatalogStatus,
    refreshState: ProviderModelRefreshState?,
    gemini: Boolean,
    connected: Boolean,
    activeExtraModelCount: Int,
    onRefresh: () -> Unit,
) {
    val isRefreshing = connected && (refreshState is ProviderModelRefreshState.Refreshing || status.refreshing)
    val zone = TimeZone.currentSystemDefault()

    UiColumn {
        UiText("Model catalog", UiTextRole.Title)
        UiText(status.statusLine(gemini = gemini, connected = connected, isRefreshing = isRefreshing))
        if (connected && activeExtraModelCount > 0) {
            val extraNoun = if (activeExtraModelCount == 1) "model" else "models"
            UiText(
                "User-configured extra models: $activeExtraModelCount active $extraNoun " +
                    "(unverified; excluded from remote catalog count).",
                UiTextRole.Supporting,
            )
        }
        if (gemini) {
            UiText("Refresh checks Google's model list, not permission to run a model.", UiTextRole.Supporting)
        } else if (connected && status.source == ModelCatalogSource.Remote && status.modelCount == 0) {
            UiText("An empty remote list does not imply your account lacks permission to run models.", UiTextRole.Supporting)
        }
        if (connected && (gemini || status.lastSucceededAt != null || status.nextAutoRefreshAt != null)) {
            val last = status.lastSucceededAt?.let { formatPopupTimestamp(it, zone) } ?: "never"
            val next = status.nextAutoRefreshAt?.let { formatPopupTimestamp(it, zone) }
                ?: if (isRefreshing) "in progress" else "not scheduled"
            UiText("Last success: $last; next automatic refresh: $next", UiTextRole.Supporting)
        }
        if (connected) {
            val failedAttempt = status.lastAttempt?.takeUnless { it.succeeded }
            if (failedAttempt != null) {
                val activeCatalog = when (status.source) {
                    ModelCatalogSource.Remote -> if (status.modelCount == 0) {
                        "keeping last successful remote catalog (empty)"
                    } else {
                        "keeping last successful remote catalog"
                    }
                    ModelCatalogSource.BuiltIn -> "no remote catalog loaded"
                }
                UiText(
                    "Last check failed (${failedAttempt.reasonLabel()}) at " +
                        "${formatPopupTimestamp(failedAttempt.attemptedAt, zone)}; $activeCatalog.",
                    UiTextRole.Error,
                )
            }
        }
        if (!isRefreshing) {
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
                enabled = connected && !isRefreshing,
                onClick = onRefresh,
            )
        }
    }
}

private fun ModelCatalogStatus.statusLine(
    gemini: Boolean,
    connected: Boolean,
    isRefreshing: Boolean,
): String {
    if (!connected) {
        return "Remote catalog: Not connected (missing credentials or no active catalog store)"
    }
    val noun = if (gemini) "candidate" else "model"
    return when (source) {
        ModelCatalogSource.Remote -> {
            val countLabel = if (modelCount == 1) "1 $noun" else "$modelCount ${noun}s"
            val suffix = if (isRefreshing) " — refreshing…" else ""
            if (modelCount == 0) {
                "Remote catalog: Loaded (0 ${noun}s — empty remote list)$suffix"
            } else {
                "Remote catalog: Loaded ($countLabel)$suffix"
            }
        }
        ModelCatalogSource.BuiltIn -> when {
            isRefreshing -> "Remote catalog: Refreshing… (0 remote ${noun}s loaded yet)"
            lastAttempt?.succeeded == false -> "Remote catalog: Initial refresh failed (0 remote ${noun}s)"
            else -> "Remote catalog: Not yet fetched (0 remote ${noun}s)"
        }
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
