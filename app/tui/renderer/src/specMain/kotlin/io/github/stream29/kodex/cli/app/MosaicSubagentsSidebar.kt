package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarViewModel

@Composable
public expect fun MosaicSubagentsSidebar(
    viewModel: SubagentsSidebarViewModel?,
    columns: Int,
    rows: Int,
    onCollapse: () -> Unit,
    reportFailure: (Throwable) -> Unit,
): Unit
