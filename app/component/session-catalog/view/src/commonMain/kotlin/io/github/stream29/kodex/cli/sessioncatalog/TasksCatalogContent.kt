package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogState
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

public actual fun tasksCatalogRows(
    state: TasksCatalogState,
    selected: AgentId?,
    environments: List<EnvironmentDescriptor>,
    isEnvironmentExpanded: (TaskEnvironmentKey) -> Boolean,
): List<SessionGroupRow> = tasksCatalogRowsImpl(state, selected, environments, isEnvironmentExpanded)

@Composable
public actual fun TasksCatalogContent(
    viewModel: TasksCatalogViewModel,
    selected: AgentId?,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String, toast: String) -> Unit)?,
    onCollapse: (() -> Unit)?,
): Unit = key(viewModel) {
    val state by viewModel.state.collectAsState()
    val environments by viewModel.environments.collectAsState()
    val failure = rememberUpdatedState(onFailure)
    LaunchedEffect(viewModel) { viewModel.observeTasks { failure.value(it) } }
    val rows = remember(state, selected, environments) {
        tasksCatalogRows(state, selected, environments)
    }
    SessionCatalogPanel(
        "Tasks", rows, state.showArchived, viewModel::setShowArchived, renderer, onFailure,
        viewModel::open,
        onSetArchived = viewModel::setArchived,
        showScheduled = state.showScheduled, onShowScheduled = viewModel::setShowScheduled,
        onRename = viewModel::rename, onDelete = viewModel::requestDelete,
        onCopyId = onCopyId?.let(::sessionIdCopyAction),
        onToggleTaskEnvironment = viewModel::toggleEnvironment,
        onIdleLimit = { if (it.hiddenCount == null) viewModel.showLessIdle() else viewModel.showMoreIdle() },
        onRetry = viewModel::refresh, onCollapse = onCollapse,
        current = { row ->
            val currentState = viewModel.state.value
            val status = row.taskStatus
            status != null &&
                currentState.isEnvironmentExpanded(TaskEnvironmentKey(status, row.environmentId)) &&
                currentState.groups.orEmpty().any { group ->
                    group.status == status && group.rows.any { it.agentId == row.agentId }
                }
        },
    )
}
