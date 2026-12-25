package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.*
import com.jakewharton.mosaic.ui.unit.Constraints
import com.jakewharton.mosaic.ui.unit.IntOffset
import com.jakewharton.mosaic.ui.unit.constrainHeight
import com.jakewharton.mosaic.ui.unit.constrainWidth
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuPlacement
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import io.github.stream29.kodex.cli.sessiontabbar.MosaicSessionTabMenuPlacement

internal class MosaicHistoryMenuPlacement(val anchor: TuiPopupAnchor, val point: IntOffset?) : ApplicationHistoryMenuPlacement

internal class MosaicApplicationMenuRenderer(private val scope: BoxScope) : ApplicationMenuRenderer {
    override fun isTabPlaced(placement: SessionTabMenuPlacement): Boolean =
        (placement as MosaicSessionTabMenuPlacement).anchor.isPlaced
    override fun isHistoryPlaced(placement: ApplicationHistoryMenuPlacement): Boolean =
        (placement as MosaicHistoryMenuPlacement).anchor.isPlaced

    @Composable
    override fun Tab(placement: SessionTabMenuPlacement, entries: List<ApplicationMenuEntry>, onDismiss: () -> Unit) {
        val origin = placement as MosaicSessionTabMenuPlacement
        Menu(origin.anchor, origin.clickPosition, entries, onDismiss)
    }
    @Composable
    override fun History(placement: ApplicationHistoryMenuPlacement, entries: List<ApplicationMenuEntry>, onDismiss: () -> Unit) {
        val origin = placement as MosaicHistoryMenuPlacement
        Menu(origin.anchor, origin.point, entries, onDismiss)
    }
    @Composable
    private fun Menu(anchor: TuiPopupAnchor, point: IntOffset?, entries: List<ApplicationMenuEntry>, onDismiss: () -> Unit) {
        with(scope) {
            TuiContextMenu(
                expanded = true, anchor = anchor, clickPosition = point, onDismissRequest = onDismiss,
                backgroundColor = TuiTheme.colorScheme.surfaceContainer,
            ) { appendApplicationEntries(entries) }
        }
    }
    @Composable
    override fun RevertConfirmation(
        title: String, paragraphs: List<String>, cancelLabel: String, confirmLabel: String,
        onCancel: () -> Unit, onConfirm: (resume: Boolean) -> Unit,
    ) {
        with(scope) {
            TuiDialog(
                onDismissRequest = onCancel,
                modifier = Modifier.width(56).background(SettingsDialogHomeBackground).padding(horizontal = 1),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    WrappedDialogText(title, textStyle = TuiTheme.typography.title)
                    paragraphs.forEach { WrappedDialogText(it, textStyle = TuiTheme.typography.supporting) }
                    TuiDialogActionRow(Modifier.fillMaxWidth()) {
                        TuiButton(cancelLabel, autoFocus = true, onClick = onCancel)
                        TuiButton(confirmLabel, color = TuiTheme.colorScheme.error) { onConfirm(false) }
                        TuiButton("$confirmLabel and resume", color = TuiTheme.colorScheme.error) { onConfirm(true) }
                    }
                }
            }
        }
    }
}

@Composable
private fun WrappedDialogText(value: String, textStyle: TextStyle) {
    SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth.coerceAtLeast(1) else 54
        val placeable = subcompose(value to width) {
            Column(Modifier.fillMaxWidth()) {
                value.wrapToTerminalWidth(width).forEach { line ->
                    Text(line, textStyle = textStyle)
                }
            }
        }.single().measure(constraints.copy(minWidth = 0, minHeight = 0, maxHeight = Constraints.Infinity))
        layout(constraints.constrainWidth(placeable.width), constraints.constrainHeight(placeable.height)) {
            placeable.place(0, 0)
        }
    }
}

private fun TuiPopupMenuScope.appendApplicationEntries(entries: List<ApplicationMenuEntry>) {
    entries.forEach { entry ->
        when (entry) {
            is ApplicationMenuEntry.Information -> TuiPopupMenuItem(entry.key, {}, enabled = false) {
                Column { entry.lines.forEach { Text(it) } }
            }
            is ApplicationMenuEntry.Action -> TuiPopupMenuItem(
                entry.key, entry.onClick, enabled = entry.enabled, dismissOnClick = false,
            ) { Text(entry.label, color = if (entry.destructive) TuiTheme.colorScheme.error else Color.Unspecified) }
        }
    }
}
