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
): List<SessionGroupRow> = state.rows(selected, environments)

@Composable
public actual fun TasksCatalogContent(
    viewModel: TasksCatalogViewModel,
    selected: AgentId?,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
): Unit = key(viewModel) {
    val state by viewModel.state.collectAsState()
    val environments by viewModel.environments.collectAsState()
    val acpClientNames = viewModel.acpClientNames?.collectAsState()?.value.orEmpty()
    val failure = rememberUpdatedState(onFailure)
    LaunchedEffect(viewModel) { viewModel.observeTasks { failure.value(it) } }
    val rows = remember(state, selected, environments, acpClientNames) {
        state.rows(selected, environments, acpClientNames)
    }
    SessionCatalogPanel(
        "Tasks", rows, state.showArchived, state.showScheduled, viewModel::setShowArchived, viewModel::setShowScheduled,
        renderer, viewModel, onFailure,
        onToggleTaskEnvironment = viewModel::toggleEnvironment,
        current = { row ->
            val currentState = viewModel.state.value
            val status = row.taskStatus
            status != null &&
                currentState.isEnvironmentExpanded(TaskEnvironmentKey(status, row.environmentId)) &&
                currentState.groups.orEmpty().any { group ->
                    group.status == status && group.rows.any { it.rootAgentId == row.entry.rootAgentId }
                }
        },
    )
}
