@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.ScheduleSessionKey
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.schedules.openTargetLabel
import io.github.stream29.kodex.app.schedules.scheduleTriggerTimeLabel
import io.github.stream29.kodex.app.schedules.sessionLabel
import io.github.stream29.kodex.app.schedules.subagentLabel
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogContent
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import kotlin.time.Instant

@Composable
internal fun ComposeSchedulesCatalog(
    viewModel: SchedulesCatalogViewModel,
    endInset: Dp,
) {
    SchedulesCatalogContent(viewModel) { state, model ->
        val expansion = remember(model) { mutableStateMapOf<ScheduleSessionKey, Boolean>() }
        var options by remember(model) { mutableStateOf(false) }
        var dialog by remember(model) { mutableStateOf<ScheduleDialog?>(null) }
        val fallback = remember { FocusRequester() }
        val scope = rememberCoroutineScope()
        val restoration = remember(scope) { RowMenuFocusRestoration(scope) }
        val colors = MaterialTheme.colorScheme
        val focus = state.focus
        val filteredSession = focus?.session.takeIf { state.filterCurrentSessionOnly }
        val listState = remember(state.filterCurrentSessionOnly, filteredSession) { LazyListState() }
        Column(Modifier.fillMaxSize().background(colors.surfaceContainerLow)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp).padding(end = endInset),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Schedules", Modifier.weight(1f).padding(start = 4.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Box {
                    ToolWindowIconButton(
                        "Schedules options", ToolWindowIcon.Options, { options = true },
                        Modifier.focusRequester(fallback),
                    )
                    EditorDropdownMenu(options, { options = false }) {
                        DropdownMenuItem(
                            text = { Text("Refresh") }, enabled = !state.loading,
                            onClick = { options = false; model.refresh() },
                        )
                        DropdownMenuItem(
                            text = { Text("Current session only") },
                            modifier = Modifier.semantics { selected = state.filterCurrentSessionOnly },
                            trailingIcon = if (state.filterCurrentSessionOnly) {
                                { Icon(ToolWindowIcon.Check.vector, contentDescription = null) }
                            } else null,
                            onClick = {
                                options = false
                                model.setFilterCurrentSessionOnly(!state.filterCurrentSessionOnly)
                            },
                        )
                    }
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = listState,
                contentPadding = PaddingValues(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                state.loadError?.let { error -> item("load-error") { UiText(error, UiTextRole.Error) } }
                state.actionError?.let { error -> item("action-error") { UiText(error, UiTextRole.Error) } }
                if (state.groups.isEmpty() && state.loadError == null) {
                    val message = when {
                        state.loading -> "Loading schedules…"
                        state.filterCurrentSessionOnly && focus == null -> "Select a session to see its schedules."
                        state.filterCurrentSessionOnly -> "No schedules for the current session"
                        else -> "No schedules"
                    }
                    item {
                        Text(
                            message, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        )
                    }
                }
                state.groups.forEachIndexed { index, group ->
                    val id = group.key
                    val current = id == focus?.session
                    val expanded = expansion[id] ?: (index < 2 || current)
                    val title = group.sessionLabel()
                    item(key = id) {
                        ScheduleSessionHeader(group, title, expanded, current, endInset) {
                            expansion[id] = !expanded
                        }
                    }
                    if (expanded) {
                        items(group.items, key = { "schedule:${it.record.scheduleId}" }) { entry ->
                            ScheduleRow(
                                entry, entry.record.target == focus?.target, endInset, fallback, restoration,
                                onOpen = { model.openTarget(entry) },
                                onEdit = { dialog = ScheduleDialog.Edit(entry) },
                                onDelete = { dialog = ScheduleDialog.Delete(entry, title) },
                            )
                        }
                    }
                }
            }
        }
        val dismiss = { dialog = null }
        when (val opening = dialog) {
            is ScheduleDialog.Edit -> EditScheduleDialog(opening.entry.record, dismiss, model::updateSchedule)
            is ScheduleDialog.Delete -> DeleteScheduleDialog(opening.entry.record, opening.sessionTitle, dismiss, model::deleteSchedule)
            null -> Unit
        }
    }
}

@Composable
private fun ScheduleSessionHeader(
    group: ScheduleSessionGroup,
    title: String,
    expanded: Boolean,
    current: Boolean,
    endInset: Dp,
    onToggle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val count = group.items.size
    val next = group.items.firstOrNull()?.record?.triggerAt
    CompactTextButton(
        onToggle,
        Modifier.fillMaxWidth().padding(end = endInset).clip(RoundedCornerShape(8.dp)).semantics {
            heading()
            selected = current
            stateDescription = if (expanded) "Expanded" else "Collapsed"
        },
        colors = ButtonDefaults.textButtonColors(
            containerColor = if (current) colors.secondaryContainer else colors.surfaceContainer,
            contentColor = if (current) colors.onSecondaryContainer else colors.onSurface,
        ),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
    ) {
        Icon(
            (if (expanded) ToolWindowIcon.ChevronDown else ToolWindowIcon.ChevronRight).vector,
            contentDescription = null,
        )
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            ScheduleMetadata("$count ${if (count == 1) "schedule" else "schedules"}")
            if (next != null) ScheduleMetadata("Next: ${scheduleTimestamp(next)}")
        }
    }
}

@Composable
private fun ScheduleRow(
    entry: ManagedScheduleEntry,
    current: Boolean,
    endInset: Dp,
    fallback: FocusRequester,
    restoration: RowMenuFocusRestoration,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val record = entry.record
    val title = record.scheduleDisplayTitle()
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val anchor = remember { ScheduleRowAnchor() }
    var menu by remember { mutableStateOf<ScheduleMenuOpening?>(null) }
    var dialogOpened by remember { mutableStateOf(false) }
    DisposableEffect(anchor) { onDispose { anchor.bounds = null } }
    fun openMenu(point: Offset? = null): Boolean {
        val bounds = anchor.placedBounds ?: return false
        try { focus.requestFocus() } catch (_: IllegalStateException) { return false }
        dialogOpened = false
        menu = ScheduleMenuOpening(point?.let { anchor.windowOrigin + it - bounds.topLeft })
        return true
    }
    Row(
        Modifier.fillMaxWidth()
            .sidebarTreeGuides(depth = 1, color = colors.outline)
            .padding(start = SidebarLevel2Indent, end = endInset)
            .onGloballyPositioned {
                anchor.windowOrigin = it.localToWindow(Offset.Zero)
                anchor.bounds = it.boundsInWindow()
            }
            .onPointerEvent(PointerEventType.Press) {
                if (it.buttons.isSecondaryPressed) openMenu(it.changes.firstOrNull()?.position)
            }
            .onPreviewKeyEvent {
                it.type == KeyEventType.KeyDown &&
                    (it.key == Key.Menu || it.key == Key.F10 && it.isShiftPressed) && openMenu()
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompactTextButton(
            onOpen,
            Modifier.weight(1f).focusRequester(focus).semantics { selected = current },
            colors = if (current) {
                ButtonDefaults.textButtonColors(containerColor = colors.secondaryContainer, contentColor = colors.onSecondaryContainer)
            } else {
                ButtonDefaults.textButtonColors(contentColor = colors.onSurface)
            },
        ) {
            Column(Modifier.fillMaxWidth()) {
                Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                ScheduleMetadata(record.cron?.let { "Cron: $it" } ?: "One-shot")
                ScheduleMetadata(scheduleTimestamp(record.triggerAt))
                entry.subagentLabel()?.let { ScheduleMetadata(it) }
            }
        }
        ToolWindowIconButton("Options for $title", ToolWindowIcon.Options, { openMenu() }, size = 28.dp)
    }
    menu?.let { opening ->
        fun dismiss() { if (menu === opening) menu = null }
        val bounds = anchor.placedBounds
        val mayRestore = LocalSidebarFocusRestoreAllowed.current
        restoration.Track(opening, fallback, { !dialogOpened && mayRestore() }) { anchor.placedBounds != null }
        LaunchedEffect(opening, bounds != null) { if (bounds == null) dismiss() }
        if (bounds != null) CatalogMenuPopup(opening, bounds, opening.point, ::dismiss) { first ->
            fun run(opensDialog: Boolean = false, action: () -> Unit) {
                if (menu !== opening || anchor.placedBounds == null) return
                dialogOpened = opensDialog
                dismiss()
                action()
            }
            CompactTextButton({ run(action = onOpen) }, Modifier.fillMaxWidth().focusRequester(first)) {
                Text(entry.openTargetLabel(), Modifier.weight(1f))
            }
            CompactTextButton({ run(true, onEdit) }, Modifier.fillMaxWidth()) {
                Text("Edit…", Modifier.weight(1f))
            }
            CompactTextButton(
                { run(true, onDelete) }, Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
            ) {
                Text("Delete…", Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ScheduleMetadata(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun scheduleTimestamp(at: Instant): String = remember(at) { scheduleTriggerTimeLabel(at) }

private class ScheduleRowAnchor {
    var bounds by mutableStateOf<Rect?>(null)
    var windowOrigin = Offset.Zero
    val placedBounds: Rect? get() = bounds?.takeIf { it.width > 0 && it.height > 0 }
}

private class ScheduleMenuOpening(val point: Offset?)

private sealed interface ScheduleDialog {
    data class Edit(val entry: ManagedScheduleEntry) : ScheduleDialog
    data class Delete(val entry: ManagedScheduleEntry, val sessionTitle: String) : ScheduleDialog
}
