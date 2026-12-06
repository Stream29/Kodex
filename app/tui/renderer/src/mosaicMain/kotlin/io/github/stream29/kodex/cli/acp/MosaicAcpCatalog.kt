package io.github.stream29.kodex.cli.acp

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.text.SpanStyle
import com.jakewharton.mosaic.text.buildAnnotatedString
import com.jakewharton.mosaic.text.withStyle
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Layout
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.app.acp.AcpCatalogViewModel
import io.github.stream29.kodex.app.acp.AcpDirectoryGroup
import io.github.stream29.kodex.app.acp.AcpEnvironmentGroup
import io.github.stream29.kodex.app.acp.view.AcpCatalogContent
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.history.WrappedHistoryText
import io.github.stream29.kodex.cli.settings.SettingsActionButton
import io.github.stream29.kodex.cli.settings.SettingsDangerButton
import io.github.stream29.kodex.cli.settings.SettingsModalDialogFrame
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlinx.datetime.TimeZone
import kotlin.time.Clock

@Composable
public actual fun MosaicAcpCatalog(viewModel: AcpCatalogViewModel, selected: AcpSessionId?, columns: Int) {
    if (columns <= 0) return
    AcpCatalogContent(viewModel) { state, model ->
        LaunchedEffect(model) { if (!model.state.value.loading) model.refresh() }
        val clientExpansion = remember(model) { mutableStateMapOf<String, Boolean>() }
        val directoryExpansion = remember(model) { mutableStateMapOf<Pair<String, String>, Boolean>() }
        var edit by remember { mutableStateOf<CatalogEdit?>(null) }
        var entryMenu by remember { mutableStateOf<CatalogEntryMenu?>(null) }
        var archiveMenu by remember(model) { mutableStateOf<ClientArchiveMenu?>(null) }
        var showOptions by remember { mutableStateOf(false) }
        val optionsAnchor = rememberTuiPopupAnchor()
        val listState = rememberLazyListState()
        val sessions = remember(state.groups) {
            state.groups.flatMap { it.directories }.flatMap { it.sessions }.associateBy { it.sessionId }
        }
        val runningKeys = remember(state.groups) {
            buildSet<Any> {
                for (group in state.groups) {
                    for (directory in group.directories) {
                        for (session in directory.sessions) {
                            if (session.state is AcpSessionStateValue.Running) {
                                add(session.sessionId)
                                add(AcpClientRowKey(group.groupId))
                                add(AcpDirRowKey(group.groupId, directory.cwd))
                            }
                        }
                    }
                }
            }
        }
        val hasVisibleRunning by remember(listState, runningKeys) {
            derivedStateOf { listState.layoutInfo.visibleItemsInfo.any { it.key in runningKeys } }
        }
        val runningFrame = rememberRunningIndicatorFrame(hasVisibleRunning)
        val colors = TuiTheme.colorScheme
        TuiPopupHost(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().background(colors.surfaceContainer)) {
                Row(Modifier.fillMaxWidth().height(1).background(colors.surfaceContainerHigh)) {
                    EllipsizedText(
                        "ACP Sessions", modifier = Modifier.weight(1f), color = colors.onSurface,
                        textStyle = TuiTheme.typography.headline,
                    )
                    if (columns >= 6) TuiButton("+", color = colors.onSurface, onClick = model::requestNewSession)
                    if (columns >= 3) {
                        TuiButton("…", Modifier.tuiPopupAnchor(optionsAnchor), color = colors.onSurface) {
                            if (optionsAnchor.isPlaced) showOptions = true
                        }
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState) {
                    (state.actionError ?: state.loadError)?.let {
                        item("error") {
                            WrappedHistoryText(it, color = TuiTheme.colorScheme.error)
                        }
                    }
                    if (state.groups.isEmpty() && state.loadError == null) {
                        item("notice") {
                            EllipsizedText(if (state.loading) "Loading sessions…" else "No ACP sessions", color = colors.onSurface)
                        }
                    }
                    state.groups.forEachIndexed { groupIndex, group ->
                        val groupKey = AcpClientRowKey(group.groupId)
                        val hasSelectedInGroup = group.directories.any { d -> d.sessions.any { it.sessionId == selected } }
                        val groupExpanded = clientExpansion[group.groupId] ?: (groupIndex < 2 || hasSelectedInGroup)
                        item(groupKey) {
                            AcpClientHeaderRow(
                                group = group,
                                columns = columns,
                                expanded = groupExpanded,
                                runningFrame = if (!groupExpanded && groupKey in runningKeys) runningFrame.value else "",
                                onToggle = { clientExpansion[group.groupId] = !groupExpanded },
                                onOptions = { anchor ->
                                    if (anchor.isPlaced && listState.layoutInfo.visibleItemsInfo.any { it.key == groupKey }) {
                                        entryMenu = null
                                        archiveMenu = ClientArchiveMenu(groupKey, anchor)
                                    }
                                },
                                onNew = group.clientConfigId?.let { clientId ->
                                    { model.requestNewSessionForClient(clientId, null) }
                                },
                            )
                        }
                        if (!groupExpanded) return@forEachIndexed
                        group.directories.forEachIndexed { dirIndex, directory ->
                            val dirKey = AcpDirRowKey(group.groupId, directory.cwd)
                            val dirPair = group.groupId to directory.cwd
                            val dirExpanded = directoryExpansion[dirPair] ?: (
                                dirIndex < 2 || directory.sessions.any { it.sessionId == selected }
                            )
                            item(dirKey) {
                                AcpDirectoryRow(
                                    directory = directory,
                                    columns = columns,
                                    expanded = dirExpanded,
                                    runningFrame = if (!dirExpanded && dirKey in runningKeys) runningFrame.value else "",
                                    onToggle = { directoryExpansion[dirPair] = !dirExpanded },
                                    onNew = {
                                        val clientId = group.clientConfigId
                                        if (clientId != null) model.requestNewSessionForClient(clientId, directory.cwd)
                                        else model.requestNewSessionInDirectory(group.environmentName, directory.cwd)
                                    },
                                )
                            }
                            if (dirExpanded) items(directory.sessions, key = { it.sessionId }) { session ->
                                if (columns > SessionGroupIndent + 2) {
                                    AcpSessionRow(
                                        session, columns,
                                        selected = selected == session.sessionId,
                                        runningFrame = if (session.sessionId in runningKeys) runningFrame.value else "",
                                        onOpen = { model.openSession(session.sessionId) },
                                    ) { anchor, position ->
                                        if (anchor.isPlaced && listState.layoutInfo.visibleItemsInfo.any { it.key == session.sessionId }) {
                                            archiveMenu = null
                                            entryMenu = CatalogEntryMenu(session.sessionId, anchor, position)
                                        }
                                    }
                                } else {
                                    Text("", modifier = Modifier.height(1))
                                }
                            }
                        }
                    }
                }
            }
            LaunchedEffect(columns) { if (columns < 3) showOptions = false }
            if (showOptions && columns >= 3) {
                TuiPopupMenu(true, { showOptions = false }, optionsAnchor, backgroundColor = colors.surfaceContainer) {
                    TuiPopupMenuItem("refresh", model::refresh, enabled = !state.loading) { Text("Refresh") }
                }
            }
            archiveMenu?.let { opening ->
                val group = state.groups.firstOrNull { it.groupId == opening.key.groupId }
                fun isPlaced() = columns >= 4 && opening.anchor.isPlaced &&
                    listState.layoutInfo.visibleItemsInfo.any { it.key == opening.key }
                fun dismiss() { if (archiveMenu === opening) archiveMenu = null }
                val valid = group != null && isPlaced()
                LaunchedEffect(opening, valid) { if (!valid) dismiss() }
                if (group != null && valid) key(opening) {
                    TuiPopupMenu(true, ::dismiss, opening.anchor, backgroundColor = colors.surfaceContainer) {
                        TuiPopupMenuItem("show-archived", dismissOnClick = false, onClick = {
                            if (archiveMenu === opening && isPlaced()) {
                                dismiss()
                                model.toggleGroupArchived(opening.key.groupId)
                            }
                        }) {
                            Text(if (group.showArchived) "[x] Show archived" else "[ ] Show archived")
                        }
                    }
                }
            }
            entryMenu?.let { opening ->
                val (id, anchor, position) = opening
                val session = sessions[id]
                val valid = session != null && anchor.isPlaced && listState.layoutInfo.visibleItemsInfo.any { it.key == id }
                val dismiss = { if (entryMenu === opening) entryMenu = null }
                LaunchedEffect(opening, valid) { if (!valid) dismiss() }
                if (session != null && valid) key(opening) {
                    val running = session.state as? AcpSessionStateValue.Running
                    TuiContextMenu(true, dismiss, anchor, position, backgroundColor = colors.surfaceContainer) {
                        val zone = TimeZone.currentSystemDefault()
                        TuiPopupMenuItem(key = "session-index-information", onClick = {}, enabled = false) {
                            Column {
                                Text("Index: ${session.sessionId.value}")
                                if (session.environmentName.isNotBlank()) Text("Environment: ${session.environmentName}")
                                Text("Created at: ${formatPopupTimestamp(session.createdAt, zone)}")
                                Text("Updated at: ${formatPopupTimestamp(session.updatedAt, zone)}")
                            }
                        }
                        if (running != null || session.pendingInputCount > 0) {
                            TuiPopupMenuItem("stop", { model.stopSession(id) },
                                enabled = session.online && (running?.phase != AcpRunningPhase.Cancelling || session.pendingInputCount > 0),
                            ) { Text("Stop") }
                        }
                        TuiPopupMenuItem("rename", { edit = CatalogEdit(session, deleting = false) }) { Text("Rename") }
                        TuiPopupMenuItem("archive", { model.setArchived(id, !session.archived) }) {
                            Text(if (session.archived) "Unarchive" else "Archive")
                        }
                        TuiPopupMenuItem("delete", { edit = CatalogEdit(session, deleting = true) }, enabled = running == null) {
                            Text("Delete")
                        }
                    }
                }
            }
            edit?.let { opening ->
                val session = sessions[opening.session.sessionId]
                if (session != null) {
                    val dismiss = { edit = null }
                    if (opening.deleting) {
                        SettingsModalDialogFrame("Delete ACP session", 52, dismiss, scrollContent = true, content = {
                            WrappedHistoryText("Delete ${session.displayTitle()} and its Kodex history? Remote files are kept.")
                            SettingsActionButton("Cancel", autoFocus = true, onClick = dismiss)
                            SettingsDangerButton("Delete", enabled = session.state !is AcpSessionStateValue.Running) {
                                model.deleteSession(session.sessionId)
                                dismiss()
                            }
                        })
                    } else {
                        var title by remember(opening) { mutableStateOf(opening.session.title) }
                        val rename = {
                            if (title.isNotBlank()) {
                                model.renameSession(session.sessionId, title)
                                dismiss()
                            }
                        }
                        SettingsModalDialogFrame("Rename ACP session", 52, dismiss, content = {
                            UiTextInput(title, { title = it }, "Session title", autoFocus = true, onSubmit = rename)
                            SettingsActionButton("Rename", enabled = title.isNotBlank(), onClick = rename)
                            SettingsActionButton("Cancel", onClick = dismiss)
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun AcpClientHeaderRow(
    group: AcpEnvironmentGroup,
    columns: Int,
    expanded: Boolean,
    runningFrame: String,
    onToggle: () -> Unit,
    onOptions: (TuiPopupAnchor) -> Unit,
    onNew: (() -> Unit)?,
) {
    val colors = TuiTheme.colorScheme
    val menuAnchor = rememberTuiPopupAnchor()
    val dot = if (group.legacy && group.online) "○ " else "● "
    val title = (if (expanded) "▾ " else "▸ ") + dot + runningFrame + group.displayName.singleLine()
    val suffix = when {
        !group.online -> " (offline)"
        group.legacy -> " (legacy)"
        group.clientConfigId != null && group.environmentName.isNotBlank() && group.environmentName != group.displayName ->
            " @${group.environmentName.singleLine()}"
        else -> ""
    }
    Row(Modifier.fillMaxWidth().height(1).background(colors.surfaceContainerHigh)) {
        TuiPressable(modifier = Modifier.weight(1f), onClick = onToggle) { _, hovered, pressed ->
            Layout(
                content = {
                    EllipsizedText(
                        title,
                        color = when {
                            !group.online -> colors.error
                            group.legacy -> colors.onSurfaceVariant
                            else -> colors.primary
                        },
                        textStyle = tuiInteractionTextStyle(hovered = hovered, pressed = pressed),
                    )
                    if (suffix.isNotEmpty()) {
                        EllipsizedText(
                            suffix,
                            color = if (!group.online) colors.error else colors.onSurfaceVariant,
                            textStyle = TuiTheme.typography.supporting,
                        )
                    }
                },
            ) { measurables, constraints ->
                val width = constraints.maxWidth.coerceAtLeast(0)
                if (measurables.size == 1) {
                    val primary = measurables[0].measure(constraints.copy(minWidth = 0, maxWidth = width))
                    layout(primary.width, 1) { primary.place(0, 0) }
                } else {
                    val titleWidth = title.terminalCellWidth()
                    val suffixWidth = suffix.terminalCellWidth()
                    val titleMax = if (titleWidth + suffixWidth <= width) titleWidth
                    else (width - minOf(suffixWidth, width / 2)).coerceAtLeast(0)
                    val primary = measurables[0].measure(constraints.copy(minWidth = 0, maxWidth = titleMax))
                    val secondary = measurables[1].measure(constraints.copy(minWidth = 0, maxWidth = (width - primary.width).coerceAtLeast(0)))
                    layout(primary.width + secondary.width, 1) {
                        primary.place(0, 0)
                        secondary.place(primary.width, 0)
                    }
                }
            }
        }
        if (onNew != null && columns >= 7) TuiButton("+", color = colors.onSurface, onClick = onNew)
        if (columns >= 4) {
            TuiButton("…", Modifier.tuiPopupAnchor(menuAnchor), color = colors.onSurface) { onOptions(menuAnchor) }
        }
    }
}

@Composable
private fun AcpDirectoryRow(
    directory: AcpDirectoryGroup,
    columns: Int,
    expanded: Boolean,
    runningFrame: String,
    onToggle: () -> Unit,
    onNew: () -> Unit,
) {
    val colors = TuiTheme.colorScheme
    val title = (if (expanded) "▾ " else "▸ ") + runningFrame + directory.title.singleLine()
    val disambig = directory.disambiguation?.takeIf(String::isNotBlank)?.let { " (${it.singleLine()})" }.orEmpty()
    Row(Modifier.fillMaxWidth().height(1).background(colors.surfaceContainer).padding(left = AcpDirectoryIndent)) {
        TuiPressable(modifier = Modifier.weight(1f), onClick = onToggle) { _, hovered, pressed ->
            Layout(
                content = {
                    EllipsizedText(
                        title, color = colors.onSurface,
                        textStyle = tuiInteractionTextStyle(hovered = hovered, pressed = pressed),
                    )
                    if (disambig.isNotEmpty()) {
                        EllipsizedText(
                            disambig, color = colors.onSurfaceVariant,
                            textStyle = TuiTheme.typography.supporting,
                        )
                    }
                },
            ) { measurables, constraints ->
                val width = constraints.maxWidth.coerceAtLeast(0)
                if (measurables.size == 1) {
                    val path = measurables[0].measure(constraints.copy(minWidth = 0, maxWidth = width))
                    layout(path.width, 1) { path.place(0, 0) }
                } else {
                    val titleWidth = title.terminalCellWidth()
                    val disambigWidth = disambig.terminalCellWidth()
                    val titleMax = if (titleWidth + disambigWidth <= width) titleWidth
                    else (width - minOf(disambigWidth, width / 2)).coerceAtLeast(0)
                    val path = measurables[0].measure(constraints.copy(minWidth = 0, maxWidth = titleMax))
                    val sub = measurables[1].measure(constraints.copy(minWidth = 0, maxWidth = (width - path.width).coerceAtLeast(0)))
                    layout(path.width + sub.width, 1) {
                        path.place(0, 0)
                        sub.place(path.width, 0)
                    }
                }
            }
        }
        if (columns >= 7) TuiButton("+", color = colors.onSurface, onClick = onNew)
    }
}

@Composable
private fun AcpSessionRow(
    session: AcpSessionSummary,
    columns: Int,
    selected: Boolean,
    runningFrame: String,
    onOpen: () -> Unit,
    onOpenMenu: (TuiPopupAnchor, IntOffset?) -> Unit,
) {
    val colors = TuiTheme.colorScheme
    val anchor = rememberTuiPopupAnchor()
    val maximumLabelColumns = columns - SessionGroupIndent - 2 // Leave room for the button brackets.
    val title = runningFrame + session.displayTitle().singleLine()
    val elapsed = (Clock.System.now() - session.updatedAt).inWholeSeconds.coerceAtLeast(0)
    val age = when {
        elapsed < 60 -> "now"
        elapsed < 3600 -> "${elapsed / 60}m ago"
        elapsed < 86400 -> "${elapsed / 3600}h ago"
        else -> "${elapsed / 86400}d ago"
    }
    val suffix = if (session.archived) " (archived) $age" else " $age"
    val titleColumns = maximumLabelColumns - suffix.terminalCellWidth()
    val label = buildAnnotatedString {
        if (titleColumns > 0) {
            append(title.ellipsizeToTerminalWidth(titleColumns))
            withStyle(SpanStyle(textStyle = TextStyle.Dim)) { append(suffix) }
        } else {
            append((title + suffix).ellipsizeToTerminalWidth(maximumLabelColumns))
        }
    }
    TuiButton(
        label,
        Modifier.fillMaxWidth().height(1)
            .background(if (selected) colors.secondaryContainer else colors.surfaceContainer)
            .padding(left = SessionGroupIndent).tuiPopupAnchor(anchor),
        color = if (selected) colors.onSecondaryContainer else colors.onSurface,
        selected = selected,
        interactionStyle = if (selected) TuiInteractionStyle.PreserveColors else TuiInteractionStyle.TerminalInvert,
        onSecondaryClick = { onOpenMenu(anchor, it) },
        onClick = onOpen,
    )
}

private const val AcpDirectoryIndent = 1
private const val SessionGroupIndent = 2

private data class AcpClientRowKey(val groupId: String)
private class ClientArchiveMenu(val key: AcpClientRowKey, val anchor: TuiPopupAnchor)
private data class AcpDirRowKey(val groupId: String, val cwd: String)

private fun String.singleLine(): String = replace('\r', '␍').replace('\n', '␊').replace('\t', '␉')

internal fun AcpSessionSummary.displayTitle(): String = title.ifBlank { "Session ${sessionId.value}" }

private data class CatalogEntryMenu(val id: AcpSessionId, val anchor: TuiPopupAnchor, val position: IntOffset?)

private class CatalogEdit(val session: AcpSessionSummary, val deleting: Boolean)
