package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.cli.components.TuiPopupAnchor
import io.github.stream29.kodex.cli.sessiontabbar.MosaicSessionTabMenuPlacement

@Composable
internal fun BoxScope.SessionTabContextMenuPopup(
    target: PersistedSessionViewModel, anchor: TuiPopupAnchor, clickPosition: IntOffset?,
    onDismiss: () -> Unit, onClose: () -> Unit, onArchiveAndClose: (PersistedSessionViewModel) -> Unit,
    onRename: () -> Unit, onDelete: () -> Unit,
    onSetArchived: (Boolean) -> Unit = {},
    onComplete: (AgentCompletionOutcome) -> Unit = {},
    createdAt: String? = null, updatedAt: String? = null,
) {
    val renderer = remember(this) { MosaicApplicationMenuRenderer(this) }
    renderer.Tab(
        MosaicSessionTabMenuPlacement(anchor, clickPosition),
        applicationTabMenuEntries(
            agentId = target.rootAgentId, title = target.name.value, isRoot = true, openReady = true,
            completionStatus = target.completionStatus.value, createdAt = createdAt, updatedAt = updatedAt,
            deleteEnabled = true, onCopyText = null, onRename = onRename, onClose = onClose,
            onCompleteAndClose = onComplete,
            onReopen = {}, onDelete = onDelete,
            sessionLifecycle = target.sessionLifecycle.value,
            onSetArchived = onSetArchived,
            onArchiveAndClose = { onArchiveAndClose(target) },
            onComplete = onComplete,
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
