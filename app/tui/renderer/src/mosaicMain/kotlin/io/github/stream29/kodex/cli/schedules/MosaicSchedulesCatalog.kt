package io.github.stream29.kodex.cli.schedules

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.fillMaxSize
import com.jakewharton.mosaic.layout.padding
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.app.schedules.ScheduleItem
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.schedules.scheduleTriggerTimeLabel
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogContent
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import io.github.stream29.kodex.cli.components.LazyColumn
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.rememberLazyListState
import io.github.stream29.kodex.cli.components.rememberRunningIndicatorFrame

@Composable
public actual fun BoxScope.rememberMosaicSchedulesCatalog(
    viewModel: SchedulesCatalogViewModel,
    onFailure: (Throwable) -> Unit,
): MosaicSchedulesCatalogRenderer = key(viewModel) {
    val report = rememberUpdatedState(onFailure)
    remember(this) { SchedulesRenderer(this, viewModel) { report.value(it) } }
}

private class SchedulesRenderer(
    private val host: BoxScope,
    private val model: SchedulesCatalogViewModel,
    private val onFailure: (Throwable) -> Unit,
) : MosaicSchedulesCatalogRenderer {
    private var dialog by mutableStateOf<ScheduleDialog?>(null)

    @Composable
    override fun Content(columns: Int) {
        if (columns <= 0) return
        SchedulesCatalogContent(model, onFailure) { state, actions ->
            val running by rememberRunningIndicatorFrame(state.groups.any { env ->
                env.directories.any { directory -> directory.sessions.any { it.running } }
            })
            val list = rememberLazyListState()
            Column(Modifier.fillMaxSize()) {
                Text("Schedules", textStyle = TuiTheme.typography.headline)
                TuiButton(if (state.showArchived) "Hide archived" else "Show archived",
                    onClick = { actions.showArchived(!state.showArchived) })
                state.loadError?.let {
                    Text(it)
                    TuiButton("Retry", onClick = actions::refresh)
                }
                state.actionError?.let { Text(it) }
                LazyColumn(Modifier.weight(1f), state = list) {
                    if (state.loading) item { Text("Loading schedules…") }
                    if (!state.loading && state.groups.isEmpty() && state.loadError == null) item { Text("No schedules") }
                    for (environment in state.groups) {
                        item { Text(environment.environmentId.ifBlank { "Unbound environment" }) }
                        for (directory in environment.directories) {
                            item { Text(directory.cwd ?: "No directory", Modifier.padding(left = 1)) }
                            for (session in directory.sessions) {
                                item {
                                    Column(Modifier.padding(left = 2)) {
                                        Row {
                                            TuiButton(if (session.expanded) "▾" else "▸ (${session.scheduleCount})",
                                                onClick = { actions.toggleSession(session.ref) })
                                            TuiButton((if (session.running) "$running " else "") + session.title.asSingleLine(),
                                                onClick = { actions.openSession(session.ref) })
                                        }
                                        if (session.hasPendingAsk) Text("Awaiting reply")
                                        if (session.archived) Text("Archived")
                                        Row {
                                            TuiButton("Rename", onClick = { actions.renameSession(session.ref) })
                                            TuiButton(if (session.archived) "Unarchive" else "Archive",
                                                onClick = { actions.archiveSession(session.ref, !session.archived) })
                                            if (!session.running) TuiButton("Delete", onClick = { actions.deleteSession(session.ref) })
                                        }
                                    }
                                }
                                if (session.expanded) for (schedule in session.items) {
                                    item(key = "schedule:${schedule.scheduleId}") {
                                        Column(Modifier.padding(left = 3)) {
                                            TuiButton(schedule.title().asSingleLine(), onClick = { actions.openSession(session.ref) })
                                            Text("${schedule.periodLabel}   Next ${scheduleTriggerTimeLabel(schedule.nextTriggerAt)}")
                                            Row {
                                                TuiButton("Edit…", onClick = { dialog = ScheduleDialog(session.ref, schedule, false) })
                                                TuiButton("Delete…", onClick = { dialog = ScheduleDialog(session.ref, schedule, true) })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    override fun Overlays() {
        val opening = dialog ?: return
        SchedulesCatalogContent(model, onFailure) { state, actions ->
            val session = state.groups.asSequence().flatMap { it.directories.asSequence() }
                .flatMap { it.sessions.asSequence() }.find { it.ref == opening.ref }
            val live = session?.items?.any { it.scheduleId == opening.item.scheduleId } == true
            val dismiss = { if (dialog === opening) dialog = null }
            LaunchedEffect(opening, live) { if (!live) dismiss() }
            if (live) with(host) {
                if (opening.deleting) DeleteScheduleDialog(session, opening.item, dismiss) {
                    actions.deleteSchedule(opening.item.scheduleId)
                    dismiss()
                } else EditScheduleDialog(opening.item, dismiss) { trigger, description ->
                    actions.updateSchedule(opening.item.scheduleId, trigger, description)
                    dismiss()
                }
            }
        }
    }
}

private class ScheduleDialog(val ref: SessionRef, val item: ScheduleItem, val deleting: Boolean)

internal fun ScheduleItem.title(): String = description.ifBlank { "Schedule #$scheduleId" }
internal fun String.asSingleLine(): String = replace('\r', '␍').replace('\n', '␊').replace('\t', '␉')
