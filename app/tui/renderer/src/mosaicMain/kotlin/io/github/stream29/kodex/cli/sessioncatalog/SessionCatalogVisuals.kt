package io.github.stream29.kodex.cli.sessioncatalog

import com.jakewharton.mosaic.text.AnnotatedString
import com.jakewharton.mosaic.text.SpanStyle
import com.jakewharton.mosaic.text.buildAnnotatedString
import com.jakewharton.mosaic.text.withStyle
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.cli.components.RunningIndicatorFrames
import io.github.stream29.kodex.cli.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlin.time.Clock
import kotlin.time.Instant

internal fun SessionCatalogEntry.sessionBrowserLabel(
    maximumColumns: Int,
    now: Instant = Clock.System.now(),
    runningFrame: String = RunningIndicatorFrames.first(),
    showEnvironmentTag: Boolean = false,
): AnnotatedString {
    val label = name ?: "Session $rootAgentId"
    val title = if (running) runningFrame + label else label
    val envPart = environmentId?.takeIf { showEnvironmentTag && it.isNotBlank() }?.let { " [$it]" }.orEmpty()
    val timePart = updatedAt?.relativeTimeFrom(now)?.let { " $it" }.orEmpty()
    val suffix = envPart + timePart
    if (suffix.isEmpty()) {
        return buildAnnotatedString { append(title.ellipsizeToTerminalWidth(maximumColumns)) }
    }
    val titleColumns = maximumColumns - suffix.terminalCellWidth()
    val displayedTitle = if (titleColumns > 0) {
        title.ellipsizeToTerminalWidth(titleColumns)
    } else {
        (title + suffix).ellipsizeToTerminalWidth(maximumColumns)
    }
    return buildAnnotatedString {
        append(displayedTitle)
        if (titleColumns > 0) withStyle(SpanStyle(textStyle = TextStyle.Dim)) { append(suffix) }
    }
}

private fun Instant.relativeTimeFrom(now: Instant): String {
    val seconds = (now - this).inWholeSeconds.coerceAtLeast(0L)
    return when {
        seconds < 60L -> "now"
        seconds < 60L * 60L -> "${seconds / 60L}m ago"
        seconds < 24L * 60L * 60L -> "${seconds / (60L * 60L)}h ago"
        else -> "${seconds / (24L * 60L * 60L)}d ago"
    }
}
