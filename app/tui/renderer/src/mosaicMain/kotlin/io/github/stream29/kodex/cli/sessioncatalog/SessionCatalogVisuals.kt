package io.github.stream29.kodex.cli.sessioncatalog

import com.jakewharton.mosaic.text.AnnotatedString
import com.jakewharton.mosaic.text.SpanStyle
import com.jakewharton.mosaic.text.buildAnnotatedString
import com.jakewharton.mosaic.text.withStyle
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.cli.components.RunningIndicatorFrames
import io.github.stream29.kodex.cli.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlin.time.Clock
import kotlin.time.Instant

internal fun CatalogPresentation.sessionBrowserLabel(
    maximumColumns: Int,
    now: Instant = Clock.System.now(),
    runningFrame: String = RunningIndicatorFrames.first(),
    showEnvironmentTag: Boolean = false,
    errorColor: Color = Color.Unspecified,
): AnnotatedString {
    val badges = buildList {
        if (summary.hasPendingAsk == true) add("[Awaiting reply]")
        if (summary.awaitingEvent == true) add("[Awaiting event]")
        if (summary.hasError == true) add("[Error]")
        completionLabel?.let { add("[$it]") }
        if (summary.archived) add("[Archived]")
        if (summary.hasSchedule) add("[Scheduled]")
    }
    val runningPrefix = if (summary.running == true) runningFrame else ""
    val badgePrefix = if (badges.isEmpty()) "" else badges.joinToString(" ") + " "
    val label = runningPrefix + badgePrefix + title.visiblePathText()
    val envPart = if (showEnvironmentTag) " [${row.environmentLabel ?: "Unknown"}]" else ""
    val timePart = summary.visibleUpdatedAt()?.relativeTimeFrom(now)?.let { " $it" }.orEmpty()
    val offlinePart = if (offline) " (Offline)" else ""
    val metadata = envPart + timePart
    // Reserve room for the offline marker before optional metadata, never at the expense of the title.
    val visibleOffline = offlinePart.takeIf { maximumColumns - it.terminalCellWidth() >= 3 }.orEmpty()
    val visibleMetadata = metadata.takeIf {
        maximumColumns >= label.terminalCellWidth() + visibleOffline.terminalCellWidth() + it.terminalCellWidth() ||
            (visibleOffline.isEmpty() && maximumColumns - it.terminalCellWidth() >= 3)
    }.orEmpty()
    val suffix = visibleOffline + visibleMetadata
    val titleColumns = maximumColumns - suffix.terminalCellWidth()
    val ellipsized = label.ellipsizeToTerminalWidth(titleColumns)
    return buildAnnotatedString {
        if (errorColor == Color.Unspecified || badges.isEmpty()) {
            append(ellipsized)
        } else {
            val badgeEnd = minOf(ellipsized.length, runningPrefix.length + badgePrefix.length)
            var cursor = 0
            for (token in listOf("[Error]", "[Failed]")) {
                val index = ellipsized.indexOf(token, startIndex = cursor)
                if (index >= 0 && index + token.length <= badgeEnd) {
                    if (index > cursor) append(ellipsized.substring(cursor, index))
                    withStyle(SpanStyle(color = errorColor)) { append(token) }
                    cursor = index + token.length
                }
            }
            if (cursor < ellipsized.length) append(ellipsized.substring(cursor))
        }
        if (visibleOffline.isNotEmpty()) withStyle(SpanStyle(textStyle = TextStyle.Dim)) { append(visibleOffline) }
        if (visibleMetadata.isNotEmpty()) {
            withStyle(SpanStyle(textStyle = TextStyle.Dim)) { append(visibleMetadata) }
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
