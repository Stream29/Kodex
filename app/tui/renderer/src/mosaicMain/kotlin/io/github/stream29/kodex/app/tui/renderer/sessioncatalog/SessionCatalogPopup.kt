package io.github.stream29.kodex.app.tui.renderer.sessioncatalog

import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.CatalogPresentation
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.SessionCatalogMenuOrigin
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.sessionCatalogMenuActions
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.sessionCatalogMenuInformationLines

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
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
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.tui.components.RunningIndicatorFrames
import io.github.stream29.kodex.app.tui.components.TuiButton
import io.github.stream29.kodex.app.tui.components.TuiContextMenu
import io.github.stream29.kodex.app.tui.components.TuiInteractionStyle
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.TuiPopupMenuItem
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.rememberRunningIndicatorFrame
import io.github.stream29.kodex.app.tui.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.tuiPopupAnchor

/** Row helper: primary click opens; secondary click/Menu/Shift-F10 supplies its exact anchor. */
@Composable
internal fun SessionCatalogRow(
    entry: CatalogPresentation,
    rowKey: Any,
    visibleKeys: State<Set<Any>>,
    maximumLabelColumns: Int,
    runningIndicatorFrame: String = RunningIndicatorFrames.first(),
    indentColumns: Int = 0,
    selected: Boolean = false,
    onClick: () -> Unit,
    onOpenContextMenu: (TuiPopupAnchor, IntOffset?) -> Unit,
) {
    val anchor = rememberTuiPopupAnchor()
    val colors = TuiTheme.colorScheme
    TuiButton(
        label = entry.sessionBrowserLabel(
            rowKey = rowKey,
            visibleKeys = visibleKeys,
            maximumColumns = maximumLabelColumns,
            runningFrame = runningIndicatorFrame,
            errorColor = if (selected) Color.Unspecified else colors.error,
        ),
        modifier = Modifier.fillMaxWidth()
            .background(if (selected) colors.secondaryContainer else colors.surfaceContainer)
            .height(1)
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
    entry: CatalogPresentation,
    anchor: TuiPopupAnchor,
    clickPosition: IntOffset?,
    onDismissRequest: () -> Unit,
    onDelete: (() -> Unit)?,
    deleteEnabled: Boolean,
    onCopyId: (() -> Unit)?,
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
                sessionCatalogMenuInformationLines(entry, createdAt, updatedAt).forEach { line ->
                    Text(line.visiblePathText())
                }
            }
        }
        // Exact menu admission clears its own request. Generic pre-action dismissal
        // would clear that identity before admission and reject every valid command.
        sessionCatalogMenuActions(
            entry, onRename, onDelete, deleteEnabled, onCopyId, onSetArchived,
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
