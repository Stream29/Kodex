package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupsRenderer

/** Mount only while the Subagents panel is visible. Parent navigation belongs to the Agent page. */
@Composable
public expect fun SubagentsSidebarContent(
    viewModel: SubagentsSidebarViewModel,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((AgentId) -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
)
