package io.github.stream29.kodex.app.tui.renderer.sessioncatalog

import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.CatalogAge
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.CatalogPresentation
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.catalogAge

import androidx.compose.runtime.*
import com.jakewharton.mosaic.text.AnnotatedString
import com.jakewharton.mosaic.text.SpanStyle
import com.jakewharton.mosaic.text.buildAnnotatedString
import com.jakewharton.mosaic.text.withStyle
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.tui.components.RunningIndicatorFrames
import io.github.stream29.kodex.app.tui.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.ceil
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.DurationUnit
import kotlin.time.Instant

@Composable
internal fun CatalogPresentation.sessionBrowserLabel(
    maximumColumns: Int,
    rowKey: Any,
    visibleKeys: State<Set<Any>>,
    runningFrame: String = RunningIndicatorFrames.first(),
    errorColor: Color = Color.Unspecified,
): AnnotatedString {
    val badges = buildList {
        if (summary.pendingReply == PendingReply.User) add("[Awaiting reply]")
        if (summary.hasError == true) add("[Error]")
        if (summary.archived) add("[Archived]")
        if (summary.hasSchedule) add("[Scheduled]")
    }
    val runningPrefix = if (summary.displayRunning == true) runningFrame else ""
    val badgePrefix = if (badges.isEmpty()) "" else badges.joinToString(" ") + " "
    val label = runningPrefix + badgePrefix + title.visiblePathText()
    val offlinePart = if (offline) " (Offline)" else ""
    // Prefer the offline marker over the time, leaving at least three columns for the title.
    val visibleOffline = offlinePart.takeIf { maximumColumns - it.terminalCellWidth() >= 3 }.orEmpty()
    val labelWidth = label.terminalCellWidth()
    val reserved = if (visibleOffline.isEmpty()) minOf(labelWidth, 3) else labelWidth + visibleOffline.terminalCellWidth()
    val visibleTime = summary.visibleUpdatedAt()?.visibleTimeSuffix(rowKey, visibleKeys, maximumColumns - reserved).orEmpty()
    val suffix = visibleOffline + visibleTime
    val titleColumns = maximumColumns - suffix.terminalCellWidth()
    val ellipsized = label.ellipsizeToTerminalWidth(titleColumns)
    return buildAnnotatedString {
        if (errorColor == Color.Unspecified || badges.isEmpty()) {
            append(ellipsized)
        } else {
            val badgeStart = runningPrefix.length.coerceAtMost(ellipsized.length)
            val badgeEnd = minOf(ellipsized.length, runningPrefix.length + badgePrefix.length)
            val errorToken = "[Error]"
            val index = ellipsized.indexOf(errorToken)
            if (index >= badgeStart && index + errorToken.length <= badgeEnd) {
                if (index > 0) append(ellipsized.substring(0, index))
                withStyle(SpanStyle(color = errorColor)) { append(errorToken) }
                if (index + errorToken.length < ellipsized.length) {
                    append(ellipsized.substring(index + errorToken.length))
                }
            } else {
                append(ellipsized)
            }
        }
        if (visibleOffline.isNotEmpty()) withStyle(SpanStyle(textStyle = TextStyle.Dim)) { append(visibleOffline) }
        if (visibleTime.isNotEmpty()) withStyle(SpanStyle(textStyle = TextStyle.Dim)) { append(visibleTime) }
    }
}

private const val NowSuffix = " now"

@Composable
private fun Instant.visibleTimeSuffix(rowKey: Any, visibleKeys: State<Set<Any>>, budget: Int): String {
    if (budget < NowSuffix.length) return ""
    val visible by remember(visibleKeys, rowKey) { derivedStateOf { rowKey in visibleKeys.value } }
    val timestamp = this
    if (!visible) return relativeTimeFrom(Clock.System.now(), budget).first
    val text = remember(rowKey, timestamp, budget) {
        mutableStateOf(timestamp.relativeTimeFrom(Clock.System.now(), budget).first)
    }
    LaunchedEffect(text) {
        while (isActive) {
            val (suffix, next) = timestamp.relativeTimeFrom(Clock.System.now(), budget)
            if (suffix != text.value) text.value = suffix
            val remaining = next - Clock.System.now()
            if (remaining.isPositive()) {
                delay(ceil(remaining.coerceAtMost(1.minutes).toDouble(DurationUnit.MILLISECONDS)).toLong())
            }
        }
    }
    return text.value
}

private fun Instant.relativeTimeFrom(now: Instant, budget: Int): Pair<String, Instant> {
    val (suffix, interval) = when (val age = catalogAge(this, now)) {
        CatalogAge.Now -> NowSuffix to 1.minutes
        is CatalogAge.Minutes -> " ${age.count}m ago" to (age.count + 1).minutes
        is CatalogAge.Hours -> " ${age.count}h ago" to (age.count + 1).hours
        is CatalogAge.Days -> " ${age.count}d ago" to (age.count + 1).days
    }
    return suffix.takeIf { it.terminalCellWidth() <= budget }.orEmpty() to (this + interval)
}
