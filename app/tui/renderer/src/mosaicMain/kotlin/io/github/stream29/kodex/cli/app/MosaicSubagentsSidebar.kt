package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxSize
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Column
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.app.tui.components.EllipsizedText
import io.github.stream29.kodex.app.tui.components.TuiTheme

@Composable
public actual fun MosaicSubagentsSidebar(
    viewModel: SubagentsSidebarViewModel?,
    columns: Int,
    renderer: MosaicSubagentsRenderer,
    onCollapse: () -> Unit,
    reportFailure: (Throwable) -> Unit,
    onCopyId: ((text: String) -> Unit)?,
) {
    if (viewModel != null) {
        SubagentsSidebarContent(viewModel, renderer, reportFailure, onCopyId, onCollapse)
    } else {
        Column(Modifier.fillMaxSize().background(TuiTheme.colorScheme.surfaceContainer)) {
            SessionSidebarHeader("Subagents", columns, onCollapse)
            EllipsizedText("Subagents are unavailable.")
        }
    }
}
