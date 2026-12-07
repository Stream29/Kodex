package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel

@Composable
public actual fun TasksCatalogContent(
    viewModel: TasksCatalogViewModel,
    selected: SessionRef?,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
): Unit = key(viewModel) {
    val state by viewModel.state.collectAsState()
    val environments by viewModel.environments.collectAsState()
    val failure = rememberUpdatedState(onFailure)
    LaunchedEffect(viewModel) { viewModel.observeTasks { failure.value(it) } }
    val rows = remember<List<SessionGroupRow>>(state.groups, selected, environments) {
        val groups = state.groups
        if (groups == null) listOf(SessionGroupRow.Loading)
        else {
            val labels = environments.associate { it.environmentId.value to it.displayName }
            buildList {
                if (groups.all { it.rows.isEmpty() }) add(SessionGroupRow.Empty)
                for (group in groups) {
                    add(SessionGroupRow.TaskHeader(group.status, group.title))
                    for (entry in group.rows) add(SessionGroupRow.Entry(
                        entry.cwd, entry, entry.ref == selected, entry.environmentId,
                        group.status, labels[entry.environmentId] ?: entry.environmentId,
                    ))
                }
            }
        }
    }
    SessionCatalogPanel(
        "Tasks", rows, state.showArchived, state.showScheduled, viewModel::setShowArchived, viewModel::setShowScheduled,
        renderer, viewModel, onFailure,
        current = { row -> viewModel.state.value.groups.orEmpty().any { group -> group.rows.any { it.ref == row.entry.ref } } },
    )
}
