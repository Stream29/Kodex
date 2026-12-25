package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarViewModel

/** Mount only while the Subagents panel is visible. Parent navigation belongs to the Agent page. */
@Composable
public expect fun SubagentsSidebarContent(
    viewModel: SubagentsSidebarViewModel,
    renderer: SubagentsSidebarRenderer,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String) -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
)
