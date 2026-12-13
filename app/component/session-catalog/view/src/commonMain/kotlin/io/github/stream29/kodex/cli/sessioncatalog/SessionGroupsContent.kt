package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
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
    onCopyId: ((AgentId) -> Unit)?,
    onCollapse: (() -> Unit)?,
): Unit = key(viewModel) {
    val focused = rememberUpdatedState(focus)
    val failure = rememberUpdatedState(onFailure)
    val state by viewModel.state.collectAsState()
    val environments by viewModel.environments.collectAsState()
    LaunchedEffect(viewModel) { viewModel.observeGroups(snapshotFlow { focused.value }) { failure.value(it) } }
    SessionCatalogPanel(
        "Sessions", remember(state, focus, environments) { state.rows(focus, environments) },
        state.showArchived, viewModel::setShowArchived, renderer, onFailure, viewModel::open,
        onSetCompletion = null,
        onSetArchived = viewModel::setArchived,
        showScheduled = state.showScheduled, onShowScheduled = viewModel::setShowScheduled,
        onRename = viewModel::rename, onDelete = viewModel::requestDelete, onCopyId = onCopyId,
        newSession = viewModel::requestNewSession,
        onToggleGroup = { viewModel.toggleGroup(it, focused.value) },
        onToggleEnvironment = { viewModel.toggleEnvironment(it, focused.value) },
        onLimit = { if (it.hiddenCount == null) viewModel.showLess(it.key) else viewModel.showMore(it.key) },
        onRetry = viewModel::refresh, onCollapse = onCollapse,
        current = { row -> viewModel.state.value.let {
            it.isEnvironmentExpanded(row.environmentId, focused.value) && it.isDirectoryExpanded(row.key, focused.value) &&
                it.visibleEntries(row.key).any { entry -> entry.rootAgentId == row.entry.rootAgentId }
        } },
    )
}

@Composable
public actual fun SessionCatalogPanel(
    title: String,
    rows: List<SessionGroupRow>,
    showArchived: Boolean,
    onShowArchived: (Boolean) -> Unit,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onOpen: suspend (AgentId) -> Unit,
    onSetCompletion: (suspend (AgentId, AgentCompletionOutcome?) -> Unit)?,
    showArchivedLabel: String,
    onSetArchived: (suspend (AgentId, Boolean) -> Unit)?,
    showScheduled: Boolean,
    onShowScheduled: ((Boolean) -> Unit)?,
    onRename: (suspend (AgentId) -> Unit)?,
    onDelete: (suspend (AgentId) -> Unit)?,
    onCopyId: ((AgentId) -> Unit)?,
    copyIdLabel: String,
    newSession: (suspend (String?, String?) -> Unit)?,
    onToggleGroup: (SessionGroupKey) -> Unit,
    onToggleEnvironment: (String) -> Unit,
    onLimit: (SessionGroupRow.Limit) -> Unit,
    onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit,
    onIdleLimit: (SessionGroupRow.IdleLimit) -> Unit,
    onRetry: () -> Unit,
    onCollapse: (() -> Unit)?,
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
        rows, title, showArchived, showArchivedLabel, showScheduled, onShowArchived, onShowScheduled,
        newSession?.let { action -> { runCommand { action(null, null) } } },
        onToggleGroup, { key -> runCommand { newSession?.invoke(key.environmentId, key.cwd) } },
        onLimit,
        { row -> runCommand { if (isCurrent(row)) { menu = null; onOpen(row.entry.rootAgentId) } } },
        { row, origin -> if (origin.isPlaced && isCurrent(row)) menu = SessionGroupMenu(row.entry.rootAgentId, origin) },
        onToggleEnvironment, { id -> runCommand { newSession?.invoke(id, null) } },
        onToggleTaskEnvironment, onIdleLimit, onRetry, onCollapse,
    )
    menu?.let { captured ->
        val row = rows.firstNotNullOfOrNull { (it as? SessionGroupRow.Entry)?.takeIf { row -> row.entry.rootAgentId == captured.id } }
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
                onRename = onRename?.let { action -> { consume(action) } },
                onDelete = onDelete?.let { action -> { if (canDeleteSession(row.entry.running)) consume(action) } },
                deleteEnabled = canDeleteSession(row.entry.running),
                onCopyId = onCopyId?.let { copy -> { id -> if (id == row.entry.rootAgentId) consume { copy(it) } } },
                copyIdLabel = copyIdLabel,
                onSetArchived = onSetArchived?.let { action ->
                    { id, archived -> if (id == row.entry.rootAgentId) consume { action(it, archived) } }
                },
                onSetCompletion = onSetCompletion?.let { action ->
                    { id, outcome -> if (id == row.entry.rootAgentId) consume { action(it, outcome) } }
                },
            )
        }
    }
}

private class SessionGroupMenu(val id: AgentId, val origin: SessionCatalogMenuOrigin)
