package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.*
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuPlacement
import io.github.stream29.kodex.cli.components.*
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
        onCancel: () -> Unit, onConfirm: () -> Unit,
    ) {
        with(scope) {
            TuiDialog(onDismissRequest = onCancel, modifier = Modifier.width(56).background(SettingsDialogHomeBackground)) {
                Column {
                    Text(title, textStyle = TuiTheme.typography.title)
                    paragraphs.forEach { Text(it, textStyle = TuiTheme.typography.supporting) }
                    TuiDialogActionRow(Modifier.fillMaxWidth()) {
                        TuiButton(cancelLabel, autoFocus = true, onClick = onCancel)
                        TuiButton(confirmLabel, color = TuiTheme.colorScheme.error, onClick = onConfirm)
                    }
                }
            }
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
            ) { Text(entry.label) }
        }
    }
}
