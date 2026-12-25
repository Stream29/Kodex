package io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader

@Composable
public actual fun TasksCatalogContent(
    viewModel: TasksCatalogViewModel,
    selected: AgentId?,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String) -> Unit)?,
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
        currentShowArchived = { viewModel.state.value.showArchived },
        current = { row ->
            val currentState = viewModel.state.value
            val status = row.taskStatus
            status != null &&
                currentState.isEnvironmentExpanded(TaskEnvironmentKey(status, row.environmentId)) &&
                currentState.groups.orEmpty().any { group ->
                    group.status == status && group.rows.any {
                        it.agentId == row.agentId && it.environmentId == row.environmentId
                    }
                }
        },
    )
}

@Composable
public actual fun foldedHints(
    expanded: Boolean,
    memberIds: Sequence<AgentId>,
): FoldedEnvironmentHints {
    if (expanded) return FoldedEnvironmentHints(running = false, error = false)
    val reader = LocalAgentSummaryReader.current
    var running = false
    var error = false
    for (memberId in memberIds) {
        val summary = reader.readSummary(memberId)
        if (summary?.displayRunning == true) running = true
        if (summary?.hasError == true) error = true
        if (running && error) break
    }
    return FoldedEnvironmentHints(running = running, error = error)
}
