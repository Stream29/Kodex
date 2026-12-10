package io.github.stream29.kodex.cli.sessioncatalog

import com.jakewharton.mosaic.text.AnnotatedString
import com.jakewharton.mosaic.text.SpanStyle
import com.jakewharton.mosaic.text.buildAnnotatedString
import com.jakewharton.mosaic.text.withStyle
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.cli.components.RunningIndicatorFrames
import io.github.stream29.kodex.cli.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlin.time.Clock
import kotlin.time.Instant

internal fun SessionCatalogRow.sessionBrowserLabel(
    maximumColumns: Int,
    now: Instant = Clock.System.now(),
    runningFrame: String = RunningIndicatorFrames.first(),
    showEnvironmentTag: Boolean = false,
    selected: Boolean = false,
): AnnotatedString {
    val label = title
    val title = if (running) runningFrame + label.visiblePathText() else label.visiblePathText()
    val acpPart = if (runnerKind == SessionRunnerKind.Acp) " [ACP]" else ""
    val envPart = environmentId.takeIf { showEnvironmentTag && it.isNotBlank() }?.let { " [$it]" }.orEmpty()
    val timePart = visibleUpdatedAt?.relativeTimeFrom(now)?.let { " $it" }.orEmpty()
    val offlinePart = if (offline) " (Offline)" else ""
    val metadata = acpPart + envPart + timePart
    // Reserve room for the offline marker before optional metadata, never at the expense of the title.
    val visibleOffline = offlinePart.takeIf { maximumColumns - it.terminalCellWidth() >= 3 }.orEmpty()
    val visibleMetadata = metadata.takeIf {
        maximumColumns >= title.terminalCellWidth() + visibleOffline.terminalCellWidth() + it.terminalCellWidth() ||
            (visibleOffline.isEmpty() && maximumColumns - it.terminalCellWidth() >= 3)
    }.orEmpty()
    val suffix = visibleOffline + visibleMetadata
    val titleColumns = maximumColumns - suffix.terminalCellWidth()
    return buildAnnotatedString {
        append(title.ellipsizeToTerminalWidth(titleColumns))
        if (visibleOffline.isNotEmpty()) withStyle(SpanStyle(textStyle = TextStyle.Dim)) { append(visibleOffline) }
        if (visibleMetadata.isNotEmpty()) {
            if (selected && acpPart.isNotEmpty()) {
                append(" ")
                withStyle(SpanStyle(textStyle = TextStyle.Invert + TextStyle.Bold)) { append(acpPart.trimStart()) }
            } else {
                withStyle(SpanStyle(textStyle = TextStyle.Dim)) { append(acpPart) }
            }
            withStyle(SpanStyle(textStyle = TextStyle.Dim)) { append(envPart + timePart) }
        }
    }
}

internal fun Instant.relativeTimeFrom(now: Instant): String {
    val seconds = (now - this).inWholeSeconds.coerceAtLeast(0L)
    return when {
        seconds < 60L -> "now"
        seconds < 60L * 60L -> "${seconds / 60L}m ago"
        seconds < 24L * 60L * 60L -> "${seconds / (60L * 60L)}h ago"
        else -> "${seconds / (24L * 60L * 60L)}d ago"
    }
}
