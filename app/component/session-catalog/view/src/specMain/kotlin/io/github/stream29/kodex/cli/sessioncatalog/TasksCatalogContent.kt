package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogState
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

/**
 * Projects flat virtualized task rows grouped by status and then by environment.
 * Defaults to [TasksCatalogState.isEnvironmentExpanded] for each environment group's expansion state.
 */
public expect fun tasksCatalogRows(
    state: TasksCatalogState,
    selected: AgentId?,
    environments: List<EnvironmentDescriptor> = emptyList(),
    isEnvironmentExpanded: (TaskEnvironmentKey) -> Boolean = state::isEnvironmentExpanded,
): List<SessionGroupRow>

/** Flat Tasks groups with the same menu, exact row identity and filter semantics as Sessions. */
@Composable
public expect fun TasksCatalogContent(
    viewModel: TasksCatalogViewModel,
    selected: AgentId?,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String, toast: String) -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
)
