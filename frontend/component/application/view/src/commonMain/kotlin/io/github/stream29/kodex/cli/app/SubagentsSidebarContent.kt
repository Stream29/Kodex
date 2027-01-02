package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentRow
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsObservationMode
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.pageControls
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.projectSubagentRows
import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.frontend.component.widgets.ui.formatCopiedAgentId
import io.github.stream29.kodex.frontend.component.widgets.components.formatPopupTimestamp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone

@Composable
public actual fun SubagentsSidebarContent(
    viewModel: SubagentsSidebarViewModel,
    renderer: SubagentsSidebarRenderer,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String) -> Unit)?,
    onCollapse: (() -> Unit)?,
): Unit = key(viewModel) {
    DisposableEffect(viewModel) {
        viewModel.setVisible(true)
        onDispose { viewModel.setVisible(false) }
    }
    val (state, target) = remember(viewModel) {
        combine(viewModel.state, viewModel.queryState) { currentState, currentTarget ->
            currentState to currentTarget
        }
    }.collectAsState(initial = viewModel.state.value to viewModel.queryState.value).value
    val reader = LocalAgentSummaryReader.current
    val ready = state as? SubagentsSidebarState.Ready
    val workspace = (reader as? ApplicationWorkspaceSnapshot)
        ?.takeIf { it.viewModel.subagentsSidebar === viewModel }
    val environmentsState = if (workspace != null && ready?.mode != SubagentsObservationMode.Manager) {
        workspace.environmentsState
    } else {
        viewModel.environments.collectAsState(initial = emptyList())
    }
    val rows by remember(ready, target, reader, environmentsState) {
        derivedStateOf(structuralEqualityPolicy<List<SubagentRow>>()) {
            if (ready == null) emptyList()
            else projectSubagentRows(ready, target, environmentsState.value, reader::readSummary)
        }
    }
    val controls = ready?.pageControls(target)
    val failure = state as? SubagentsSidebarState.Failed ?: ready?.failure
    val notice = when {
        state == SubagentsSidebarState.Draft -> "Open a session to see its subagents."
        failure != null || rows.isNotEmpty() -> null
        ready == null -> "Loading subagents…"
        ready.query != target && ready.refreshing -> "Loading subagents…"
        target.includeCompleted -> "No subagents"
        else -> "No active subagents"
    }
    val scope = rememberCoroutineScope()
    val reportFailure by rememberUpdatedState(onFailure)
    fun runCommand(command: suspend () -> Unit) {
        scope.launch {
            try {
                command()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                reportFailure(failure)
            }
        }
    }

    renderer.Sidebar(
        title = "Subagents",
        filterLabel = "Show completed",
        includeCompleted = target.includeCompleted,
        onIncludeCompleted = viewModel::setIncludeCompleted,
        onCollapse = onCollapse,
        notice = notice,
        failure = failure?.message,
        retry = failure?.let { SubagentSidebarAction("Retry", viewModel::retry) },
        source = ready,
        rows = rows,
        onOpen = { id ->
            if (ready != null) runCommand { viewModel.activate(ready, id) }
        },
        menu = resolve@{ (source, id) ->
            if (source !== ready || !viewModel.current(source, id)) return@resolve null
            val row = rows.firstOrNull { it.agentId == id } ?: return@resolve null
            val agentLabel = formatCopiedAgentId(id)
            SubagentMenu(
                row = row,
                fullTitle = with(row.title) { prefix + separator + protectedSuffix },
                agentLabel = agentLabel,
                details = row.menuDetails(),
                copy = onCopyId?.let { copy ->
                    SubagentSidebarAction("Copy agent ID") {
                        if (viewModel.current(source, id)) copy(agentLabel)
                    }
                },
                resume = if (row.canResume) {
                    SubagentSidebarAction("Resume") { runCommand { viewModel.resume(source, id) } }
                } else null,
            )
        },
        showMore = controls?.showMoreCount?.let { count ->
            SubagentSidebarAction("Show more ($count)", viewModel::showMoreCompleted)
        },
        showLess = if (controls?.showLess == true) {
            SubagentSidebarAction("Show less", viewModel::showLessCompleted)
        } else null,
    )
}

private fun SubagentRow.menuDetails(): List<String> = buildList {
    mainStatus?.let { add(it.name) }
    if (awaitingEvent) add("Awaiting event")
    if (pendingTools) add("Pending tools")
    if (awaitingParentReply) add("Awaiting parent reply")
    add("Environment: $environmentName")
    environmentIssue?.let { add(it.name) }
    directory?.let { add("Directory: $it") }
    val zone = TimeZone.currentSystemDefault()
    createdAt?.let { add("Created: ${formatPopupTimestamp(it, zone)}") }
    updatedAt?.let { add("Updated: ${formatPopupTimestamp(it, zone)}") }
}
