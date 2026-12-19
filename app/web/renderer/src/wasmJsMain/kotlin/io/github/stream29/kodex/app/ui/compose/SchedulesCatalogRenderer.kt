package io.github.stream29.kodex.app.ui.compose

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import io.github.stream29.kodex.app.schedules.view.ScheduleMessageInput
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogActions
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogContent
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.ui.*
import kotlinx.coroutines.Deferred
import kotlin.time.Clock

@Composable
internal fun ComposeSchedulesCatalog(
    viewModel: SchedulesCatalogViewModel,
    endInset: Dp,
    onFailure: (Throwable) -> Unit,
    selected: AgentId? = null,
    environments: List<EnvironmentDescriptor> = emptyList(),
    onCopyId: ((String, String) -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
) = key(viewModel) {
    val inventory = remember(environments) { environments.associateBy { it.environmentId.value } }
    val collapsedEnvironments = remember { mutableStateMapOf<String, Unit>() }
    val collapsedDirectories = remember { mutableStateMapOf<SessionGroupKey, Unit>() }
    val fallback = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val restoration = remember(scope) { RowMenuFocusRestoration(scope) }
    var dialog by remember { mutableStateOf<ScheduleDialog?>(null) }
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
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 4.dp, end = 4.dp + endInset, top = 4.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(LocalBrowserDensity.current.itemSpacing),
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
                            item(key = "session:${session.rootAgentId}") {
                                Box(Modifier.sidebarTreeGuides(2, colors.outline).padding(start = SidebarLevel3Indent)) {
                                    ScheduleSessionRow(session, session.rootAgentId == selected, actions, fallback, restoration,
                                        environmentName, inventory[envId]?.status)
                                }
                            }
                            if (!session.expanded) continue
                            for (schedule in session.items) {
                                item(key = "schedule:${schedule.scheduleId}") {
                                    Box(Modifier.sidebarTreeGuides(3, colors.outline).padding(start = SidebarLevel4Indent)) {
                                        ScheduleChildRow(
                                            schedule, { actions.openSession(session.rootAgentId) }, fallback, restoration,
                                            edit = { dialog = ScheduleDialog(session.rootAgentId, schedule, false) },
                                            toggle = {
                                                viewModel.submitScheduleMutation(
                                                    session.rootAgentId, schedule.scheduleId, schedule.toggleMutation(),
                                                )
                                            },
                                            delete = { dialog = ScheduleDialog(session.rootAgentId, schedule, true) },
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
        }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = LocalBrowserDensity.current.verticalPadding),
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
                "Running".takeIf { summary.running == true },
                "Awaiting reply".takeIf { summary.hasPendingAsk == true },
                "Awaiting event".takeIf { summary.awaitingEvent == true },
                "Error".takeIf { summary.hasError == true },
                "Offline".takeIf { offline },
            ).joinToString("; ")
        },
        leading = {
            ToolWindowIconButton("$toggleLabel for ${summary.displayTitle()}", disclosureIcon(session.expanded), toggle, size = 22.dp)
        },
    ) {
        val time = summary.visibleUpdatedAt()?.let { sidebarRelativeTime(it, Clock.System.now()) }
        val count = session.scheduleCount.takeUnless { session.expanded }?.toString()
        SidebarSessionTitle(summary.displayTitle(), summary.running == true, listOfNotNull(count, time).joinToString("  ").takeIf { it.isNotEmpty() })
        SidebarSessionStatus(
            awaitingReply = summary.hasPendingAsk == true,
            archived = false,
            error = summary.hasError == true,
            offline = offline,
            awaitingEvent = summary.awaitingEvent == true,
            modifier = Modifier.fillMaxWidth(),
            alignment = Alignment.End,
        )
    }
    menu?.let { opening ->
        val projection = actions.sessionMenu(session, summary, environmentName, offline)
        ScheduleRowMenu(opening, restoration, { if (menu === opening) menu = null },
            projection.actions.filter { it.enabled }.map { it.key }) { focus, run ->
            projection.lines.forEachIndexed { index, line ->
                UiText(line, if (index == 0) UiTextRole.Title else UiTextRole.Supporting)
            }
            projection.actions.forEach { action ->
                key(action.key) {
                    SidebarMenuAction(action.label, {
                        val live = reader.readSummary(session.rootAgentId)
                        if (live != null) actions.sessionMenu(session, live, environmentName, offline).actions
                            .firstOrNull { it.key == action.key && it.enabled }?.let { run(it.onClick) }
                    },
                        focus(action.key), action.destructive, action.enabled)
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

private class ScheduleDialog(val rootAgentId: AgentId, val item: ScheduleItem, val deleting: Boolean)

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
            onSubmit(if (opening.deleting) ScheduleMutation.Delete else checkNotNull(changes))
        }
    }
    ApplicationDialog(if (opening.deleting) "Delete schedule" else "Edit schedule", onDismiss) {
        if (opening.deleting) {
            UiText("Delete “${opening.item.scheduleDisplayTitle()}” from ${readSummary(opening.rootAgentId)?.displayTitle() ?: "Session ${opening.rootAgentId}"}?")
        } else {
            UiTextInput(draft.description, { draft = draft.copy(description = it) }, "Description", autoFocus = true, enabled = !pending)
            ScheduleMessageInput(draft.message, !pending) { draft = draft.copy(message = it) }
            Row(
                Modifier.fillMaxWidth().toggleable(draft.enabled, enabled = !pending, role = Role.Switch) {
                    draft = draft.copy(enabled = it)
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Enabled", Modifier.weight(1f))
                Switch(checked = draft.enabled, onCheckedChange = null, enabled = !pending)
            }
            UiText("Trigger")
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mode in ScheduleEditMode.entries) {
                    val selected = draft.mode == mode
                    val (focus, border) = kodexFocusBorder(
                        enabled = !pending, idleBorder = FilterChipDefaults.filterChipBorder(!pending, selected),
                    )
                    FilterChip(
                        selected = selected, enabled = !pending, onClick = { draft = draft.copy(mode = mode) },
                        modifier = focus, border = border,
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
                    UiTextInput(draft.at, { draft = draft.copy(at = it) }, "Trigger instant", onSubmit = commit, enabled = !pending)
                ScheduleEditMode.DelaySeconds ->
                    UiTextInput(draft.delaySeconds, { draft = draft.copy(delaySeconds = it) }, "Delay in seconds", onSubmit = commit, enabled = !pending)
                ScheduleEditMode.Cron -> {
                    UiTextInput(draft.cron, { draft = draft.copy(cron = it) }, "Cron expression", onSubmit = commit, enabled = !pending)
                    UiText("CRON_TZ=Asia/Shanghai 0 9 * * 1-5", UiTextRole.Supporting)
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

private fun ScheduleItem.scheduleDisplayTitle(): String = description.ifBlank { "Schedule #$scheduleId" }
