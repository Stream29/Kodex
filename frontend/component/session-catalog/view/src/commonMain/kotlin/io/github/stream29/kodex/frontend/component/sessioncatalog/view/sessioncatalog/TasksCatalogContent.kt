package io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplayBucketCounts
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader
import kotlinx.coroutines.flow.combine

private val LocalTasksFoldedAggregateCounts: ProvidableCompositionLocal<Map<AgentId, DisplayBucketCounts>> =
    compositionLocalOf { emptyMap() }

@Composable
public actual fun TasksCatalogContent(
    viewModel: TasksCatalogViewModel,
    selected: AgentId?,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String) -> Unit)?,
    onCollapse: (() -> Unit)?,
): Unit = key(viewModel) {
    val (state, environments) = remember(viewModel) {
        combine(viewModel.state, viewModel.environments) { currentState, currentEnvironments ->
            currentState to currentEnvironments
        }
    }.collectAsState(initial = viewModel.state.value to viewModel.environments.value).value
    val failure = rememberUpdatedState(onFailure)
    LaunchedEffect(viewModel) { viewModel.observeTasks { failure.value(it) } }
    val rows = remember(state, selected, environments) {
        tasksCatalogRows(state, selected, environments)
    }
    val foldedAggregateCounts = remember(state, rows) {
        if (state.environmentBucketCounts.isEmpty()) {
            emptyMap()
        } else {
            buildMap {
                for (row in rows) {
                    val header = row as? SessionGroupRow.TaskEnvironmentHeader ?: continue
                    val leadId = header.memberIds.firstOrNull() ?: continue
                    state.foldedEnvironmentCounts(header.key)?.let { counts ->
                        put(leadId, counts)
                    }
                }
            }
        }
    }
    CompositionLocalProvider(LocalTasksFoldedAggregateCounts provides foldedAggregateCounts) {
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
}

@Composable
public actual fun foldedHints(
    expanded: Boolean,
    memberIds: Sequence<AgentId>,
): FoldedEnvironmentHints {
    if (expanded) return FoldedEnvironmentHints(running = false, error = false)
    val aggregateByLeadId = LocalTasksFoldedAggregateCounts.current
    val reader = LocalAgentSummaryReader.current
    var running = false
    var error = false
    var checkedAggregate = false
    for (memberId in memberIds) {
        if (!checkedAggregate) {
            checkedAggregate = true
            aggregateByLeadId[memberId]?.let { counts ->
                if (counts.hasRunning || counts.hasAwaitingEvent) running = true
                if (counts.hasError) error = true
                if (running && error) break
            }
        }
        val summary = reader.readSummary(memberId)
        if (summary?.displayRunning == true || summary?.awaitingEvent == true) running = true
        if (summary?.hasError == true) error = true
        if (running && error) break
    }
    return FoldedEnvironmentHints(running = running, error = error)
}
