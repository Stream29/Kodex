package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxSize
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Column
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.cli.components.EllipsizedText
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.sessioncatalog.MosaicSessionGroupsRenderer

@Composable
public actual fun MosaicSubagentsSidebar(
    viewModel: SubagentsSidebarViewModel?,
    columns: Int,
    renderer: MosaicSessionGroupsRenderer,
    onCollapse: () -> Unit,
    reportFailure: (Throwable) -> Unit,
    onCopyId: ((AgentId) -> Unit)?,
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
