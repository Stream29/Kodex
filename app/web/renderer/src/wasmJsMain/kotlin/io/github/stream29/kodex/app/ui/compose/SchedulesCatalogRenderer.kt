package io.github.stream29.kodex.app.ui.compose

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.*
import io.github.stream29.kodex.app.schedules.view.ScheduleDialogHost
import io.github.stream29.kodex.app.schedules.view.ScheduleMessageInput
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogActions
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogContent
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.web.renderer.ui.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*

@Composable
internal fun ComposeSchedulesCatalog(
    viewModel: SchedulesCatalogViewModel,
    endInset: Dp,
    onFailure: (Throwable) -> Unit,
    selected: AgentId? = null,
    environments: List<EnvironmentDescriptor> = emptyList(),
    onCopyId: ((String) -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
) = key(viewModel) {
    val inventory = remember(environments) { environments.associateBy { it.environmentId.value } }
    val collapsedEnvironments = remember { mutableStateMapOf<String, Unit>() }
    val collapsedDirectories = remember { mutableStateMapOf<SessionGroupKey, Unit>() }
    val fallback = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val restoration = remember(scope) { RowMenuFocusRestoration(scope) }
    var dialog by remember { mutableStateOf<ScheduleDialogHandle?>(null) }
    val mayRestore = LocalSidebarFocusRestoreAllowed.current

    SchedulesCatalogContent(viewModel, onFailure, onCopyId) { state, actions ->
        val colors = MaterialTheme.colorScheme
        CompositionLocalProvider(LocalSidebarFocusRestoreAllowed provides { dialog == null && mayRestore() }) {
        Column(Modifier.fillMaxSize().background(colors.surfaceContainerLow)) {
            SidebarCatalogHeader("Schedules", endInset) {
                if (onCollapse != null) {
                    ToolWindowIconButton("Collapse left sidebar", ToolWindowIcon.Collapse, onCollapse)
                }
            }
            if (state.loadError != null) {
                UiAction("Retry", actions::refresh)
            }
            val list = rememberLazyListState()
            val clock = rememberCatalogClock(list)
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = list,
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
                    val environmentName = inventory[envId]?.displayName?.takeUnless(String::isBlank) ?: "Unknown"
                    val envExpanded = envId !in collapsedEnvironments
                    item(key = "env:$envId") {
                        ScheduleGroupHeading(environmentName, envExpanded) {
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
                            val rowKey = "session:${session.rootAgentId}"
                            item(key = rowKey) {
                                Box(Modifier.sidebarTreeGuides(2, colors.outline).padding(start = SidebarLevel3Indent)) {
                                    ScheduleSessionRow(session, session.rootAgentId == selected, actions, fallback, restoration,
                                        environmentName, inventory[envId]?.status, clock, rowKey)
                                }
                            }
                            if (!session.expanded) continue
                            for (schedule in session.items) {
                                item(key = "schedule:${schedule.scheduleId}") {
                                    Box(Modifier.sidebarTreeGuides(3, colors.outline).padding(start = SidebarLevel4Indent)) {
                                        ScheduleChildRow(
                                            schedule, { actions.openSession(session.rootAgentId) }, fallback, restoration,
                                            edit = {
                                                dialog = createScheduleDialogHandle(
                                                    viewModel,
                                                    session.rootAgentId,
                                                    schedule,
                                                    ScheduleDialogIntent.Edit,
                                                )
                                            },
                                            toggle = {
                                                viewModel.submitScheduleMutation(
                                                    session.rootAgentId, schedule.scheduleId, schedule.toggleMutation(),
                                                )
                                            },
                                            delete = {
                                                dialog = createScheduleDialogHandle(
                                                    viewModel,
                                                    session.rootAgentId,
                                                    schedule,
                                                    ScheduleDialogIntent.Delete,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        }
        dialog?.let { handle ->
            ScheduleDialogHost(
                handle = handle,
                catalogState = state,
                onClosed = { if (dialog === handle) dialog = null },
            ) { dialogState, onDismiss ->
                ScheduleMutationDialog(handle, dialogState, onDismiss)
            }
        }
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
    fallback: FocusRequester, restoration: RowMenuFocusRestoration, environmentName: String, status: EnvironmentStatus?,
    clock: CatalogClock, rowKey: String,
) {
    val reader = LocalAgentSummaryReader.current
    val summary = reader.readSummary(session.rootAgentId) ?: return
    val offline = status?.let { it != EnvironmentStatus.Online } ?: (summary.online == false)
    var menu by remember(session.rootAgentId) { mutableStateOf<ComposeCatalogOrigin?>(null) }
    val toggle = { actions.toggleSession(session.rootAgentId) }
    val toggleLabel = if (session.expanded) "Collapse schedules" else "Expand schedules"
    SidebarMenuRow(
        title = summary.displayTitle(), identity = session.rootAgentId, fallback = fallback, selected = selected,
        onOpen = { actions.openSession(session.rootAgentId) }, onMenu = { menu = it },
        semantics = {
            stateDescription = listOfNotNull(
                "Running".takeIf { summary.displayRunning == true },
                "Awaiting reply".takeIf { summary.pendingReply == PendingReply.User },
                "Error".takeIf { summary.hasError == true },
                "Offline".takeIf { offline },
            ).joinToString("; ")
        },
        leading = {
            ToolWindowIconButton("$toggleLabel for ${summary.displayTitle()}", disclosureIcon(session.expanded), toggle, size = 22.dp)
        },
    ) {
        val time = clock.sidebarRelativeTime(summary, rowKey)
        val count = session.scheduleCount.takeUnless { session.expanded }?.toString()
        SidebarSessionTitle(summary.displayTitle(), summary.displayRunning == true, listOfNotNull(count, time).joinToString("  ").takeIf { it.isNotEmpty() })
        SidebarSessionStatus(
            awaitingReply = summary.pendingReply == PendingReply.User,
            archived = false,
            error = summary.hasError == true,
            offline = offline,
            modifier = Modifier.fillMaxWidth(),
            alignment = Alignment.End,
        )
    }
    menu?.let { opening ->
        val projection = actions.sessionMenu(session, summary, environmentName, offline)
        key(opening) {
            ScheduleRowMenu(opening, restoration, { if (menu === opening) menu = null },
                projection.actions.filter { it.enabled }.map { it.key }) { focus, admit ->
                projection.lines.forEachIndexed { index, line ->
                    UiText(line, if (index == 0) UiTextRole.Title else UiTextRole.Supporting)
                }
                projection.actions.forEach { action ->
                    key(action.key) {
                        SidebarMenuAction(action.label, {
                            if (menu === opening && opening.isPlaced) {
                                actions.sessionCommand(session.rootAgentId, action.key)?.let(admit)
                            }
                        }, focus(action.key), action.destructive, action.enabled)
                    }
                }
            }
        }
    }
}

@Composable
private fun ScheduleChildRow(
    item: ScheduleItem, onOpen: () -> Unit, fallback: FocusRequester, restoration: RowMenuFocusRestoration,
    edit: () -> Unit, toggle: () -> Unit, delete: () -> Unit,
) {
    var menu by remember { mutableStateOf<ComposeCatalogOrigin?>(null) }
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodySmall
    SidebarMenuRow(item.scheduleDisplayTitle(), item.scheduleId, fallback, onOpen, onMenu = { menu = it }) {
        Text(item.scheduleDisplayTitle(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
        Text(item.message.trimStart(), style = style, color = colors.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(ToolWindowIcon.Schedules.vector, contentDescription = null,
                modifier = Modifier.size(14.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(3.dp))
            Text(item.periodLabel, Modifier.weight(1f), color = colors.onSurfaceVariant, style = style)
        }
        Text(scheduleTriggerTimeLabel(item), color = if (item.enabled) colors.onSurfaceVariant else colors.tertiary,
            fontWeight = if (item.enabled) FontWeight.Normal else FontWeight.SemiBold,
            style = style.copy(fontFeatureSettings = "tnum"))
    }
    menu?.let { opening ->
        ScheduleRowMenu(opening, restoration, { if (menu === opening) menu = null },
            listOf("edit", "toggle", "delete")) { focus, run ->
            SidebarMenuAction("Edit…", { run(edit) }, focus("edit"))
            SidebarMenuAction(item.toggleLabel, { run(toggle) }, focus("toggle"))
            SidebarMenuAction("Delete…", { run(delete) }, focus("delete"), destructive = true)
        }
    }
}

@Composable
private fun ScheduleRowMenu(
    origin: ComposeCatalogOrigin, restoration: RowMenuFocusRestoration, onDismiss: () -> Unit,
    enabledKeys: List<String>,
    content: @Composable ((String) -> Modifier, (() -> Unit) -> Unit) -> Unit,
) {
    val valid = origin.isPlaced
    restoration.Track(origin, origin.fallback, LocalSidebarFocusRestoreAllowed.current, rowFocus = origin.focus) { origin.isPlaced }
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
    CatalogMenuPopup(origin, checkNotNull(origin.bounds), origin.point, { admit {} }, enabledKeys) { focus ->
        content(focus, ::admit)
    }
}

private fun disclosureIcon(expanded: Boolean) = if (expanded) ToolWindowIcon.ChevronDown else ToolWindowIcon.ChevronRight

@Composable
private fun ScheduleMutationDialog(
    handle: ScheduleDialogHandle,
    state: ScheduleDialogState,
    onDismiss: () -> Unit,
) {
    val deleting = state.intent == ScheduleDialogIntent.Delete
    val draft = state.draft
    val submit = remember(handle) { { handle.submit(); Unit } }
    ApplicationDialog(if (deleting) "Delete schedule" else "Edit schedule", onDismiss) {
        if (deleting) {
            UiText("Delete “${state.baseline.scheduleDisplayTitle()}” from ${readSummary(state.rootAgentId)?.displayTitle() ?: "Session ${state.rootAgentId}"}?")
        } else {
            UiTextInput(
                draft.description,
                { value -> handle.updateDraft { it.copy(description = value) } },
                "Description",
                autoFocus = true,
                enabled = state.canEdit,
            )
            ScheduleMessageInput(draft.message, state.canEdit) { value ->
                handle.updateDraft { it.copy(message = value) }
            }
            Row(
                Modifier.fillMaxWidth().toggleable(draft.enabled, enabled = state.canEdit, role = Role.Switch) { checked ->
                    handle.updateDraft { it.copy(enabled = checked) }
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Enabled", Modifier.weight(1f))
                Switch(checked = draft.enabled, onCheckedChange = null, enabled = state.canEdit)
            }
            UiText("Trigger")
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mode in ScheduleEditMode.entries) {
                    val selected = draft.mode == mode
                    val (focus, border) = kodexFocusBorder(
                        enabled = state.canEdit,
                        idleBorder = FilterChipDefaults.filterChipBorder(state.canEdit, selected),
                    )
                    FilterChip(
                        selected = selected,
                        enabled = state.canEdit,
                        onClick = { handle.updateDraft { it.copy(mode = mode) } },
                        modifier = focus,
                        border = border,
                        label = { Text(when (mode) {
                            ScheduleEditMode.At -> "One-shot at"
                            ScheduleEditMode.DelaySeconds -> "Delay seconds"
                            ScheduleEditMode.Cron -> "Cron"
                        }) },
                    )
                }
            }
            when (draft.mode) {
                ScheduleEditMode.At ->
                    UiTextInput(
                        draft.at,
                        { value -> handle.updateDraft { it.copy(at = value) } },
                        "Trigger instant",
                        onSubmit = submit,
                        enabled = state.canEdit,
                    )
                ScheduleEditMode.DelaySeconds ->
                    UiTextInput(
                        draft.delaySeconds,
                        { value -> handle.updateDraft { it.copy(delaySeconds = value) } },
                        "Delay in seconds",
                        onSubmit = submit,
                        enabled = state.canEdit,
                    )
                ScheduleEditMode.Cron -> {
                    UiTextInput(
                        draft.cron,
                        { value -> handle.updateDraft { it.copy(cron = value) } },
                        "Cron expression",
                        onSubmit = submit,
                        enabled = state.canEdit,
                    )
                    UiText("CRON_TZ=Asia/Shanghai 0 9 * * 1-5", UiTextRole.Supporting)
                }
            }
        }
        state.validationError?.let { UiText(it, UiTextRole.Error) }
        state.actionError?.let { UiText(it, UiTextRole.Error) }
        UiActions {
            UiAction("Cancel", onDismiss, enabled = state.canDismiss, autoFocus = deleting)
            UiAction(
                if (deleting) { if (state.pending) "Deleting…" else "Delete" } else { if (state.pending) "Saving…" else "Save" },
                submit,
                enabled = state.canSubmit,
                role = if (deleting) UiActionRole.Destructive else UiActionRole.Primary,
            )
        }
    }
}

private fun ScheduleItem.scheduleDisplayTitle(): String = description.ifBlank { "Schedule #$scheduleId" }
