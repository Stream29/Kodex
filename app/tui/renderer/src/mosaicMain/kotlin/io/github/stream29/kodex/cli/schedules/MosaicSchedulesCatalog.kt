package io.github.stream29.kodex.cli.schedules

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxSize
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.padding
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.ScheduleSessionKey
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.schedules.openTargetLabel
import io.github.stream29.kodex.app.schedules.scheduleTriggerTimeLabel
import io.github.stream29.kodex.app.schedules.sessionLabel
import io.github.stream29.kodex.app.schedules.subagentLabel
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogContent
import io.github.stream29.kodex.cli.components.EllipsizedText
import io.github.stream29.kodex.cli.components.LazyColumn
import io.github.stream29.kodex.cli.components.LazyListState
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.TuiContextMenu
import io.github.stream29.kodex.cli.components.TuiInteractionStyle
import io.github.stream29.kodex.cli.components.TuiPopupAnchor
import io.github.stream29.kodex.cli.components.TuiPopupMenu
import io.github.stream29.kodex.cli.components.TuiPopupMenuItem
import io.github.stream29.kodex.cli.components.TuiPressable
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.cli.components.items
import io.github.stream29.kodex.cli.components.rememberLazyListState
import io.github.stream29.kodex.cli.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.cli.components.tuiInteractionTextStyle
import io.github.stream29.kodex.cli.components.tuiPopupAnchor
import io.github.stream29.kodex.cli.history.WrappedHistoryText
import kotlinx.datetime.TimeZone

@Composable
public actual fun BoxScope.rememberMosaicSchedulesCatalog(
    viewModel: SchedulesCatalogViewModel,
): MosaicSchedulesCatalogRenderer = key(viewModel) {
    val list = rememberLazyListState()
    remember(this) { SchedulesRenderer(this, viewModel, list) }
}

private class SchedulesRenderer(
    private val host: BoxScope,
    private val model: SchedulesCatalogViewModel,
    private val listState: LazyListState,
) : MosaicSchedulesCatalogRenderer {
    private val expansion = mutableStateMapOf<ScheduleSessionKey, Boolean>()
    private var overlay by mutableStateOf<CatalogOverlay?>(null)

    @Composable
    override fun Content(columns: Int) {
        if (columns <= 0) return
        SchedulesCatalogContent(model) { state, _ ->
            val colors = TuiTheme.colorScheme
            val optionsAnchor = rememberTuiPopupAnchor()
            val focus = state.focus
            val groups = state.groups
            Column(Modifier.fillMaxSize().background(colors.surfaceContainer)) {
                Row(Modifier.fillMaxWidth().height(1).background(colors.surfaceContainerHigh)) {
                    EllipsizedText(
                        "Schedules", Modifier.weight(1f), color = colors.onSurface,
                        textStyle = TuiTheme.typography.headline,
                    )
                    if (columns >= 4) {
                        TuiButton("…", Modifier.tuiPopupAnchor(optionsAnchor), color = colors.onSurface) {
                            if (optionsAnchor.isPlaced) overlay = CatalogOverlay.Options(optionsAnchor)
                        }
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState) {
                    state.loadError?.let { error ->
                        item("load-error") { WrappedHistoryText(error, color = colors.error) }
                    }
                    state.actionError?.let { error ->
                        item("action-error") { WrappedHistoryText(error, color = colors.error) }
                    }
                    if (groups.isEmpty() && state.loadError == null) item("status") {
                        val message = when {
                            state.loading -> "Loading schedules…"
                            !state.filterCurrentSessionOnly -> "No schedules"
                            focus == null -> "No current session"
                            else -> "No schedules in current session"
                        }
                        EllipsizedText(message, color = colors.onSurfaceVariant)
                    }
                    groups.forEachIndexed { index, group ->
                        val id = group.key
                        val current = id == focus?.session
                        val expanded = expansion[id] ?: (index < 2 || current)
                        item(id) {
                            GroupHeader(group, expanded, selected = current) { expansion[id] = !expanded }
                        }
                        if (expanded) items(group.items, key = { it.record.scheduleId }) { entry ->
                            ScheduleRow(
                                entry, columns,
                                selected = entry.record.target == focus?.target,
                                onOpen = { model.openTarget(entry) },
                                onMenu = { anchor, position ->
                                    val scheduleId = entry.record.scheduleId
                                    if (isEntryVisible(scheduleId, anchor)) {
                                        overlay = CatalogOverlay.EntryMenu(scheduleId, anchor, position)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun isEntryVisible(id: Long, anchor: TuiPopupAnchor): Boolean =
        anchor.isPlaced && listState.layoutInfo.visibleItemsInfo.any { it.key == id }

    @Composable
    override fun Overlays() {
        val opening = overlay ?: return
        fun dismiss() { if (overlay === opening) overlay = null }
        SchedulesCatalogContent(model) { state, _ ->
            key(opening) {
                with(host) {
                    when (opening) {
                        is CatalogOverlay.Options -> {
                            val valid = opening.anchor.isPlaced
                            LaunchedEffect(valid) { if (!valid) dismiss() }
                            if (valid) CatalogOptions(state, opening, ::dismiss)
                        }
                        is CatalogOverlay.EntryMenu -> {
                            val entry = state.groups.findEntry(opening.id)?.second
                            val valid = entry != null && isEntryVisible(opening.id, opening.anchor)
                            LaunchedEffect(valid) { if (!valid) dismiss() }
                            if (entry != null && valid) EntryMenu(opening, entry, ::dismiss)
                        }
                        is CatalogOverlay.Edit -> {
                            val liveEntry = state.groups.findEntry(opening.id)
                            LaunchedEffect(liveEntry != null) { if (liveEntry == null) dismiss() }
                            if (liveEntry != null) EditScheduleDialog(opening.entry.record, ::dismiss) { trigger, description ->
                                if (overlay === opening && model.state.value.groups.findEntry(opening.id) != null) {
                                    dismiss()
                                    model.updateSchedule(opening.id, trigger, description)
                                }
                            }
                        }
                        is CatalogOverlay.Delete -> {
                            val target = state.groups.findEntry(opening.id)
                            LaunchedEffect(target != null) { if (target == null) dismiss() }
                            if (target != null) DeleteScheduleDialog(target.first, target.second, ::dismiss) {
                                if (overlay === opening && model.state.value.groups.findEntry(opening.id) != null) {
                                    dismiss()
                                    model.deleteSchedule(opening.id)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun BoxScope.CatalogOptions(state: SchedulesCatalogState, opening: CatalogOverlay.Options, dismiss: () -> Unit) {
        TuiPopupMenu(true, dismiss, opening.anchor, backgroundColor = TuiTheme.colorScheme.surfaceContainer) {
            TuiPopupMenuItem("refresh", model::refresh, enabled = !state.loading) { Text("Refresh") }
            TuiPopupMenuItem("filter", onClick = {
                model.setFilterCurrentSessionOnly(!model.state.value.filterCurrentSessionOnly)
            }) {
                val mark = if (state.filterCurrentSessionOnly) "x" else " "
                Text("[$mark] Current session only")
            }
        }
    }

    @Composable
    private fun BoxScope.EntryMenu(opening: CatalogOverlay.EntryMenu, entry: ManagedScheduleEntry, dismiss: () -> Unit) {
        fun admit(action: (ManagedScheduleEntry) -> Unit) {
            if (overlay !== opening || !isEntryVisible(opening.id, opening.anchor)) return
            val latest = model.state.value.groups.findEntry(opening.id)?.second ?: return
            dismiss()
            action(latest)
        }
        TuiContextMenu(
            true, dismiss, opening.anchor, opening.clickPosition, backgroundColor = TuiTheme.colorScheme.surfaceContainer,
        ) {
            TuiPopupMenuItem("details", onClick = {}, enabled = false) {
                Text("Next: ${formatPopupTimestamp(entry.record.triggerAt, TimeZone.currentSystemDefault())}")
            }
            TuiPopupMenuItem("open", dismissOnClick = false, onClick = { admit(model::openTarget) }) {
                Text(entry.openTargetLabel())
            }
            TuiPopupMenuItem("edit", dismissOnClick = false, onClick = { admit { overlay = CatalogOverlay.Edit(it) } }) {
                Text("Edit")
            }
            TuiPopupMenuItem("delete", dismissOnClick = false, onClick = { admit { overlay = CatalogOverlay.Delete(opening.id) } }) {
                Text("Delete")
            }
        }
    }
}

@Composable
private fun GroupHeader(group: ScheduleSessionGroup, expanded: Boolean, selected: Boolean, onClick: () -> Unit) {
    val colors = TuiTheme.colorScheme
    val textColor = if (selected) colors.onSecondaryContainer else colors.onSurface
    TuiPressable(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().background(if (selected) colors.secondaryContainer else colors.surfaceContainerHigh),
    ) { _, hovered, pressed ->
        Column(Modifier.fillMaxWidth()) {
            EllipsizedText(
                "${if (expanded) "▾" else "▸"} (${group.items.size}) ${group.title().asSingleLine()}",
                color = textColor,
                textStyle = tuiInteractionTextStyle(
                    hovered = hovered, pressed = pressed, selected = selected,
                    idleTextStyle = TuiTheme.typography.title, interactionStyle = TuiInteractionStyle.PreserveColors,
                ),
            )
            group.items.firstOrNull()?.let {
                EllipsizedText(
                    "  Next: ${scheduleTriggerTimeLabel(it.record.triggerAt)}", color = textColor,
                    textStyle = TuiTheme.typography.supporting,
                )
            }
        }
    }
}

@Composable
private fun ScheduleRow(
    entry: ManagedScheduleEntry,
    columns: Int,
    selected: Boolean,
    onOpen: () -> Unit,
    onMenu: (TuiPopupAnchor, IntOffset?) -> Unit,
) {
    val colors = TuiTheme.colorScheme
    val rowAnchor = rememberTuiPopupAnchor()
    val buttonAnchor = rememberTuiPopupAnchor()
    val foreground = if (selected) colors.onSecondaryContainer else colors.onSurface
    val supporting = if (selected) foreground else colors.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().background(if (selected) colors.secondaryContainer else colors.surfaceContainer)
            .padding(left = if (columns >= 6) 2 else 0),
    ) {
        TuiPressable(
            modifier = Modifier.weight(1f).tuiPopupAnchor(rowAnchor),
            onClick = onOpen,
            onSecondaryClick = { onMenu(rowAnchor, it) },
        ) { _, hovered, pressed ->
            Column(Modifier.fillMaxWidth()) {
                EllipsizedText(
                    entry.title().asSingleLine(), color = foreground,
                    textStyle = tuiInteractionTextStyle(
                        hovered = hovered, pressed = pressed, selected = selected,
                        interactionStyle = TuiInteractionStyle.PreserveColors,
                    ),
                )
                EllipsizedText(
                    entry.record.cron?.let { "Cron: ${it.asSingleLine()}" } ?: "One-shot",
                    color = supporting, textStyle = TuiTheme.typography.supporting,
                )
                EllipsizedText(
                    scheduleTriggerTimeLabel(entry.record.triggerAt),
                    color = supporting, textStyle = TuiTheme.typography.supporting,
                )
                entry.subagentLabel()?.let {
                    EllipsizedText(
                        it, color = supporting, textStyle = TuiTheme.typography.supporting,
                    )
                }
            }
        }
        if (columns >= 8) {
            TuiButton("…", Modifier.tuiPopupAnchor(buttonAnchor), color = foreground) { onMenu(buttonAnchor, null) }
        }
    }
}

private fun List<ScheduleSessionGroup>.findEntry(id: Long): Pair<ScheduleSessionGroup, ManagedScheduleEntry>? {
    for (group in this) {
        group.items.firstOrNull { it.record.scheduleId == id }?.let { return group to it }
    }
    return null
}

internal fun ScheduleSessionGroup.title(): String = sessionLabel()
internal fun ManagedScheduleEntry.title(): String = record.description.ifBlank { "Schedule #${record.scheduleId}" }
internal fun String.asSingleLine(): String = replace('\r', '␍').replace('\n', '␊').replace('\t', '␉')

private sealed interface CatalogOverlay {
    class Options(val anchor: TuiPopupAnchor) : CatalogOverlay
    class EntryMenu(val id: Long, val anchor: TuiPopupAnchor, val clickPosition: IntOffset?) : CatalogOverlay
    class Edit(val entry: ManagedScheduleEntry) : CatalogOverlay {
        val id: Long get() = entry.record.scheduleId
    }
    class Delete(val id: Long) : CatalogOverlay
}
