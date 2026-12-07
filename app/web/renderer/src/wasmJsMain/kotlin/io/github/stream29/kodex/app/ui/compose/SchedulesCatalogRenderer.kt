package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.schedules.ScheduleItem
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.schedules.scheduleTriggerTimeLabel
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogContent
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import io.github.stream29.kodex.app.ui.UiAction

@Composable
internal fun ComposeSchedulesCatalog(
    viewModel: SchedulesCatalogViewModel,
    endInset: Dp,
    onFailure: (Throwable) -> Unit,
) {
    SchedulesCatalogContent(viewModel, onFailure) { state, actions ->
        var dialog by remember { mutableStateOf<ScheduleDialog?>(null) }
        Column(Modifier.fillMaxSize().padding(end = endInset)) {
            Text("Schedules", Modifier.padding(6.dp))
            UiAction(if (state.showArchived) "Hide archived" else "Show archived",
                onClick = { actions.showArchived(!state.showArchived) })
            state.loadError?.let {
                Text(it)
                UiAction("Retry", actions::refresh)
            }
            state.actionError?.let { Text(it) }
            LazyColumn(Modifier.weight(1f)) {
                if (state.loading) item { Text("Loading schedules…") }
                if (!state.loading && state.groups.isEmpty() && state.loadError == null) item { Text("No schedules") }
                for (environment in state.groups) {
                    item { Text(environment.environmentId.ifBlank { "Unbound environment" }) }
                    for (directory in environment.directories) {
                        item { Text(directory.cwd ?: "No directory", Modifier.padding(start = 8.dp)) }
                        for (session in directory.sessions) {
                            item {
                                Column(Modifier.padding(start = 16.dp)) {
                                    Row {
                                        UiAction(if (session.expanded) "▾" else "▸ (${session.scheduleCount})",
                                            onClick = { actions.toggleSession(session.ref) })
                                        if (session.running) RunningSpinner()
                                        UiAction(session.title, onClick = { actions.openSession(session.ref) })
                                    }
                                    Row {
                                        if (session.hasPendingAsk) Text("Awaiting reply")
                                        if (session.archived) Text("Archived")
                                        if (!session.environmentOnline) Text("Offline")
                                    }
                                    Row {
                                        UiAction("Rename", onClick = { actions.renameSession(session.ref) })
                                        UiAction(if (session.archived) "Unarchive" else "Archive",
                                            onClick = { actions.archiveSession(session.ref, !session.archived) })
                                        if (!session.running) UiAction("Delete", onClick = { actions.deleteSession(session.ref) })
                                    }
                                }
                            }
                            if (session.expanded) for (schedule in session.items) {
                                item(key = "schedule:${schedule.scheduleId}") {
                                    Column(Modifier.padding(start = 24.dp)) {
                                        UiAction(schedule.scheduleDisplayTitle(), onClick = { actions.openSession(session.ref) })
                                        Text("${schedule.periodLabel}   Next ${scheduleTriggerTimeLabel(schedule.nextTriggerAt)}")
                                        Row {
                                            UiAction("Edit…", onClick = { dialog = ScheduleDialog(session.ref, schedule, false) })
                                            UiAction("Delete…", onClick = { dialog = ScheduleDialog(session.ref, schedule, true) })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        dialog?.let { opening ->
            val session = state.groups.asSequence().flatMap { it.directories.asSequence() }
                .flatMap { it.sessions.asSequence() }.find { it.ref == opening.ref }
            val live = session?.items?.any { it.scheduleId == opening.item.scheduleId } == true
            val dismiss = { if (dialog === opening) dialog = null }
            LaunchedEffect(opening, live) { if (!live) dismiss() }
            if (live) {
                if (opening.deleting) DeleteScheduleDialog(opening.item, session.title, dismiss, actions::deleteSchedule)
                else EditScheduleDialog(opening.item, dismiss, actions::updateSchedule)
            }
        }
    }
}

private class ScheduleDialog(val ref: SessionRef, val item: ScheduleItem, val deleting: Boolean)
