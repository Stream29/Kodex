package io.github.stream29.kodex.app.schedules.view

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone

public actual fun scheduleSessionMenu(
    session: ScheduleSessionGroup,
    environmentName: String?,
    deleteEnabled: Boolean,
    onCopyId: ((text: String, toast: String) -> Unit)?,
    onToggle: () -> Unit,
    onRename: () -> Unit,
    onSetCompletion: (AgentCompletionOutcome?) -> Unit,
    onDelete: () -> Unit,
): ScheduleSessionMenu {
    val canDelete = !session.running && deleteEnabled
    return ScheduleSessionMenu(
        lines = buildList {
            add(session.title)
            add("Index: ${session.rootAgentId.value}")
            add("Environment: ${environmentName?.takeIf(String::isNotBlank) ?: "Unknown"}")
            val zone = TimeZone.currentSystemDefault()
            session.createdAt?.let { add("Created at: ${formatPopupTimestamp(it, zone)}") }
            session.updatedAt?.let { add("Updated at: ${formatPopupTimestamp(it, zone)}") }
        },
        actions = buildList {
            add(ScheduleSessionMenuAction("toggle", if (session.expanded) "Collapse" else "Expand", onClick = onToggle))
            add(ScheduleSessionMenuAction("copy-id", "Copy session ID", enabled = onCopyId != null) {
                onCopyId?.invoke(session.rootAgentId.value.toString(), "Session ID copied")
            })
            add(ScheduleSessionMenuAction("rename", "Rename", onClick = onRename))
            if (session.completionStatus == null) {
                add(ScheduleSessionMenuAction("complete-success", "Complete as successful") {
                    onSetCompletion(AgentCompletionOutcome.Success)
                })
                add(ScheduleSessionMenuAction("complete-failure", "Complete as failed", destructive = true) {
                    onSetCompletion(AgentCompletionOutcome.Failure)
                })
            } else {
                add(ScheduleSessionMenuAction("reopen", "Reopen") { onSetCompletion(null) })
            }
            add(ScheduleSessionMenuAction("delete", "Delete", enabled = canDelete, destructive = true) {
                if (canDelete) onDelete()
            })
        },
    )
}

@Composable
public actual fun SchedulesCatalogContent(
    viewModel: SchedulesCatalogViewModel,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String, toast: String) -> Unit)?,
    deleteEnabled: (AgentId) -> Boolean,
    render: @Composable (SchedulesCatalogState, SchedulesCatalogActions) -> Unit,
) {
    key(viewModel) {
        val scope = rememberCoroutineScope()
        val report = rememberUpdatedState(onFailure)
        val copy = rememberUpdatedState(onCopyId)
        val canDelete = rememberUpdatedState(deleteEnabled)
        val actions = remember(viewModel) {
            object : SchedulesCatalogActions {
                private fun command(block: suspend () -> Unit) {
                    scope.launch {
                        try { block() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { report.value(failure) }
                    }
                }
                override fun refresh() = viewModel.refresh()
                override fun showArchived(enabled: Boolean) = viewModel.setShowArchived(enabled)
                override fun toggleSession(rootAgentId: AgentId) = viewModel.toggleSession(rootAgentId)
                override fun openSession(rootAgentId: AgentId) = command { viewModel.open(rootAgentId) }
                override fun renameSession(rootAgentId: AgentId) = command { viewModel.rename(rootAgentId) }
                override fun setCompletion(rootAgentId: AgentId, outcome: AgentCompletionOutcome?) =
                    command { viewModel.setCompletion(rootAgentId, outcome) }
                override fun deleteSession(rootAgentId: AgentId) {
                    if (canDelete.value(rootAgentId)) command { viewModel.requestDelete(rootAgentId) }
                }
                override fun sessionMenu(session: ScheduleSessionGroup, environmentName: String?): ScheduleSessionMenu {
                    val id = session.rootAgentId
                    return scheduleSessionMenu(
                        session, environmentName, canDelete.value(id),
                        onCopyId = copy.value?.let { { text, toast -> copy.value?.invoke(text, toast) } },
                        onToggle = { toggleSession(id) },
                        onRename = { renameSession(id) },
                        onSetCompletion = { setCompletion(id, it) },
                        onDelete = { deleteSession(id) },
                    )
                }
            }
        }
        render(viewModel.state.collectAsState().value, actions)
    }
}
