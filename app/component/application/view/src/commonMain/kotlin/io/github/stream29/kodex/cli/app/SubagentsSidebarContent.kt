package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarState
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogState
import io.github.stream29.kodex.cli.sessioncatalog.SessionCatalogPanel
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupsRenderer
import io.github.stream29.kodex.cli.sessioncatalog.tasksCatalogRows

@Composable
public actual fun SubagentsSidebarContent(
    viewModel: SubagentsSidebarViewModel,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((AgentId) -> Unit)?,
    onCollapse: (() -> Unit)?,
): Unit = key(viewModel) {
    DisposableEffect(viewModel) {
        viewModel.setVisible(true)
        onDispose { viewModel.setVisible(false) }
    }
    val state by viewModel.state.collectAsState()
    val environments by viewModel.environments.collectAsState(initial = emptyList())
    val includeCompleted by viewModel.includeCompleted.collectAsState(initial = true)
    val ready = state as? SubagentsSidebarState.Ready
    val rows = remember(state, environments) {
        when (val shown = state) {
            SubagentsSidebarState.Closed, SubagentsSidebarState.Loading ->
                listOf(SessionGroupRow.Notice("Loading subagents…"))
            SubagentsSidebarState.Draft -> listOf(SessionGroupRow.Notice("Open a session to see its subagents."))
            is SubagentsSidebarState.Failed -> shown.rows()
            is SubagentsSidebarState.Ready -> {
                val entries = tasksCatalogRows(
                    TasksCatalogState(
                        groups = shown.groups,
                        manualEnvironmentExpansion = shown.collapsedEnvironments.associateWith { false },
                        idleLimit = shown.idleLimit,
                        hiddenIdleCount = shown.hiddenIdleCount,
                    ),
                    selected = null,
                    environments = environments,
                )
                shown.failure?.let { failure ->
                    failure.rows() + entries.filterNot { it == SessionGroupRow.Empty }
                } ?: entries.map { if (it == SessionGroupRow.Empty) SessionGroupRow.Notice("No subagents") else it }
            }
        }
    }
    val source = ready?.agentId
    key(source) {
        SessionCatalogPanel(
            title = "Subagents",
            rows = rows,
            showArchived = includeCompleted,
            onShowArchived = viewModel::setIncludeCompleted,
            renderer = renderer,
            onFailure = onFailure,
            onOpen = { id ->
                viewModel.currentReady(source)?.let { viewModel.activate(it, id) }
            },
            onSetCompletion = { id, outcome ->
                viewModel.currentReady(source)?.let { viewModel.setCompletion(it, id, outcome) }
            },
            showArchivedLabel = "Show completed",
            onSetArchived = null,
            onCopyId = onCopyId,
            copyIdLabel = "Copy agent ID",
            onToggleTaskEnvironment = viewModel::toggleEnvironment,
            onIdleLimit = { if (it.hiddenCount == null) viewModel.showLessIdle() else viewModel.showMoreIdle() },
            onRetry = viewModel::retry,
            onCollapse = onCollapse,
            current = { row ->
                viewModel.currentReady(source)?.let { shown ->
                    shown.groups.any { group ->
                        group.status == row.taskStatus &&
                            group.rows.any { it.rootAgentId == row.entry.rootAgentId } &&
                            shown.collapsedEnvironments.none { it.status == group.status && it.environmentId == row.environmentId }
                    }
                } == true
            },
        )
    }
}

private fun SubagentsSidebarViewModel.currentReady(source: AgentId?): SubagentsSidebarState.Ready? =
    (state.value as? SubagentsSidebarState.Ready)?.takeIf { it.agentId == source }

private fun SubagentsSidebarState.Failed.rows() =
    listOf(SessionGroupRow.Failed(message), SessionGroupRow.Retry)
