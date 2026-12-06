package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupTarget
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsState
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.key
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

public actual fun sessionGroupRows(
    state: SessionGroupsState,
    focus: SessionGroupFocus?,
    environments: List<EnvironmentDescriptor>,
): List<SessionGroupRow> = state.rows(focus, environments)

@Composable
public actual fun SessionGroupsContent(
    viewModel: SessionGroupsViewModel,
    focus: SessionGroupFocus?,
    renderer: SessionGroupsRenderer,
    onNewSession: suspend () -> Unit,
    onNewInGroup: suspend (SessionGroupKey) -> Unit,
    onFailure: (Throwable) -> Unit,
    onNewInEnvironment: suspend (String) -> Unit,
) {
    key(viewModel) {
        val scope = rememberCoroutineScope()
        val focused = rememberUpdatedState(focus)
        val failure = rememberUpdatedState(onFailure)
        val requestNewSession = rememberUpdatedState(onNewSession)
        val requestNew = rememberUpdatedState(onNewInGroup)
        val requestNewInEnvironment = rememberUpdatedState(onNewInEnvironment)
        val state by viewModel.state.collectAsState()
        val environments by viewModel.environments.collectAsState()
        val delete by viewModel.deleteTarget.collectAsState()
        var menu by remember { mutableStateOf<SessionGroupMenu?>(null) }
        LaunchedEffect(viewModel) {
            viewModel.observeGroups(snapshotFlow { focused.value }) { failure.value(it) }
        }
        DisposableEffect(viewModel) {
            onDispose { viewModel.deleteTarget.value?.let(viewModel::dismissDelete) }
        }
        fun runCommand(command: suspend () -> Unit) {
            scope.launch {
                try {
                    command()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failure.value(error)
                }
            }
        }
        fun contains(row: SessionGroupRow.Entry): Boolean = viewModel.state.value.let {
            it.isExpanded(row.key, focused.value) && row.entry in it.visibleEntries(row.key)
        }
        renderer.Panel(
            rows = remember(state, focus, environments) { state.rows(focus, environments) },
            showArchivedDirectories = state.showArchivedDirectories,
            onToggleArchivedDirectories = viewModel::toggleArchivedDirectories,
            onNewSession = { runCommand { requestNewSession.value() } },
            onToggleGroup = { viewModel.toggleGroup(it, focused.value) },
            onNewInGroup = { groupKey ->
                runCommand {
                    if (viewModel.state.value.visibleGroups.orEmpty().any { it.key == groupKey }) {
                        requestNew.value(groupKey)
                    }
                }
            },
            onToggleArchived = viewModel::toggleArchived,
            onToggleLimit = viewModel::toggleLimit,
            onOpen = { row ->
                runCommand {
                    if (contains(row)) {
                        menu = null
                        viewModel.requestOpen(row.target())
                    }
                }
            },
            onContextMenu = { row, origin ->
                if (origin.isPlaced && contains(row)) menu = SessionGroupMenu(row, origin)
            },
            onToggleEnvironment = { envId -> viewModel.toggleEnvironment(envId, focused.value) },
            onToggleEnvironmentArchived = viewModel::toggleEnvironmentArchived,
            onNewInEnvironment = { envId ->
                runCommand {
                    if (envId.isNotBlank() && (envId in viewModel.state.value.sessionEnvironmentIds ||
                            viewModel.environments.value.any { it.environmentId.value == envId })
                    ) {
                        requestNewInEnvironment.value(envId)
                    }
                }
            },
        )
        menu?.let { captured ->
            val valid = state.isExpanded(captured.row.key, focus) &&
                captured.row.entry in state.visibleEntries(captured.row.key) && captured.origin.isPlaced
            fun dismiss() { if (menu === captured) menu = null }
            LaunchedEffect(captured, valid) { if (!valid) dismiss() }
            if (valid) {
                fun consume(command: (SessionGroupTarget) -> Unit) {
                    if (menu !== captured || !captured.origin.isPlaced || !contains(captured.row)) return
                    dismiss()
                    command(captured.row.target())
                }
                renderer.ContextMenu(
                    captured.row, captured.origin,
                    onDismiss = ::dismiss,
                    onRename = { consume { runCommand { viewModel.requestRename(it) } } },
                    onToggleArchived = { consume { runCommand { viewModel.requestArchive(it) } } },
                    onDelete = { consume { viewModel.requestDelete(it) } },
                )
            }
        }
        delete?.let { handle -> renderer.Delete(handle.viewModel) { viewModel.dismissDelete(handle) } }
    }
}

private class SessionGroupMenu(val row: SessionGroupRow.Entry, val origin: SessionCatalogMenuOrigin)

private fun SessionGroupRow.Entry.target() = SessionGroupTarget(key, entry)
