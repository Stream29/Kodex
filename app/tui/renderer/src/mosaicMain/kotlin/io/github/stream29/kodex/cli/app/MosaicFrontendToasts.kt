package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Alignment
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToast
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.tui.components.TuiButton
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.appendWrappedTerminalLine
import io.github.stream29.kodex.app.tui.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.app.tui.renderer.components.terminalDiagnosticText
import io.github.stream29.kodex.utils.terminaltext.takeFirstFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth

@Composable
public actual fun BoxScope.MosaicFrontendToasts(
    toasts: List<FrontendToast>, columns: Int, rows: Int, dismiss: (Long) -> Unit,
) {
    if (toasts.isEmpty() || columns < 4 || rows < 2) return
    val width = if (columns < 32) columns else (columns - 4).coerceIn(24, 96)
    val rowBudget = (rows * 2 / 3).coerceAtLeast(2).coerceAtMost(rows)
    val cards = toasts.sortedByDescending { it.persistent }.take(minOf(toasts.size, rowBudget))
    val maxContinuations = rowBudget - cards.size
    val prepared = cards.map { prepareToastCard(it, width, maxContinuations) }
    val allocatedRows = distributeToastRows(prepared.map { it.totalLines }, rowBudget)
    val colors = TuiTheme.colorScheme
    Column(Modifier.align(Alignment.TopEnd).width(width)) {
        prepared.forEachIndexed { cardIndex, card ->
            val toast = card.toast
            val budget = allocatedRows[cardIndex].coerceAtLeast(1)
            key(toast.id) {
                val accent = when (toast.severity) {
                    FrontendToastSeverity.Info -> colors.primary
                    FrontendToastSeverity.Warning -> colors.onSurfaceVariant
                    FrontendToastSeverity.Error -> colors.error
                }
                val continuationBudget = (budget - 1).coerceAtLeast(0)
                val overflowed = card.continuationLines.size > continuationBudget || card.hasMore
                val headerText = if (continuationBudget == 0 && overflowed) {
                    truncateToastLine(card.firstRowText, card.firstLineBudget)
                } else {
                    card.firstRowText
                }
                Row(Modifier.fillMaxWidth().background(colors.surfaceContainerHighest)) {
                    if (card.prefix.isNotEmpty()) {
                        Text(card.prefix, color = accent, textStyle = TextStyle.Bold)
                    }
                    Text(headerText, Modifier.weight(1f), color = colors.onSurface)
                    TuiButton(
                        label = "x",
                        color = colors.onSurface,
                        idleTextStyle = TuiTheme.typography.label,
                        autoFocus = false,
                        onClick = { dismiss(toast.id) },
                    )
                }
                for (index in 0 until continuationBudget) {
                    val line = card.continuationLines[index]
                    val rendered = if (overflowed && index == continuationBudget - 1) {
                        truncateToastLine(line, width)
                    } else {
                        line
                    }
                    Text(
                        rendered,
                        Modifier.fillMaxWidth().background(colors.surfaceContainerHigh),
                        color = colors.onSurface,
                    )
                }
            }
        }
    }
}

private data class PreparedToastCard(
    val toast: FrontendToast,
    val prefix: String,
    val firstLineBudget: Int,
    val firstRowText: String,
    val continuationLines: List<String>,
    val hasMore: Boolean,
) {
    val totalLines: Int get() = 1 + continuationLines.size
}

private fun prepareToastCard(toast: FrontendToast, width: Int, maxContinuations: Int): PreparedToastCard {
    val rawPrefix = "${toast.severity.name}: "
    val dismissWidth = ToastDismissButtonWidth
    val prefixWidth = rawPrefix.terminalCellWidth()
    val firstLineBudget = (width - prefixWidth - dismissWidth - 1).coerceAtLeast(0)
    val compact = firstLineBudget == 0
    val prefix = if (compact) {
        toast.severity.name.ellipsizeToTerminalWidth((width - dismissWidth).coerceAtLeast(0))
    } else rawPrefix
    val lines = toast.message.lineSequence().iterator()
    val rawFirstLine = if (compact) "" else lines.next()
    val firstLine = rawFirstLine.terminalDiagnosticText()
    val firstRowText = firstLine.takeFirstFittingTerminalWidth(firstLineBudget)
    val hasRemainder = firstRowText.length < firstLine.length
    val continuationLines = mutableListOf<String>()
    val hasMore = if (maxContinuations == 0) {
        compact || hasRemainder || rawFirstLine.length < toast.message.length
    } else {
        var unfinished = hasRemainder && firstLine.substring(firstRowText.length)
            .appendWrappedTerminalLine(width, continuationLines, maxContinuations)
        while (!unfinished && continuationLines.size < maxContinuations && lines.hasNext()) {
            unfinished = lines.next().terminalDiagnosticText()
                .appendWrappedTerminalLine(width, continuationLines, maxContinuations)
        }
        unfinished || lines.hasNext()
    }
    return PreparedToastCard(
        toast = toast,
        prefix = prefix,
        firstLineBudget = firstLineBudget,
        firstRowText = firstRowText,
        continuationLines = continuationLines,
        hasMore = hasMore,
    )
}

private fun distributeToastRows(needed: List<Int>, rowBudget: Int): IntArray {
    val allocated = IntArray(needed.size) { 1 }
    var remaining = (rowBudget - allocated.size).coerceAtLeast(0)
    while (remaining > 0) {
        var progressed = false
        for (index in needed.indices) {
            if (remaining == 0) break
            if (allocated[index] < needed[index]) {
                allocated[index]++
                remaining--
                progressed = true
            }
        }
        if (!progressed) break
    }
    return allocated
}

private fun truncateToastLine(line: String, width: Int): String = when {
    width <= 0 -> ""
    width == 1 -> line.takeFirstFittingTerminalWidth(1)
    else -> line.takeFirstFittingTerminalWidth(width - 1) + "…"
}

private const val ToastDismissButtonWidth: Int = 3
