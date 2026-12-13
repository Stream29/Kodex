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
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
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
            errorColor = if (selected) Color.Unspecified else colors.error,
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
    onDelete: (() -> Unit)?,
    deleteEnabled: Boolean,
    onCopyId: ((AgentId) -> Unit)?,
    copyIdLabel: String,
    onSetCompletion: (AgentId, AgentCompletionOutcome?) -> Unit,
    onSetArchived: ((AgentId, Boolean) -> Unit)? = null,
    createdAt: String? = null,
    updatedAt: String? = null,
    onRename: (() -> Unit)? = null,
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
                Text(entry.title.visiblePathText())
                Text(if (entry.isChild) "Agent #${entry.displayId}" else "Index: ${entry.displayId}")
                Text("Environment: ${entry.environmentDisplayLabel.visiblePathText()}")
                if (createdAt != null) Text("Created at: $createdAt")
                if (updatedAt != null) Text("Updated at: $updatedAt")
            }
        }
        // Exact menu admission clears its own request. Generic pre-action dismissal
        // would clear that identity before consume() and reject every valid command.
        sessionCatalogMenuActions(
            entry, onRename, onDelete, deleteEnabled, onCopyId, copyIdLabel, onSetCompletion, onSetArchived,
        ).forEach { action ->
            TuiPopupMenuItem(
                key = action.label, onClick = action.invoke, enabled = action.enabled, dismissOnClick = false,
            ) { Text(action.label, color = if (action.destructive) TuiTheme.colorScheme.error else Color.Unspecified) }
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
