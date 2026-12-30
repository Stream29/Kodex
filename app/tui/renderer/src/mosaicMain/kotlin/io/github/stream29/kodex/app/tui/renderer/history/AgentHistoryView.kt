package io.github.stream29.kodex.app.tui.renderer.history

import io.github.stream29.kodex.frontend.component.history.view.AgentHistoryContent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor

@Composable
internal fun AgentHistoryView(
    model: AgentHistoryViewModel,
    viewState: AgentHistoryViewState = remember(model) { AgentHistoryViewState() },
    columns: Int = 0,
    rows: Int = 0,
    onOpenEntryContextMenu: ((
        generation: Long, storageIndex: Long, item: HistoryItemViewModel,
        anchor: TuiPopupAnchor, clickPosition: IntOffset?,
    ) -> Unit)? = null,
) {
    AgentHistoryContent(model, MosaicHistoryListRenderer(viewState, columns, rows, onOpenEntryContextMenu))
}
