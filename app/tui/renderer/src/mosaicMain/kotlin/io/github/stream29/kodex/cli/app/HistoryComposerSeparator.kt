package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Alignment
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.app.tui.components.TuiButton
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.ellipsizeToTerminalWidth

internal class MosaicHistorySeparatorRenderer(
    private val columns: Int,
    private val latestLabel: String = "↓",
) : AgentHistorySeparatorRenderer {
    @Composable
    override fun Separator(label: String?, showScrollToLatest: Boolean, onScrollToLatest: () -> Unit) {
        val width = columns.coerceAtLeast(1)
        val buttonLabel = latestLabel.takeIf { it.length + 2 <= width } ?: "↓"
        val reservedButtonWidth = if (showScrollToLatest) buttonLabel.length + 2 else 0
        val labelWidth = if (showScrollToLatest) {
            ((width - reservedButtonWidth) / 2).coerceAtLeast(0)
        } else {
            width
        }
        val displayedLabel = label?.ellipsizeToTerminalWidth(labelWidth)
        Box(modifier = Modifier.fillMaxWidth()) {
            Text("-".repeat(width), textStyle = TuiTheme.typography.supporting)
            displayedLabel?.let { value ->
                Text(value, textStyle = TuiTheme.typography.supporting)
            }
            if (showScrollToLatest) {
                Box(
                    modifier = Modifier.matchParentSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    TuiButton(
                        label = buttonLabel,
                        idleTextStyle = TuiTheme.typography.supporting,
                        onClick = onScrollToLatest,
                    )
                }
            }
        }
    }
}

internal const val HistoryComposerSeparatorRows: Int = 1
