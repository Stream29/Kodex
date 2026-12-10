package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

public actual fun sessionGroupRows(
    state: SessionGroupsState, focus: SessionGroupFocus?, environments: List<EnvironmentDescriptor>,
): List<SessionGroupRow> = state.rows(focus, environments)

@Composable
public actual fun SessionGroupsContent(
    viewModel: SessionGroupsViewModel,
    focus: SessionGroupFocus?,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
): Unit = key(viewModel) {
    val focused = rememberUpdatedState(focus)
    val failure = rememberUpdatedState(onFailure)
    val state by viewModel.state.collectAsState()
    val environments by viewModel.environments.collectAsState()
    val acpClientNames = viewModel.acpClientNames?.collectAsState()?.value.orEmpty()
    LaunchedEffect(viewModel) { viewModel.observeGroups(snapshotFlow { focused.value }) { failure.value(it) } }
    SessionCatalogPanel(
        "Sessions", remember(state, focus, environments, acpClientNames) { state.rows(focus, environments, acpClientNames) },
        state.showArchived, state.showScheduled, viewModel::setShowArchived, viewModel::setShowScheduled,
        renderer, viewModel, onFailure, viewModel::requestNewSession,
        onToggleGroup = { viewModel.toggleGroup(it, focused.value) },
        onToggleEnvironment = { viewModel.toggleEnvironment(it, focused.value) },
        onToggleLimit = viewModel::toggleLimit,
        current = { row -> viewModel.state.value.let {
            it.isEnvironmentExpanded(row.environmentId, focused.value) && it.isDirectoryExpanded(row.key, focused.value) &&
                it.visibleEntries(row.key).any { entry -> entry.rootAgentId == row.entry.rootAgentId }
        } },
    )
}

@Composable
internal fun SessionCatalogPanel(
    title: String,
    rows: List<SessionGroupRow>,
    showArchived: Boolean,
    showScheduled: Boolean,
    onShowArchived: (Boolean) -> Unit,
    onShowScheduled: (Boolean) -> Unit,
    renderer: SessionGroupsRenderer,
    actions: SessionRowActions,
    onFailure: (Throwable) -> Unit,
    newSession: (suspend (String?, String?) -> Unit)? = null,
    onToggleGroup: (SessionGroupKey) -> Unit = {},
    onToggleEnvironment: (String) -> Unit = {},
    onToggleLimit: (SessionGroupKey) -> Unit = {},
    onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit = {},
    current: (SessionGroupRow.Entry) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    val latestFailure by rememberUpdatedState(onFailure)
    val isCurrent by rememberUpdatedState(current)
    var menu by remember { mutableStateOf<SessionGroupMenu?>(null) }
    fun runCommand(command: suspend () -> Unit) {
        scope.launch {
            try { command() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { latestFailure(failure) }
        }
    }
    renderer.Panel(
        rows, title, showArchived, showScheduled, onShowArchived, onShowScheduled,
        newSession?.let { action -> { runCommand { action(null, null) } } },
        onToggleGroup, { key -> runCommand { newSession?.invoke(key.environmentId, key.cwd) } },
        onToggleLimit,
        { row -> runCommand { if (isCurrent(row)) { menu = null; actions.open(row.entry.rootAgentId) } } },
        { row, origin -> if (origin.isPlaced && isCurrent(row)) menu = SessionGroupMenu(row, origin) },
        onToggleEnvironment, { id -> runCommand { newSession?.invoke(id, null) } },
        onToggleTaskEnvironment,
    )
    menu?.let { captured ->
        val row = rows.filterIsInstance<SessionGroupRow.Entry>().firstOrNull { it.entry.rootAgentId == captured.row.entry.rootAgentId }
        val valid = row != null && captured.origin.isPlaced
        fun dismiss() { if (menu === captured) menu = null }
        LaunchedEffect(captured, valid) { if (!valid) dismiss() }
        if (row != null && valid) {
            fun consume(command: suspend (AgentId) -> Unit) {
                if (menu !== captured || !captured.origin.isPlaced || !isCurrent(row)) return
                dismiss()
                runCommand { if (isCurrent(row)) command(row.entry.rootAgentId) }
            }
            renderer.ContextMenu(row, captured.origin, ::dismiss,
                onRename = { consume(actions::rename) },
                onToggleArchived = { consume { actions.setArchived(it, !row.entry.archived) } },
                onDelete = if (row.entry.running) null else ({ consume(actions::requestDelete) }),
            )
        }
    }
}

private class SessionGroupMenu(val row: SessionGroupRow.Entry, val origin: SessionCatalogMenuOrigin)
