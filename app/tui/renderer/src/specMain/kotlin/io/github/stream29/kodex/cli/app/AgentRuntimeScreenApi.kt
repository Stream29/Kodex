package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.app.settings.contract.SessionSettingsViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor
import io.github.stream29.kodex.app.tui.renderer.history.AgentHistoryViewState
import io.github.stream29.kodex.app.tui.renderer.runtimeconfiguration.RuntimeConfigurationDropdowns
import io.github.stream29.kodex.cli.settings.NewLineKey

/**
 * Borrows the exact Agent, its children and the page-bound [sessionSettings] editor.
 * Unmounting does not close them.
 * Menu callbacks retain the original generation, storage index and actual item.
 * [historyViewState] owns only borrowed renderer position/input; the root retains it across
 * tab unmounts by exact History identity and discards it on binding replacement or close.
 */
@Composable
public expect fun AgentRuntimeScreen(
    viewModel: AgentViewModel,
    awaitingParentReply: Boolean,
    columns: Int,
    rows: Int,
    newLineKey: NewLineKey,
    dropdowns: RuntimeConfigurationDropdowns,
    onOpenHistoryEntryContextMenu: (
        generation: Long,
        storageIndex: Long,
        item: io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel,
        anchor: TuiPopupAnchor,
        clickPosition: IntOffset?,
    ) -> Unit,
    onBrowseWorkingDirectory: () -> Unit,
    sessionSettings: SessionSettingsViewModel,
    composerFocusRequester: FocusRequester? = null,
    historyViewState: AgentHistoryViewState = remember(viewModel.history) { AgentHistoryViewState() },
): Unit
