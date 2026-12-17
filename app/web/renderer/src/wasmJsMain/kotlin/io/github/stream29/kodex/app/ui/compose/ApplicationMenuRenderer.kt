package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.ui.compose.EditorDialog as Dialog
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuPlacement
import io.github.stream29.kodex.cli.app.*

@Composable
internal fun rememberComposeApplicationMenuRenderer(): ApplicationMenuRenderer {
    val scope = rememberCoroutineScope()
    return remember(scope) { ComposeApplicationMenuRenderer(RowMenuFocusRestoration(scope)) }
}

private class ComposeApplicationMenuRenderer(private val restoration: RowMenuFocusRestoration) : ApplicationMenuRenderer {
    override fun isTabPlaced(placement: SessionTabMenuPlacement): Boolean =
        (placement as ComposeSessionTabPlacement).origin.isPlaced
    override fun isHistoryPlaced(placement: ApplicationHistoryMenuPlacement): Boolean =
        (placement as ComposeHistoryMenuPlacement).origin.isPlaced

    @Composable
    override fun Tab(placement: SessionTabMenuPlacement, entries: List<ApplicationMenuEntry>, onDismiss: () -> Unit) {
        val origin = placement as ComposeSessionTabPlacement
        restoration.Track(origin, null, LocalSidebarFocusRestoreAllowed.current, rowFocus = origin.focus) { origin.origin.isPlaced }
        ApplicationMenu(origin, origin.origin.bounds ?: origin.bounds, origin.point, entries, onDismiss)
    }
    @Composable
    override fun History(placement: ApplicationHistoryMenuPlacement, entries: List<ApplicationMenuEntry>, onDismiss: () -> Unit) {
        val origin = placement as ComposeHistoryMenuPlacement
        ApplicationMenu(origin, origin.origin.bounds ?: origin.bounds, origin.point, entries, onDismiss)
    }
    @Composable
    override fun RevertConfirmation(
        title: String, paragraphs: List<String>, cancelLabel: String, confirmLabel: String,
        onCancel: () -> Unit, onConfirm: (resume: Boolean) -> Unit,
    ) {
        val cancel = rememberInitialFocusModifier(autoFocus = true, enabled = true)
        Dialog(onDismissRequest = onCancel) {
            Surface(
                modifier = Modifier.semantics { paneTitle = title },
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    Modifier.widthIn(max = 560.dp).heightIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    paragraphs.forEach { Text(it) }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        CompactTextButton(onCancel, cancel.sceneFocusAnchor()) { Text(cancelLabel) }
                        val destructiveColors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                        CompactTextButton({ onConfirm(false) }, colors = destructiveColors) {
                            Text(confirmLabel)
                        }
                        CompactTextButton({ onConfirm(true) }, colors = destructiveColors) {
                            Text("$confirmLabel and resume")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ApplicationMenu(opening: Any, bounds: Rect, point: Offset?, entries: List<ApplicationMenuEntry>, onDismiss: () -> Unit) {
    val position = remember(bounds, point) { PointerPopupPosition(bounds, preferAfter = true, point) }
    val actionKeys = entries.filterIsInstance<ApplicationMenuEntry.Action>().filter { it.enabled }.map { it.key }
    CatalogMenuPopup(opening, bounds, point, onDismiss, actionKeys, placement = position) { focus ->
        entries.forEach { entry ->
            key(entry.key) {
                when (entry) {
                    is ApplicationMenuEntry.Information -> Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                        entry.lines.forEach { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
                    }
                    is ApplicationMenuEntry.Action -> SidebarMenuAction(
                        entry.label, entry.onClick,
                        focus(entry.key).semantics { contentDescription = "Application menu action: ${entry.key}" },
                        entry.destructive, entry.enabled,
                    )
                }
            }
        }
    }
}
