package io.github.stream29.kodex.app.schedules.view

import io.github.stream29.kodex.app.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.app.ui.canDelete
import io.github.stream29.kodex.app.ui.formatCopiedIdToast
import io.github.stream29.kodex.app.ui.formatCopiedSessionId
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.ui.TextInputCursorState
import io.github.stream29.kodex.app.ui.UiEditor
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.cli.settings.SubmitKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone

@Composable
public actual fun ScheduleMessageInput(message: String, enabled: Boolean, onChange: (String) -> Unit) {
    val cursorState = remember { TextInputCursorState(message) }
    UiEditor(
        text = message,
        cursorOffset = cursorState.project(message, enabled),
        onChange = { text, offset ->
            if (cursorState.observe(text, offset)) onChange(text)
            null
        },
        onSubmit = { _, _ -> },
        label = "Message",
        enabled = enabled,
        multiline = true,
        maximumLines = 4,
        submitKey = SubmitKey.CtrlEnter,
    )
}

public actual fun scheduleSessionMenu(
    session: ScheduleSessionGroup,
    summary: AgentSummary,
    offline: Boolean,
    environmentName: String?,
    deleteEnabled: Boolean,
    onCopyId: ((text: String, toast: String) -> Unit)?,
    onToggle: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
): ScheduleSessionMenu {
    val canDelete = summary.displayRunning == false && deleteEnabled
    return ScheduleSessionMenu(
        lines = buildList {
            add(summary.displayTitle())
            add("Session #${session.rootAgentId.value}")
            val status = buildList {
                add("Scheduled")
                if (summary.displayRunning == true) add("Running")
                if (summary.hasPendingAsk == true) add("Awaiting reply")
                if (summary.awaitingEvent == true) add("Awaiting event")
                if (summary.hasError == true) add("Error")
                if (offline) add("Offline")
            }
            add("Status: ${status.joinToString(", ")}")
            add("Environment: ${environmentName?.takeIf(String::isNotBlank) ?: "Unknown"}")
            val zone = TimeZone.currentSystemDefault()
            summary.createdAt?.value?.let { add("Created at: ${formatPopupTimestamp(it, zone)}") }
            summary.updatedAt?.value?.let { add("Updated at: ${formatPopupTimestamp(it, zone)}") }
        },
        actions = buildList {
            add(ScheduleSessionMenuAction("toggle", if (session.expanded) "Collapse" else "Expand", onClick = onToggle))
            add(ScheduleSessionMenuAction("copy-id", "Copy session ID", enabled = onCopyId != null) {
                val text = formatCopiedSessionId(session.rootAgentId)
                onCopyId?.invoke(text, formatCopiedIdToast(text))
            })
            add(ScheduleSessionMenuAction("rename", "Rename", onClick = onRename))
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
    render: @Composable (SchedulesCatalogState, SchedulesCatalogActions) -> Unit,
) {
    key(viewModel) {
        val scope = rememberCoroutineScope()
        val report = rememberUpdatedState(onFailure)
        val copy = rememberUpdatedState(onCopyId)
        val reader = LocalAgentSummaryReader.current
        val actions = remember(viewModel, reader) {
            object : SchedulesCatalogActions {
                private fun command(block: suspend () -> Unit) {
                    scope.launch {
                        try { block() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { report.value(failure) }
                    }
                }
                override fun refresh() = viewModel.refresh()
                override fun toggleSession(rootAgentId: AgentId) = viewModel.toggleSession(rootAgentId)
                override fun openSession(rootAgentId: AgentId) = command { viewModel.open(rootAgentId) }
                override fun renameSession(rootAgentId: AgentId) = command { viewModel.rename(rootAgentId) }
                override fun deleteSession(rootAgentId: AgentId) {
                    if (reader.canDelete(rootAgentId)) command { viewModel.requestDelete(rootAgentId) }
                }
                override fun sessionMenu(session: ScheduleSessionGroup, summary: AgentSummary, environmentName: String?, offline: Boolean): ScheduleSessionMenu {
                    val id = session.rootAgentId
                    return scheduleSessionMenu(
                        session, summary, offline, environmentName, reader.canDelete(id),
                        onCopyId = copy.value?.let { { text, toast -> copy.value?.invoke(text, toast) } },
                        onToggle = { toggleSession(id) },
                        onRename = { renameSession(id) },
                        onDelete = { deleteSession(id) },
                    )
                }
            }
        }
        render(viewModel.state.collectAsState().value, actions)
    }
}
