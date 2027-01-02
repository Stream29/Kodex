package io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog

import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.frontend.component.widgets.ui.canDelete
import io.github.stream29.kodex.frontend.component.widgets.ui.formatCopiedSessionId
import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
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
    onCopyId: ((text: String) -> Unit)?,
    onCollapse: (() -> Unit)?,
): Unit = key(viewModel) {
    val focused = rememberUpdatedState(focus)
    val failure = rememberUpdatedState(onFailure)
    val (state, environments) = remember(viewModel) {
        combine(viewModel.state, viewModel.environments) { currentState, currentEnvironments ->
            currentState to currentEnvironments
        }
    }.collectAsState(initial = viewModel.state.value to viewModel.environments.value).value
    LaunchedEffect(viewModel) { viewModel.observeGroups(snapshotFlow { focused.value }) { failure.value(it) } }
    SessionCatalogPanel(
        "Sessions", remember(state, focus, environments) { state.rows(focus, environments) },
        state.showArchived, viewModel::setShowArchived, renderer, onFailure, viewModel::open,
        onSetArchived = viewModel::setArchived,
        showScheduled = state.showScheduled, onShowScheduled = viewModel::setShowScheduled,
        onRename = viewModel::rename, onDelete = viewModel::requestDelete,
        onCopyId = onCopyId?.let(::sessionIdCopyAction),
        newSession = viewModel::requestNewSession,
        onToggleGroup = { viewModel.toggleGroup(it, focused.value) },
        onToggleEnvironment = { viewModel.toggleEnvironment(it, focused.value) },
        onLimit = { if (it.hiddenCount == null) viewModel.showLess(it.key) else viewModel.showMore(it.key) },
        onRetry = viewModel::refresh, onCollapse = onCollapse,
        currentShowArchived = { viewModel.state.value.showArchived },
        current = { row -> viewModel.state.value.let {
            it.isEnvironmentExpanded(row.environmentId, focused.value) && it.isDirectoryExpanded(row.key, focused.value) &&
                it.visibleEntries(row.key).any { entry -> entry.agentId == row.agentId }
        } },
    )
}

internal fun sessionIdCopyAction(copy: (text: String) -> Unit): (AgentId) -> Unit = { id ->
    copy(formatCopiedSessionId(id))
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
    onSetArchived: (suspend (AgentId, Boolean) -> Unit)?,
    showScheduled: Boolean,
    onShowScheduled: ((Boolean) -> Unit)?,
    onRename: (suspend (AgentId) -> Unit)?,
    onDelete: (suspend (AgentId) -> Unit)?,
    onCopyId: ((AgentId) -> Unit)?,
    newSession: (suspend (String?, String?) -> Unit)?,
    onToggleGroup: (SessionGroupKey) -> Unit,
    onToggleEnvironment: (String) -> Unit,
    onLimit: (SessionGroupRow.Limit) -> Unit,
    onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit,
    onIdleLimit: (SessionGroupRow.IdleLimit) -> Unit,
    onRetry: () -> Unit,
    onCollapse: (() -> Unit)?,
    currentShowArchived: () -> Boolean,
    current: (SessionGroupRow.Entry) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    val latestFailure = rememberUpdatedState(onFailure)
    val latestCopy by rememberUpdatedState(onCopyId)
    val latestShowArchived by rememberUpdatedState(currentShowArchived)
    val isCurrent by rememberUpdatedState(current)
    var menu by remember { mutableStateOf<SessionGroupMenu?>(null) }
    fun runCommand(command: suspend () -> Unit) {
        scope.launch { reportCommandFailure(latestFailure) { command() } }
    }
    renderer.Panel(
        rows, title, showArchived, showScheduled, onShowArchived, onShowScheduled,
        newSession?.let { action -> { runCommand { action(null, null) } } },
        onToggleGroup, { key -> runCommand { newSession?.invoke(key.environmentId, key.cwd) } },
        onLimit,
        { row -> runCommand { if (isCurrent(row)) { menu = null; onOpen(row.agentId) } } },
        { row, origin -> if (origin.isPlaced && isCurrent(row)) menu = SessionGroupMenu(row, origin) },
        onToggleEnvironment, { id -> runCommand { newSession?.invoke(id, null) } },
        onToggleTaskEnvironment, onIdleLimit, onRetry, onCollapse,
    )
    menu?.let { captured ->
        val row = rows.firstNotNullOfOrNull { (it as? SessionGroupRow.Entry)?.takeIf(captured::matches) }
        val valid = row != null && captured.origin.isPlaced
        fun dismiss(): Boolean {
            if (menu !== captured) return false
            menu = null
            return true
        }
        LaunchedEffect(captured, valid) { if (!valid) dismiss() }
        if (row != null && valid) {
            val reader = LocalAgentSummaryReader.current
            val archiveTarget = reader.readSummary(row.agentId).catalogArchiveTarget(showArchived)
            fun admit(accept: () -> Boolean = { true }): Boolean {
                if (menu !== captured) return false
                if (!captured.origin.isPlaced || !isCurrent(row)) {
                    dismiss()
                    return false
                }
                return accept() && dismiss()
            }
            fun consume(command: suspend (AgentId) -> Unit, accept: () -> Boolean = { true }) {
                if (!admit(accept)) return
                runCommand { if (isCurrent(row) && accept()) command(row.agentId) }
            }
            fun copyId() {
                if (!scope.isActive) return
                val copy = latestCopy
                if (copy == null) {
                    dismiss()
                    return
                }
                if (admit()) reportCommandFailure(latestFailure) { copy(row.agentId) }
            }
            renderer.ContextMenu(row, captured.origin, { dismiss() },
                onRename = onRename?.let { action -> { consume(action) } },
                onDelete = onDelete?.let { action -> { if (reader.canDelete(row.agentId)) consume(action) } },
                deleteEnabled = reader.canDelete(row.agentId),
                onCopyId = onCopyId?.let { ::copyId },
                onSetArchived = onSetArchived?.takeIf { archiveTarget != null }?.let { action ->
                    { id, archived ->
                        if (id == row.agentId && archived == archiveTarget) {
                            consume(command = { action(it, archived) }) {
                                reader.readSummary(id).catalogArchiveTarget(latestShowArchived()) == archived
                            }
                        }
                    }
                },
            )
        }
    }
}

private class SessionGroupMenu(val target: SessionGroupRow.Entry, val origin: SessionCatalogMenuOrigin) {
    fun matches(row: SessionGroupRow.Entry): Boolean =
        row.agentId == target.agentId && row.environmentId == target.environmentId &&
            row.taskStatus == target.taskStatus && (target.taskStatus != null || row.cwd == target.cwd)
}

private inline fun reportCommandFailure(latestFailure: State<(Throwable) -> Unit>, command: () -> Unit) {
    try { command() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (failure: Exception) { latestFailure.value(failure) }
}
