package io.github.stream29.kodex.app.schedules.view

import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.frontend.component.widgets.ui.canDelete
import io.github.stream29.kodex.frontend.component.widgets.ui.formatCopiedSessionId
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.ScheduleDialogIntent
import io.github.stream29.kodex.app.schedules.ScheduleDialogState
import io.github.stream29.kodex.app.schedules.ScheduleRootStatus
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.TextInputCursorState
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditor
import io.github.stream29.kodex.frontend.component.widgets.components.formatPopupTimestamp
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

@Composable
public actual fun ScheduleDialogActions(
    state: ScheduleDialogState,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
) {
    val deleting = state.intent == ScheduleDialogIntent.Delete
    UiActions {
        UiAction("Cancel", onDismiss, enabled = state.canDismiss, autoFocus = deleting)
        UiAction(
            label = when (state.intent) {
                ScheduleDialogIntent.Delete -> if (state.pending) "Deleting…" else "Delete"
                ScheduleDialogIntent.Edit -> if (state.pending) "Saving…" else "Save"
            },
            onClick = onSubmit,
            enabled = state.canSubmit,
            role = if (deleting) UiActionRole.Destructive else UiActionRole.Primary,
        )
    }
}

private const val TOGGLE = "toggle"
private const val COPY_ID = "copy-id"
private const val RENAME = "rename"
private const val DELETE = "delete"

private fun sessionMenuLines(
    session: ScheduleSessionGroup,
    summary: AgentSummary,
    offline: Boolean,
    environmentName: String?,
): List<String> = buildList {
    add(summary.displayTitle())
    add("Session #${session.rootAgentId.value}")
    val rootStatus = session.rootStatus
    val isRunning = rootStatus?.displayRunning ?: summary.displayRunning
    val isAwaitingReply = rootStatus?.awaitingUserReply ?: (summary.pendingReply == PendingReply.User)
    val isAwaitingEvent = rootStatus?.awaitingEvent ?: (summary.awaitingEvent == true)
    val hasError = rootStatus?.hasError ?: (summary.hasError == true)
    val status = buildList {
        add("Scheduled")
        if (isRunning == true) add("Running")
        if (isAwaitingReply) add("Awaiting reply")
        if (isAwaitingEvent) add("Awaiting event")
        if (hasError) add("Error")
        if (offline) add("Offline")
    }
    add("Status: ${status.joinToString(", ")}")
    add("Environment: ${environmentName?.takeIf(String::isNotBlank) ?: "Unknown"}")
    summary.cwd?.value?.path?.takeIf(String::isNotBlank)?.let { add("Directory: $it") }
    val zone = TimeZone.currentSystemDefault()
    summary.createdAt?.value?.let { add("Created at: ${formatPopupTimestamp(it, zone)}") }
    summary.updatedAt?.value?.let { add("Updated at: ${formatPopupTimestamp(it, zone)}") }
}

@Composable
public actual fun SchedulesCatalogContent(
    viewModel: SchedulesCatalogViewModel,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String) -> Unit)?,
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
                private fun renameSession(rootAgentId: AgentId) = command { viewModel.rename(rootAgentId) }
                private fun liveRootStatus(rootAgentId: AgentId): ScheduleRootStatus? =
                    viewModel.state.value.groups.asSequence()
                        .flatMap { it.sessions.asSequence() }
                        .firstOrNull { it.rootAgentId == rootAgentId }
                        ?.rootStatus

                private fun deleteSession(rootAgentId: AgentId) {
                    val summary = reader.readSummary(rootAgentId) ?: return
                    if (deleteEnabled(rootAgentId, summary, liveRootStatus(rootAgentId))) {
                        command { viewModel.requestDelete(rootAgentId) }
                    }
                }

                private fun deleteEnabled(
                    id: AgentId,
                    summary: AgentSummary,
                    rootStatus: ScheduleRootStatus?,
                ): Boolean {
                    if (rootStatus != null && (!rootStatus.liveConfirmed || rootStatus.displayRunning != false)) {
                        return false
                    }
                    return summary.isIdleForDeletion && reader.canDelete(id)
                }

                override fun sessionMenu(
                    session: ScheduleSessionGroup, summary: AgentSummary, environmentName: String?, offline: Boolean,
                ): ScheduleSessionMenu = ScheduleSessionMenu(
                    lines = sessionMenuLines(session, summary, offline, environmentName),
                    actions = listOf(
                        ScheduleSessionMenuAction(TOGGLE, if (session.expanded) "Collapse" else "Expand"),
                        ScheduleSessionMenuAction(COPY_ID, "Copy session ID", enabled = copy.value != null),
                        ScheduleSessionMenuAction(RENAME, "Rename"),
                        ScheduleSessionMenuAction(
                            DELETE,
                            "Delete",
                            enabled = deleteEnabled(session.rootAgentId, summary, session.rootStatus),
                            destructive = true,
                        ),
                    ),
                )

                override fun sessionCommand(rootAgentId: AgentId, key: String): (() -> Unit)? {
                    val summary = reader.readSummary(rootAgentId) ?: return null
                    return when (key) {
                        TOGGLE -> { { toggleSession(rootAgentId) } }
                        COPY_ID -> {
                            val port = copy.value ?: return null
                            { port(formatCopiedSessionId(rootAgentId)) }
                        }
                        RENAME -> { { renameSession(rootAgentId) } }
                        DELETE -> {
                            if (!deleteEnabled(rootAgentId, summary, liveRootStatus(rootAgentId))) return null
                            { deleteSession(rootAgentId) }
                        }
                        else -> null
                    }
                }
            }
        }
        render(viewModel.state.collectAsState().value, actions)
    }
}
