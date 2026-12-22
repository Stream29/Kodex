package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.cli.sessioncatalog.MosaicSessionGroupsRenderer

@Composable
public expect fun MosaicSubagentsSidebar(
    viewModel: SubagentsSidebarViewModel?,
    columns: Int,
    renderer: MosaicSessionGroupsRenderer,
    onCollapse: () -> Unit,
    reportFailure: (Throwable) -> Unit,
    onCopyId: ((text: String, toast: String) -> Unit)? = null,
): Unit
