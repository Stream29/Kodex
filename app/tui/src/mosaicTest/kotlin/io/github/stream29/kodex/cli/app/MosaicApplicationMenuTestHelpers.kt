package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.cli.components.TuiPopupAnchor
import io.github.stream29.kodex.cli.sessiontabbar.MosaicSessionTabMenuPlacement

@Composable
internal fun BoxScope.SessionTabContextMenuPopup(
    target: AgentTabViewModel, anchor: TuiPopupAnchor, clickPosition: IntOffset?,
    onDismiss: () -> Unit, onClose: () -> Unit, onArchiveAndClose: (AgentTabViewModel) -> Unit,
    onRename: () -> Unit, onDelete: () -> Unit,
    onSetArchived: (Boolean) -> Unit = {},
    statusLabels: List<String> = emptyList(),
    createdAt: String? = null, updatedAt: String? = null,
) {
    val renderer = remember(this) { MosaicApplicationMenuRenderer(this) }
    renderer.Tab(
        MosaicSessionTabMenuPlacement(anchor, clickPosition),
        applicationTabMenuEntries(
            agentId = target.agentId, title = target.name.value, role = target.role.value, openReady = true,
            completionStatus = null, createdAt = createdAt, updatedAt = updatedAt,
            deleteEnabled = true, onCopyText = null, onRename = onRename, onClose = onClose,
            onReopen = {}, onDelete = onDelete,
            sessionLifecycle = target.sessionLifecycle.value,
            onSetArchived = onSetArchived,
            onArchiveAndClose = { onArchiveAndClose(target) },
            onComplete = {},
            statusLabels = statusLabels,
        ),
        onDismiss,
    )
}

@Composable
internal fun BoxScope.HistoryEntryContextMenuPopup(
    anchor: TuiPopupAnchor, clickPosition: IntOffset?, onDismiss: () -> Unit,
    onRevert: () -> Unit, onFork: () -> Unit, messageIndex: Int? = null, timestamp: String? = null,
    onRevertAndEdit: (() -> Unit)? = null,
) {
    val renderer = remember(this) { MosaicApplicationMenuRenderer(this) }
    renderer.History(
        MosaicHistoryMenuPlacement(anchor, clickPosition),
        applicationHistoryMenuEntries(messageIndex, timestamp, onRevert, onFork, onRevertAndEdit),
        onDismiss,
    )
}
