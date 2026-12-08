package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.ui.*
import io.github.stream29.kodex.app.application.contract.FrontendToast
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.cli.components.wrapToTerminalWidth

@Composable
public actual fun BoxScope.MosaicFrontendToasts(
    toasts: List<FrontendToast>, columns: Int, rows: Int, dismiss: (Long) -> Unit,
) {
    if (toasts.isEmpty() || columns < 4 || rows < 2) return
    val width = if (columns < 32) columns else (columns * 2 / 3).coerceIn(24, 68)
    val rowBudget = (rows / 3).coerceAtLeast(2)
    val cards = toasts.sortedByDescending { it.persistent }.take((rowBudget / 3).coerceAtLeast(1))
    val messageRows = (rowBudget / cards.size - 1).coerceIn(1, 4)
    val colors = TuiTheme.colorScheme
    Column(Modifier.align(Alignment.TopEnd).width(width)) {
        for (toast in cards) key(toast.id) {
            val accent = when (toast.severity) {
                FrontendToastSeverity.Info -> colors.primary
                FrontendToastSeverity.Warning -> colors.onSurfaceVariant
                FrontendToastSeverity.Error -> colors.error
            }
            Row(Modifier.fillMaxWidth().background(colors.surfaceContainerHighest)) {
                Text(toast.severity.name.ellipsizeToTerminalWidth(width - 3), Modifier.weight(1f), color = accent)
                Text("[x]", Modifier.onPointerEvent { event ->
                    if (event.type != MouseEvent.Type.Press || event.button != MouseEvent.Button.Left) {
                        return@onPointerEvent false
                    }
                    dismiss(toast.id)
                    true
                }, color = colors.onSurface)
            }
            val lines = toast.message.lineSequence().flatMap { it.wrapToTerminalWidth(width).asSequence() }
                .take(messageRows + 1).toList()
            lines.take(messageRows).forEachIndexed { index, line ->
                val text = if (index == messageRows - 1 && lines.size > messageRows) {
                    line.ellipsizeToTerminalWidth(width - 1) + "…"
                } else line
                Text(text, Modifier.fillMaxWidth().background(colors.surfaceContainerHigh), color = colors.onSurface)
            }
        }
    }
}
