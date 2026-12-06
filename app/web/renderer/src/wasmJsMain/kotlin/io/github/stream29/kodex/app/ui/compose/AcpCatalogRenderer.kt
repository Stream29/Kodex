@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.app.acp.AcpCatalogViewModel
import io.github.stream29.kodex.app.acp.AcpDirectoryGroup
import io.github.stream29.kodex.app.acp.AcpEnvironmentGroup
import io.github.stream29.kodex.app.acp.view.AcpCatalogContent
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

@Composable
internal fun ComposeAcpCatalog(viewModel: AcpCatalogViewModel, selected: AcpSessionId?, endInset: Dp) {
    AcpCatalogContent(viewModel) { state, model ->
        val clientExpansion = remember(model) { mutableStateMapOf<String, Boolean>() }
        val directoryExpansion = remember(model) { mutableStateMapOf<Pair<String, String>, Boolean>() }
        var options by remember { mutableStateOf(false) }
        var dialog by remember { mutableStateOf<CatalogDialog?>(null) }
        val fallback = remember { FocusRequester() }
        val scope = rememberCoroutineScope()
        val restoration = remember(scope) { RowMenuFocusRestoration(scope) }
        val colors = MaterialTheme.colorScheme
        LaunchedEffect(model) { if (!model.state.value.loading) model.refresh() }
        Column(Modifier.fillMaxSize().background(colors.surfaceContainerLow)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp).padding(end = endInset),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "ACP Sessions", Modifier.weight(1f).padding(start = 4.dp).semantics { heading() },
                    color = colors.onSurface, style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                ToolWindowIconButton(
                    "New ACP session", ToolWindowIcon.New, model::requestNewSession, Modifier.focusRequester(fallback),
                )
                Box {
                    ToolWindowIconButton("ACP sessions options", ToolWindowIcon.Options, { options = true })
                    EditorDropdownMenu(options, { options = false }) {
                        DropdownMenuItem(
                            text = { Text("Refresh") }, enabled = !state.loading,
                            onClick = { options = false; model.refresh() },
                        )
                    }
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                (state.actionError ?: state.loadError)?.let { error ->
                    item { UiText(error, UiTextRole.Error) }
                }
                if (state.groups.isEmpty() && state.loadError == null) {
                    item {
                        Text(
                            if (state.loading) "Loading sessions…" else "No ACP sessions",
                            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        )
                    }
                }
                state.groups.forEachIndexed { groupIndex, group ->
                    val groupId = group.groupId
                    val hasSelectedInGroup = group.directories.any { d -> d.sessions.any { it.sessionId == selected } }
                    val groupExpanded = clientExpansion[groupId] ?: (groupIndex < 2 || hasSelectedInGroup)
                    val groupRunning = group.directories.any { d -> d.sessions.any { it.state is AcpSessionStateValue.Running } }
                    item(key = "client:$groupId") {
                        AcpClientHeaderRow(
                            group = group,
                            expanded = groupExpanded,
                            hasRunning = groupRunning,
                            endInset = endInset,
                            fallback = fallback,
                            restoration = restoration,
                            onToggle = { clientExpansion[groupId] = !groupExpanded },
                            onToggleArchived = { model.toggleGroupArchived(groupId) },
                            onNew = group.clientConfigId?.let { clientId ->
                                { model.requestNewSessionForClient(clientId, null) }
                            },
                        )
                    }
                    if (!groupExpanded) return@forEachIndexed
                    group.directories.forEachIndexed { dirIndex, directory ->
                        val dirKey = groupId to directory.cwd
                        val dirExpanded = directoryExpansion[dirKey] ?: (
                            dirIndex < 2 || directory.sessions.any { it.sessionId == selected }
                        )
                        val dirRunning = directory.sessions.any { it.state is AcpSessionStateValue.Running }
                        item(key = "directory:${groupId.length}:$groupId:${directory.cwd}") {
                            AcpDirectoryRow(
                                group = group,
                                directory = directory,
                                expanded = dirExpanded,
                                hasRunning = dirRunning,
                                endInset = endInset,
                                onToggle = { directoryExpansion[dirKey] = !dirExpanded },
                                onNew = {
                                    val clientId = group.clientConfigId
                                    if (clientId != null) model.requestNewSessionForClient(clientId, directory.cwd)
                                    else model.requestNewSessionInDirectory(group.environmentName, directory.cwd)
                                },
                            )
                        }
                        if (dirExpanded) {
                            items(directory.sessions, key = { it.sessionId.value }) { session ->
                                Box(
                                    Modifier.fillMaxWidth()
                                        .sidebarTreeGuides(depth = 2, color = colors.outline)
                                        .padding(start = SidebarLevel3Indent, end = endInset),
                                ) {
                                    AcpCatalogRow(session, session.sessionId == selected, model, fallback, restoration) { dialog = it }
                                }
                            }
                        }
                    }
                }
            }
        }
        dialog?.let { opening ->
            val dismiss = { dialog = null }
            when (opening) {
                is CatalogDialog.Rename -> {
                    var title by remember(opening) { mutableStateOf(opening.session.title) }
                    val rename = {
                        if (title.isNotBlank()) {
                            model.renameSession(opening.session.sessionId, title)
                            dismiss()
                        }
                    }
                    ApplicationDialog("Rename ACP session", dismiss) {
                        UiTextInput(title, { title = it }, "Session title", autoFocus = true, onSubmit = rename)
                        UiActions {
                            UiAction("Cancel", dismiss)
                            UiAction("Rename", rename, enabled = title.isNotBlank(), role = UiActionRole.Primary)
                        }
                    }
                }
                is CatalogDialog.Delete -> ApplicationDialog("Delete ACP session", dismiss) {
                    UiText("Delete ${opening.session.displayTitle()} and its Kodex history? Files on the environment are not deleted.")
                    UiActions {
                        UiAction("Cancel", dismiss, autoFocus = true)
                        UiAction("Delete", {
                            model.deleteSession(opening.session.sessionId)
                            dismiss()
                        }, role = UiActionRole.Destructive)
                    }
                }
            }
        }
    }
}

@Composable
private fun AcpClientHeaderRow(
    group: AcpEnvironmentGroup,
    expanded: Boolean,
    hasRunning: Boolean,
    endInset: Dp,
    fallback: FocusRequester,
    restoration: RowMenuFocusRestoration,
    onToggle: () -> Unit,
    onToggleArchived: () -> Unit,
    onNew: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val dotColor = when {
        !group.online -> colors.error
        group.legacy -> colors.outline
        else -> colors.primary
    }
    val metaText = when {
        !group.online -> "(offline)"
        group.legacy -> "(legacy)"
        group.clientConfigId != null && group.environmentName.isNotBlank() && group.environmentName != group.displayName ->
            "@${group.environmentName}"
        else -> null
    }
    val tooltip = buildString {
        append(group.displayName)
        if (group.environmentName.isNotBlank() && group.environmentName != group.displayName) {
            append(" · ")
            append(group.environmentName)
        }
        if (!group.online) append(" (offline)")
    }
    Row(
        Modifier.fillMaxWidth()
            .padding(top = 2.dp, end = endInset)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.onSurface.copy(alpha = 0.03f)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            ToolWindowTooltip(tooltip) {
                CompactTextButton(
                    onToggle,
                    Modifier.fillMaxWidth().semantics {
                        contentDescription = group.displayName
                        heading()
                        stateDescription = buildList {
                            add(if (expanded) "Expanded" else "Collapsed")
                            if (hasRunning) add("Running")
                            if (!group.online) add("Offline")
                        }.joinToString("; ")
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Icon(
                        (if (expanded) ToolWindowIcon.ChevronDown else ToolWindowIcon.ChevronRight).vector,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                    EnvironmentStatusDot(dotColor)
                    Spacer(Modifier.width(6.dp))
                    if (!expanded && hasRunning) {
                        RunningSpinner()
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        group.displayName,
                        Modifier.weight(1f, fill = false),
                        color = if (group.online) colors.onSurface else colors.error,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (metaText != null) {
                        Spacer(Modifier.width(4.dp))
                        Text(
                            metaText,
                            Modifier.weight(1f, fill = false),
                            color = if (!group.online) colors.error else colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (!expanded) {
                        Text(
                            group.directories.size.toString(),
                            color = colors.outline,
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        if (onNew != null) {
            ToolWindowIconButton("New ACP session with ${group.displayName}", ToolWindowIcon.New, onNew, size = 28.dp)
        }
        SessionArchiveOptions(
            "Options for ACP client ${group.displayName}", "Show archived", group.showArchived,
            fallback, restoration, onOpen = {}, size = 28.dp, onToggle = onToggleArchived,
        )
    }
}

@Composable
private fun AcpDirectoryRow(
    group: AcpEnvironmentGroup,
    directory: AcpDirectoryGroup,
    expanded: Boolean,
    hasRunning: Boolean,
    endInset: Dp,
    onToggle: () -> Unit,
    onNew: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val fullPath = "${directory.cwd} (${group.displayName})"
    val targetLabel = if (group.clientConfigId != null) "${group.displayName}:${directory.cwd}" else "${group.environmentName}:${directory.cwd}"
    Row(
        Modifier.fillMaxWidth()
            .sidebarTreeGuides(depth = 1, color = colors.outline)
            .padding(start = SidebarLevel2Indent, end = endInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            ToolWindowTooltip(fullPath) {
                CompactTextButton(
                    onToggle,
                    Modifier.fillMaxWidth().semantics {
                        contentDescription = fullPath
                        heading()
                        stateDescription = buildList {
                            add(if (expanded) "Expanded" else "Collapsed")
                            if (hasRunning) add("Running")
                            if (!group.online) add("Offline")
                        }.joinToString("; ")
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Icon(
                        (if (expanded) ToolWindowIcon.ChevronDown else ToolWindowIcon.ChevronRight).vector,
                        contentDescription = null, tint = colors.onSurfaceVariant,
                    )
                    if (!expanded && hasRunning) {
                        RunningSpinner()
                        Spacer(Modifier.width(4.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            directory.title,
                            Modifier.fillMaxWidth(), style = MaterialTheme.typography.labelLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        directory.disambiguation?.takeIf(String::isNotBlank)?.let { disambig ->
                            Text(
                                disambig,
                                Modifier.fillMaxWidth(),
                                color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        ToolWindowIconButton("New ACP session in $targetLabel", ToolWindowIcon.New, onNew, size = 28.dp)
    }
}

@Composable
private fun AcpCatalogRow(
    session: AcpSessionSummary,
    selected: Boolean,
    model: AcpCatalogViewModel,
    fallback: FocusRequester,
    restoration: RowMenuFocusRestoration,
    onDialog: (CatalogDialog) -> Unit,
) {
    val id = session.sessionId
    val focus = remember { FocusRequester() }
    val anchor = remember { AcpRowAnchor() }
    var menu by remember { mutableStateOf<AcpMenuOpening?>(null) }
    DisposableEffect(anchor) { onDispose { anchor.bounds = null } }
    fun openMenu(point: Offset? = null): Boolean {
        val bounds = anchor.placedBounds ?: return false
        try { focus.requestFocus() } catch (_: IllegalStateException) { return false }
        menu = AcpMenuOpening(point?.let { anchor.windowOrigin + it - bounds.topLeft })
        return true
    }
    val colors = MaterialTheme.colorScheme
    val title = session.displayTitle()
    val running = session.state as? AcpSessionStateValue.Running
    val status = when {
        !session.online -> "Offline"
        running != null -> "Running"
        session.state is AcpSessionStateValue.AwaitingAnswer -> "Awaiting answer"
        else -> "Idle"
    }
    val statusText = if (session.archived) "$status · Archived" else status
    val timestamp = remember(session.updatedAt) {
        val local = session.updatedAt.toLocalDateTime(TimeZone.currentSystemDefault())
        fun twoDigits(value: Int) = value.toString().padStart(2, '0')
        "${twoDigits(local.month.ordinal + 1)}-${twoDigits(local.day)} ${twoDigits(local.hour)}:${twoDigits(local.minute)}"
    }
    Row(
        Modifier.fillMaxWidth()
            .onGloballyPositioned {
                anchor.windowOrigin = it.localToWindow(Offset.Zero)
                anchor.bounds = it.boundsInWindow()
            }
            .onPointerEvent(PointerEventType.Press) {
                if (it.buttons.isSecondaryPressed) openMenu(it.changes.firstOrNull()?.position)
            }
            .onPreviewKeyEvent {
                it.type == KeyEventType.KeyDown && (it.key == Key.Menu || it.key == Key.F10 && it.isShiftPressed) && openMenu()
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompactTextButton(
            { model.openSession(id) },
            Modifier.weight(1f).focusRequester(focus).semantics {
                contentDescription = title
                this.selected = selected
                stateDescription = statusText
            },
            colors = if (selected) {
                ButtonDefaults.textButtonColors(containerColor = colors.secondaryContainer, contentColor = colors.onSecondaryContainer)
            } else {
                ButtonDefaults.textButtonColors(contentColor = colors.onSurface)
            },
        ) {
            Column(Modifier.fillMaxWidth()) {
                Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (running != null) RunningSpinner()
                    Text(statusText, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(
                    timestamp, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = if (selected) colors.onSecondaryContainer.copy(alpha = 0.8f) else colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        SemanticRowMenuAction("Open menu for ACP session $title") { openMenu() }
    }
    menu?.let { opening ->
        fun dismiss() { if (menu === opening) menu = null }
        val bounds = anchor.placedBounds
        restoration.Track(opening, fallback, LocalSidebarFocusRestoreAllowed.current) { anchor.placedBounds != null }
        LaunchedEffect(opening, bounds != null) { if (bounds == null) dismiss() }
        if (bounds != null) CatalogMenuPopup(opening, bounds, opening.point, ::dismiss) { first ->
            fun run(action: () -> Unit) {
                if (menu !== opening || anchor.placedBounds == null) return
                dismiss()
                action()
            }
            UiText(title, UiTextRole.Title)
            UiText("Index: ${session.sessionId.value}", UiTextRole.Supporting)
            if (session.environmentName.isNotBlank()) {
                UiText("Environment: ${session.environmentName}", UiTextRole.Supporting)
            }
            val zone = TimeZone.currentSystemDefault()
            UiText("Created at: ${formatPopupTimestamp(session.createdAt, zone)}", UiTextRole.Supporting)
            UiText("Updated at: ${formatPopupTimestamp(session.updatedAt, zone)}", UiTextRole.Supporting)
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
            CompactTextButton(
                { run { onDialog(CatalogDialog.Rename(session)) } }, Modifier.fillMaxWidth().focusRequester(first),
            ) { Text("Rename", Modifier.weight(1f)) }
            CompactTextButton(
                { run { model.setArchived(id, !session.archived) } }, Modifier.fillMaxWidth(),
            ) { Text(if (session.archived) "Unarchive" else "Archive", Modifier.weight(1f)) }
            if (running != null || session.pendingInputCount > 0) {
                CompactTextButton(
                    { run { model.stopSession(id) } }, Modifier.fillMaxWidth(),
                    enabled = session.online && (running?.phase != AcpRunningPhase.Cancelling || session.pendingInputCount > 0),
                ) { Text("Stop", Modifier.weight(1f)) }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
            CompactTextButton(
                { run { onDialog(CatalogDialog.Delete(session)) } }, Modifier.fillMaxWidth(),
                enabled = running == null,
                colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
            ) { Text("Delete", Modifier.weight(1f)) }
        }
    }
}

private class AcpRowAnchor {
    var bounds by mutableStateOf<Rect?>(null)
    var windowOrigin = Offset.Zero
    val placedBounds: Rect? get() = bounds?.takeIf { it.width > 0 && it.height > 0 }
}

private class AcpMenuOpening(val point: Offset?)

private sealed interface CatalogDialog {
    data class Rename(val session: AcpSessionSummary) : CatalogDialog
    data class Delete(val session: AcpSessionSummary) : CatalogDialog
}

internal fun AcpSessionSummary.displayTitle(): String = title.ifBlank { "Session ${sessionId.value}" }
