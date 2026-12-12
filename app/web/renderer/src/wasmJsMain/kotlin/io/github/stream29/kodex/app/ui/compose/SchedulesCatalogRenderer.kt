package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.*
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogActions
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogContent
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.ui.*
import kotlinx.coroutines.Deferred

@Composable
internal fun ComposeSchedulesCatalog(
    viewModel: SchedulesCatalogViewModel,
    endInset: Dp,
    onFailure: (Throwable) -> Unit,
    selected: AgentId? = null,
    environmentLabels: Map<String, String> = emptyMap(),
) = key(viewModel) {
    val collapsedEnvironments = remember { mutableStateMapOf<String, Unit>() }
    val collapsedDirectories = remember { mutableStateMapOf<SessionGroupKey, Unit>() }
    val fallback = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val restoration = remember(scope) { RowMenuFocusRestoration(scope) }
    var dialog by remember { mutableStateOf<ScheduleDialog?>(null) }

    SchedulesCatalogContent(viewModel, onFailure) { state, actions ->
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.surfaceContainerLow)) {
            SidebarCatalogHeader("Schedules", endInset) {
                SidebarFilterOptions("Schedules options", fallback, restoration,
                    listOf(SidebarFilter("Show archived", state.showArchived, actions::showArchived)))
            }
            if (state.loadError != null) {
                UiAction("Retry", actions::refresh)
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 4.dp, end = 4.dp + endInset, top = 4.dp, bottom = 4.dp),
            ) {
                state.loadError?.let { item(key = "load-error") { UiText(it, UiTextRole.Error) } }
                state.actionError?.takeIf { dialog == null }?.let {
                    item(key = "action-error") {
                        UiText(it, UiTextRole.Error)
                        UiAction("Dismiss error", viewModel::clearActionError)
                    }
                }
                if (state.loading) item { CatalogListNotice("Loading schedules…") }
                if (!state.loading && state.groups.isEmpty() && state.loadError == null) item { CatalogListNotice("No schedules") }
                for (environment in state.groups) {
                    val envId = environment.environmentId
                    val envExpanded = envId !in collapsedEnvironments
                    item(key = "env:$envId") {
                        val label = environmentLabels[envId]?.takeUnless(String::isBlank) ?: envId.ifBlank { "Unbound environment" }
                        ScheduleGroupHeading(label, envExpanded) {
                            if (envExpanded) collapsedEnvironments[envId] = Unit else collapsedEnvironments.remove(envId)
                        }
                    }
                    if (!envExpanded) continue
                    for (directory in environment.directories) {
                        val cwd = directory.cwd
                        val dirKey = SessionGroupKey(envId, cwd)
                        val dirExpanded = dirKey !in collapsedDirectories
                        item(key = "dir:${envId.length}:$envId:${cwd?.let { "path:$it" } ?: "unset"}") {
                            Box(Modifier.sidebarTreeGuides(1, colors.outline).padding(start = SidebarLevel2Indent)) {
                                ScheduleGroupHeading(sidebarDirectoryName(cwd), dirExpanded, directory = true, path = cwd) {
                                    if (dirExpanded) collapsedDirectories[dirKey] = Unit else collapsedDirectories.remove(dirKey)
                                }
                            }
                        }
                        if (!dirExpanded) continue
                        for (session in directory.sessions) {
                            item(key = "session:${session.rootAgentId}") {
                                Box(Modifier.sidebarTreeGuides(2, colors.outline).padding(start = SidebarLevel3Indent)) {
                                    ScheduleSessionRow(session, session.rootAgentId == selected, actions, fallback, restoration)
                                }
                            }
                            if (!session.expanded) continue
                            for (schedule in session.items) {
                                item(key = "schedule:${schedule.scheduleId}") {
                                    Box(Modifier.sidebarTreeGuides(3, colors.outline).padding(start = SidebarLevel4Indent)) {
                                        ScheduleChildRow(
                                            schedule, { actions.openSession(session.rootAgentId) }, fallback, restoration,
                                            edit = { dialog = ScheduleDialog(session.rootAgentId, session.title, schedule, false) },
                                            delete = { dialog = ScheduleDialog(session.rootAgentId, session.title, schedule, true) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        dialog?.let { opening -> key(opening) {
            val session = state.groups.asSequence().flatMap { it.directories.asSequence() }
                .flatMap { it.sessions.asSequence() }.find { it.rootAgentId == opening.rootAgentId }
            val live = session?.items?.any { it.scheduleId == opening.item.scheduleId } == true
            var receipt by remember { mutableStateOf<Deferred<String?>?>(null) }
            var error by remember { mutableStateOf<String?>(null) }
            val dismiss = { if (dialog === opening && receipt == null) dialog = null }
            LaunchedEffect(live, receipt, error) {
                if (!live && receipt == null && error == null) dismiss()
            }
            receipt?.let { request -> LaunchedEffect(request) {
                error = request.await()
                receipt = null
                if (error == null) dismiss()
            } }
            if (live || receipt != null || error != null) {
                ScheduleMutationDialog(opening, receipt != null, error, live, dismiss) { mutation ->
                    if (dialog === opening && receipt == null) {
                        error = null
                        receipt = viewModel.submitScheduleMutation(opening.rootAgentId, opening.item.scheduleId, mutation)
                    }
                }
            }
        } }
    }
}

@Composable
private fun ScheduleGroupHeading(
    label: String, expanded: Boolean, directory: Boolean = false, path: String? = null, onToggle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    CompactTextButton(
        onToggle, Modifier.fillMaxWidth().semantics {
            heading()
            if (path != null) contentDescription = path
            stateDescription = if (expanded) "Expanded" else "Collapsed"
        }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
    ) {
        Icon(disclosureIcon(expanded).vector, contentDescription = null, tint = colors.onSurfaceVariant)
        if (directory) FolderVectorIcon(colors.onSurfaceVariant)
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurface,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (path != null && path != label) Text(
                path, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ScheduleSessionRow(
    session: ScheduleSessionGroup, selected: Boolean, actions: SchedulesCatalogActions,
    fallback: FocusRequester, restoration: RowMenuFocusRestoration,
) {
    var menu by remember { mutableStateOf<ComposeCatalogOrigin?>(null) }
    val toggle = { actions.toggleSession(session.rootAgentId) }
    val toggleLabel = if (session.expanded) "Collapse schedules" else "Expand schedules"
    SidebarMenuRow(
        title = session.title, identity = session.rootAgentId, fallback = fallback, selected = selected,
        onOpen = { actions.openSession(session.rootAgentId) }, onMenu = { menu = it },
        leading = {
            ToolWindowIconButton("$toggleLabel for ${session.title}", disclosureIcon(session.expanded), toggle, size = 22.dp)
        },
    ) {
        val count = session.scheduleCount
        SidebarSessionTitle(session.title, session.running, if (!session.expanded) "$count" else null)
        SidebarSessionStatus(session.hasPendingAsk, session.archived, offline = !session.environmentOnline,
            modifier = Modifier.fillMaxWidth(), alignment = Alignment.End)
    }
    ScheduleRowMenu(menu, restoration, { menu = null }) { first, run ->
        SidebarMenuAction(toggleLabel, { run(toggle) }, first)
        SessionMenuActions(session.archived, null, { run { actions.renameSession(session.rootAgentId) } },
            { run { actions.archiveSession(session.rootAgentId, !session.archived) } },
            if (session.running) null else { { run { actions.deleteSession(session.rootAgentId) } } })
    }
}

@Composable
private fun ScheduleChildRow(
    item: ScheduleItem, onOpen: () -> Unit, fallback: FocusRequester, restoration: RowMenuFocusRestoration,
    edit: () -> Unit, delete: () -> Unit,
) {
    var menu by remember { mutableStateOf<ComposeCatalogOrigin?>(null) }
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodySmall
    SidebarMenuRow(item.scheduleDisplayTitle(), item.scheduleId, fallback, onOpen, onMenu = { menu = it }) {
        Text(item.scheduleDisplayTitle(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(ToolWindowIcon.Schedules.vector, contentDescription = null,
                modifier = Modifier.size(14.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(3.dp))
            Text(item.periodLabel, Modifier.weight(1f), color = colors.onSurfaceVariant, style = style,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(scheduleTriggerTimeLabel(item.nextTriggerAt),
                Modifier.weight(1f).padding(start = 4.dp), color = colors.onSurfaceVariant,
                style = style.copy(fontFeatureSettings = "tnum"), textAlign = TextAlign.End, maxLines = 2,
                overflow = TextOverflow.Ellipsis)
        }
    }
    ScheduleRowMenu(menu, restoration, { menu = null }) { first, run ->
        SidebarMenuAction("Edit…", { run(edit) }, first)
        SidebarMenuAction("Delete…", { run(delete) }, destructive = true)
    }
}

@Composable
private fun ScheduleRowMenu(
    origin: ComposeCatalogOrigin?, restoration: RowMenuFocusRestoration, onDismiss: () -> Unit,
    content: @Composable (FocusRequester, (() -> Unit) -> Unit) -> Unit,
) {
    if (origin == null) return
    val valid = origin.isPlaced
    restoration.Track(origin, origin.fallback, LocalSidebarFocusRestoreAllowed.current) { origin.isPlaced }
    LaunchedEffect(origin, valid) { if (!valid) onDismiss() }
    if (!valid) return
    var available by remember(origin) { mutableStateOf(true) }
    DisposableEffect(origin) { onDispose { available = false } }
    fun admit(command: () -> Unit) {
        if (available && origin.isPlaced) {
            available = false
            onDismiss()
            command()
        }
    }
    CatalogMenuPopup(origin, checkNotNull(origin.bounds), origin.point, { admit {} }) { first ->
        content(first, ::admit)
    }
}

private fun disclosureIcon(expanded: Boolean) = if (expanded) ToolWindowIcon.ChevronDown else ToolWindowIcon.ChevronRight

private class ScheduleDialog(val rootAgentId: AgentId, val sessionTitle: String, val item: ScheduleItem, val deleting: Boolean)

@Composable
private fun ScheduleMutationDialog(
    opening: ScheduleDialog, pending: Boolean, actionError: String?, live: Boolean,
    onDismiss: () -> Unit, onSubmit: (ScheduleMutation) -> Unit,
) {
    var draft by remember { mutableStateOf(ScheduleEditDraft.from(opening.item)) }
    val (changes, validationError) = remember(draft) {
        if (opening.deleting) null to null else try {
            draft.changesFrom(opening.item) to null
        } catch (failure: IllegalArgumentException) {
            null to (failure.message ?: failure.toString())
        }
    }
    val canSubmit = live && !pending && (opening.deleting || changes?.changed == true)
    val commit = {
        if (canSubmit) {
            onSubmit(if (opening.deleting) ScheduleMutation.Delete else {
                val edit = checkNotNull(changes)
                ScheduleMutation.Edit(edit.trigger, edit.description)
            })
        }
    }
    ApplicationDialog(if (opening.deleting) "Delete schedule" else "Edit schedule", onDismiss) {
        if (opening.deleting) {
            UiText("Delete “${opening.item.scheduleDisplayTitle()}” from ${opening.sessionTitle}?")
        } else {
            UiTextInput(draft.description, { draft = draft.copy(description = it) }, "Description", autoFocus = true, enabled = !pending)
            UiText("Trigger")
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mode in ScheduleEditMode.entries) FilterChip(
                    selected = draft.mode == mode, enabled = !pending, onClick = { draft = draft.copy(mode = mode) },
                    label = { Text(when (mode) {
                        ScheduleEditMode.At -> "One-shot at"
                        ScheduleEditMode.DelaySeconds -> "Delay seconds"
                        ScheduleEditMode.Cron -> "Cron"
                    }) },
                )
            }
            when (draft.mode) {
                ScheduleEditMode.At ->
                    UiTextInput(draft.at, { draft = draft.copy(at = it) }, "Trigger instant", onSubmit = commit, enabled = !pending)
                ScheduleEditMode.DelaySeconds ->
                    UiTextInput(draft.delaySeconds, { draft = draft.copy(delaySeconds = it) }, "Delay in seconds", onSubmit = commit, enabled = !pending)
                ScheduleEditMode.Cron -> {
                    UiTextInput(draft.cron, { draft = draft.copy(cron = it) }, "Cron expression", onSubmit = commit, enabled = !pending)
                    UiText("A five-field cron expression, evaluated in the backend time zone.", UiTextRole.Supporting)
                }
            }
        }
        validationError?.let { UiText(it, UiTextRole.Error) }
        actionError?.let { UiText(it, UiTextRole.Error) }
        UiActions {
            UiAction("Cancel", onDismiss, enabled = !pending, autoFocus = opening.deleting)
            UiAction(
                if (opening.deleting) { if (pending) "Deleting…" else "Delete" } else { if (pending) "Saving…" else "Save" },
                commit, enabled = canSubmit, role = if (opening.deleting) UiActionRole.Destructive else UiActionRole.Primary,
            )
        }
    }
}
