package io.github.stream29.kodex.app.schedules.view

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.ui.UiEditor
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.cli.settings.SubmitKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone

@Composable
public actual fun ScheduleMessageInput(message: String, enabled: Boolean, onChange: (String) -> Unit) {
    var cursor by remember { mutableIntStateOf(message.length) }
    UiEditor(
        text = message,
        cursorOffset = cursor.coerceIn(0, message.length),
        onChange = { text, offset ->
            cursor = offset
            onChange(text)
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
    environmentName: String?,
    deleteEnabled: Boolean,
    onCopyId: ((text: String, toast: String) -> Unit)?,
    onToggle: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
): ScheduleSessionMenu {
    val canDelete = !session.running && deleteEnabled
    return ScheduleSessionMenu(
        lines = buildList {
            add(session.title)
            add("Session #${session.rootAgentId.value}")
            val status = buildList {
                add("Scheduled")
                if (session.running) add("Running")
                if (session.hasPendingAsk) add("Awaiting reply")
                if (session.awaitingEvent) add("Awaiting event")
                if (session.hasError) add("Error")
                if (!session.environmentOnline) add("Offline")
            }
            add("Status: ${status.joinToString(", ")}")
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
                override fun toggleSession(rootAgentId: AgentId) = viewModel.toggleSession(rootAgentId)
                override fun openSession(rootAgentId: AgentId) = command { viewModel.open(rootAgentId) }
                override fun renameSession(rootAgentId: AgentId) = command { viewModel.rename(rootAgentId) }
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
                        onDelete = { deleteSession(id) },
                    )
                }
            }
        }
        render(viewModel.state.collectAsState().value, actions)
    }
}
