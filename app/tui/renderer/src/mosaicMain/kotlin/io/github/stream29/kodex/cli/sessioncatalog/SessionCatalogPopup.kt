package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.padding
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.cli.components.RunningIndicatorFrames
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.TuiContextMenu
import io.github.stream29.kodex.cli.components.TuiInteractionStyle
import io.github.stream29.kodex.cli.components.TuiPopupAnchor
import io.github.stream29.kodex.cli.components.TuiPopupMenuItem
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.rememberRunningIndicatorFrame
import io.github.stream29.kodex.cli.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.cli.components.tuiPopupAnchor

/** Row helper: primary click opens; secondary click/Menu/Shift-F10 supplies its exact anchor. */
@Composable
internal fun SessionCatalogRow(
    entry: SessionCatalogRow,
    maximumLabelColumns: Int,
    runningIndicatorFrame: String = RunningIndicatorFrames.first(),
    indentColumns: Int = 0,
    selected: Boolean = false,
    showEnvironmentTag: Boolean = false,
    onClick: () -> Unit,
    onOpenContextMenu: (TuiPopupAnchor, IntOffset?) -> Unit,
) {
    val anchor = rememberTuiPopupAnchor()
    val colors = TuiTheme.colorScheme
    TuiButton(
        label = entry.sessionBrowserLabel(
            maximumColumns = maximumLabelColumns,
            runningFrame = runningIndicatorFrame,
            showEnvironmentTag = showEnvironmentTag,
        ),
        modifier = Modifier.fillMaxWidth()
            .background(if (selected) colors.secondaryContainer else colors.surfaceContainer)
            .then(if (indentColumns != 0) Modifier.height(1) else Modifier)
            .padding(left = indentColumns)
            .tuiPopupAnchor(anchor),
        color = if (selected) colors.onSecondaryContainer else colors.onSurface,
        selected = selected,
        interactionStyle = if (selected) TuiInteractionStyle.PreserveColors else TuiInteractionStyle.TerminalInvert,
        onClick = onClick,
        onSecondaryClick = { onOpenContextMenu(anchor, it) },
    )
}

/**
 * Snapshot-only menu helper. Null dates omit their fields; null click position
 * selects keyboard anchor placement. Informational fields are not selectable.
 */
@Composable
internal fun BoxScope.SessionCatalogContextMenuPopup(
    entry: SessionCatalogRow,
    anchor: TuiPopupAnchor,
    clickPosition: IntOffset?,
    onDismissRequest: () -> Unit,
    onArchive: () -> Unit,
    onUnarchive: () -> Unit,
    onDelete: (() -> Unit)?,
    createdAt: String? = null,
    updatedAt: String? = null,
    onRename: (() -> Unit)? = null,
    onCompleteFailed: (() -> Unit)? = null,
) {
    TuiContextMenu(
        expanded = true,
        anchor = anchor,
        clickPosition = clickPosition,
        onDismissRequest = onDismissRequest,
        backgroundColor = TuiTheme.colorScheme.surfaceContainer,
    ) {
        TuiPopupMenuItem(key = "session-index-information", onClick = {}, enabled = false) {
            Column {
                Text("Index: ${entry.displayId}")
                entry.environmentDisplayLabel?.let { Text("Environment: $it") }
                if (createdAt != null) Text("Created at: $createdAt")
                if (updatedAt != null) Text("Updated at: $updatedAt")
            }
        }
        if (onRename != null) {
            TuiPopupMenuItem(key = "rename", onClick = onRename, dismissOnClick = false) { Text("Rename") }
        }
        TuiPopupMenuItem(
            key = if (entry.archived) "unarchive" else "archive",
            onClick = if (entry.archived) onUnarchive else onArchive,
            dismissOnClick = false,
        ) { Text(if (onCompleteFailed == null) {
            if (entry.archived) "Unarchive" else "Archive"
        } else if (entry.archived) "Reopen" else "Complete as successful") }
        if (!entry.archived && onCompleteFailed != null) {
            TuiPopupMenuItem(key = "complete-failed", onClick = onCompleteFailed, dismissOnClick = false) {
                Text("Complete as failed", color = TuiTheme.colorScheme.error)
            }
        }
        // Exact menu admission clears its own request. Generic pre-action dismissal
        // would clear that identity before consume() and reject every valid command.
        if (onDelete != null) TuiPopupMenuItem(key = "delete", onClick = onDelete, dismissOnClick = false) {
            Text("Delete", color = TuiTheme.colorScheme.error)
        }
    }
}

/** Progress helper; never implies a successful empty catalog. */
@Composable
internal fun SessionCatalogLoadingIndicator(label: String = "Loading sessions…") {
    val frame by rememberRunningIndicatorFrame(active = true)
    Text("$frame $label", color = TuiTheme.colorScheme.onSurface)
}

internal class MosaicCatalogOrigin(
    val anchor: TuiPopupAnchor,
    val clickPosition: IntOffset?,
    private val isVisible: () -> Boolean = { true },
) : SessionCatalogMenuOrigin {
    override val isPlaced: Boolean get() = anchor.isPlaced && isVisible()
}
