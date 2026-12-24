package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.app.ui.formatCopiedAgentId
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.InitialSubagentsIdleLimit
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarState
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogState
import io.github.stream29.kodex.cli.sessioncatalog.SessionCatalogPanel
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupsRenderer
import io.github.stream29.kodex.cli.sessioncatalog.taskSessionGroupRows

@Composable
public actual fun SubagentsSidebarContent(
    viewModel: SubagentsSidebarViewModel,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String) -> Unit)?,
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
    val reader = LocalAgentSummaryReader.current
    val rows by remember(state, environments, reader) {
        androidx.compose.runtime.derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy<List<SessionGroupRow>>()) {
            when (val shown = state) {
                SubagentsSidebarState.Closed, SubagentsSidebarState.Loading ->
                    listOf(SessionGroupRow.Notice("Loading subagents…"))
                SubagentsSidebarState.Draft -> listOf(SessionGroupRow.Notice("Open a session to see its subagents."))
                is SubagentsSidebarState.Failed -> shown.rows()
                is SubagentsSidebarState.Ready -> {
                    val entries = taskSessionGroupRows(
                        TasksCatalogState(
                            groups = TaskSessionStatus.entries.map { status ->
                                TaskSessionGroup(status, shown.groups[status].orEmpty().mapNotNull { id ->
                                    val summary = reader.readSummary(id) ?: return@mapNotNull null
                                    SessionCatalogRow(id, summary.cwd?.value?.path, summary.environmentId.orEmpty(), null)
                                })
                            },
                            idleLimit = shown.idleLimit,
                            hiddenIdleCount = shown.hiddenIdleCount,
                        ),
                        selected = null,
                        environments = environments,
                        initialIdleLimit = InitialSubagentsIdleLimit,
                        isEnvironmentExpanded = { it !in shown.collapsedEnvironments },
                    )
                    val display = entries.map { row ->
                        if (row is SessionGroupRow.Entry) row.copy(disambiguationSuffix = shown.suffixes[row.agentId].orEmpty()) else row
                    }
                    shown.failure?.let { failure ->
                        failure.rows() + display.filterNot { it == SessionGroupRow.Empty }
                    } ?: display.map { if (it == SessionGroupRow.Empty) SessionGroupRow.Notice("No subagents") else it }
                }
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
            onResume = { id ->
                viewModel.currentReady(source)?.let { viewModel.resume(it, id) }
            },
            showArchivedLabel = "Show completed",
            onSetArchived = null,
            onCopyId = onCopyId?.let { copy ->
                { id -> copy(formatCopiedAgentId(id)) }
            },
            copyIdLabel = "Copy agent ID",
            onToggleTaskEnvironment = viewModel::toggleEnvironment,
            onIdleLimit = { if (it.hiddenCount == null) viewModel.showLessIdle() else viewModel.showMoreIdle() },
            onRetry = viewModel::retry,
            onCollapse = onCollapse,
            current = { row ->
                val status = row.taskStatus
                val shown = viewModel.currentReady(source)
                status != null &&
                    shown != null &&
                    row.agentId in shown.groups[status].orEmpty() &&
                    reader.readSummary(row.agentId)?.let { it.environmentId.orEmpty() } == row.environmentId &&
                    TaskEnvironmentKey(status, row.environmentId) !in shown.collapsedEnvironments
            },
        )
    }
}

private fun SubagentsSidebarViewModel.currentReady(source: AgentId?): SubagentsSidebarState.Ready? =
    (state.value as? SubagentsSidebarState.Ready)?.takeIf { it.agentId == source }

private fun SubagentsSidebarState.Failed.rows() =
    listOf(SessionGroupRow.Failed(message), SessionGroupRow.Retry)
