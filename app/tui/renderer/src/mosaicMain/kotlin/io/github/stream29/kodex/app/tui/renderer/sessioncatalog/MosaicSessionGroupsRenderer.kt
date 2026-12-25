package io.github.stream29.kodex.app.tui.renderer.sessioncatalog

import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.CatalogPresentation
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.FoldedEnvironmentHints
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.SessionCatalogMenuOrigin
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.catalogWarningLabel
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.foldedHints

import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.drawBehind
import com.jakewharton.mosaic.layout.fillMaxHeight
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.onPointerHover
import com.jakewharton.mosaic.layout.onKeyEvent
import com.jakewharton.mosaic.layout.padding
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Layout
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.SubcomposeLayout
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.UnderlineStyle
import com.jakewharton.mosaic.ui.unit.IntSize
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.canStartSessionIn
import io.github.stream29.kodex.cli.app.SessionSidebarSide
import io.github.stream29.kodex.cli.app.SessionSidebarSplitterColumns
import io.github.stream29.kodex.cli.app.SidebarHoverPopupPositionProvider
import io.github.stream29.kodex.cli.app.SidebarHoverPopupTopRow
import io.github.stream29.kodex.app.tui.components.EllipsizedText
import io.github.stream29.kodex.app.tui.components.LazyColumn
import io.github.stream29.kodex.app.tui.components.LazyListState
import io.github.stream29.kodex.app.tui.components.RunningIndicatorFrames
import io.github.stream29.kodex.app.tui.components.TuiButton
import io.github.stream29.kodex.app.tui.components.TuiInteractionStyle
import io.github.stream29.kodex.app.tui.components.TuiPopup
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchorBounds
import io.github.stream29.kodex.app.tui.components.TuiPopupMenu
import io.github.stream29.kodex.app.tui.components.TuiPopupMenuItem
import io.github.stream29.kodex.app.tui.components.TuiPopupPositionProvider
import io.github.stream29.kodex.app.tui.components.TuiPressable
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.buttonWidth
import io.github.stream29.kodex.app.tui.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.frontend.component.widgets.components.formatPopupTimestamp
import io.github.stream29.kodex.app.tui.components.items
import io.github.stream29.kodex.app.tui.components.rememberLazyListState
import io.github.stream29.kodex.app.tui.components.rememberRunningIndicatorFrame
import io.github.stream29.kodex.app.tui.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.runningIndicatorLabel
import io.github.stream29.kodex.app.tui.renderer.components.terminalDiagnosticText
import io.github.stream29.kodex.app.tui.components.tuiInteractionTextStyle
import io.github.stream29.kodex.app.tui.components.tuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.wrapToTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.takeFirstFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlinx.coroutines.delay
import kotlinx.datetime.TimeZone

@Composable
public actual fun BoxScope.rememberMosaicSessionGroupsRenderer(
    columns: Int,
    modifier: Modifier,
    collapseOnEscape: Boolean,
    onOpenInteractiveOverlay: () -> Unit,
): MosaicSessionGroupsRenderer {
    val width = rememberUpdatedState(columns.coerceAtLeast(0))
    val panelModifier = rememberUpdatedState(modifier)
    val openOverlay = rememberUpdatedState(onOpenInteractiveOverlay)
    return remember(this, collapseOnEscape) {
        MosaicSessionGroupsRendererImpl(this, width, panelModifier, collapseOnEscape) { openOverlay.value() }
    }
}

private class MosaicSessionGroupsRendererImpl(
    private val host: BoxScope,
    private val columns: State<Int>,
    private val panelModifier: State<Modifier>,
    private val collapseOnEscape: Boolean,
    private val onOpenInteractiveOverlay: () -> Unit,
) : MosaicSessionGroupsRenderer {
    private val entryMenu = HostOverlaySlot()
    private var archiveMenu by mutableStateOf<ArchiveMenu?>(null)
    private var pathHover by mutableStateOf<GroupPathHover?>(null)

    @Composable
    override fun Panel(
        rows: List<SessionGroupRow>,
        title: String,
        showArchived: Boolean,
        showScheduled: Boolean,
        onShowArchived: (Boolean) -> Unit,
        onShowScheduled: ((Boolean) -> Unit)?,
        onNewSession: (() -> Unit)?,
        onToggleGroup: (SessionGroupKey) -> Unit,
        onNewInGroup: (SessionGroupKey) -> Unit,
        onLimit: (SessionGroupRow.Limit) -> Unit,
        onOpen: (SessionGroupRow.Entry) -> Unit,
        onContextMenu: (SessionGroupRow.Entry, SessionCatalogMenuOrigin) -> Unit,
        onToggleEnvironment: (String) -> Unit,
        onNewInEnvironment: (String) -> Unit,
        onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit,
        onIdleLimit: (SessionGroupRow.IdleLimit) -> Unit,
        onRetry: () -> Unit,
        onCollapse: (() -> Unit)?,
    ) {
        val width = columns.value
        if (width == 0) return
        val listState = rememberLazyListState()
        val visibleKeys = remember(listState) {
            derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy<Set<Any>>()) {
                listState.layoutInfo.visibleItemsInfo.mapTo(mutableSetOf()) { it.key }
            }
        }
        val panelMenuAnchor = rememberTuiPopupAnchor()
        val archived = rememberUpdatedState(showArchived)
        val scheduled = rememberUpdatedState(showScheduled)
        val toggleArchived = rememberUpdatedState(onShowArchived)
        val toggleScheduled = rememberUpdatedState(onShowScheduled)
        val reader = LocalAgentSummaryReader.current
        val hasVisibleRunning by remember(listState, rows, reader) {
            derivedStateOf {
                listState.layoutInfo.visibleItemsInfo.any { visible ->
                    when (val row = rows.getOrNull(visible.index)) {
                        is SessionGroupRow.EnvironmentHeader -> row.hasDisplayRunning && !row.expanded
                        is SessionGroupRow.TaskEnvironmentHeader -> !row.expanded && row.memberIds.any { reader.readSummary(it)?.displayRunning == true }
                        is SessionGroupRow.Header -> row.hasDisplayRunning && !row.expanded
                        is SessionGroupRow.Entry -> reader.readSummary(row.agentId)?.displayRunning == true
                        else -> false
                    }
                }
            }
        }
        val runningFrame = rememberRunningIndicatorFrame(hasVisibleRunning)
        DisposableEffect(this, title) {
            onDispose {
                archiveMenu = null
                pathHover = null
            }
        }
        Column(
            panelModifier.value.width(width).fillMaxHeight().background(TuiTheme.colorScheme.surfaceContainer)
                .onKeyEvent { event ->
                    if (!collapseOnEscape || onCollapse == null || event.key != "Escape" ||
                        event.alt || event.ctrl || event.shift
                    ) false
                    else { onCollapse(); true }
                },
        ) {
            SessionsPanelHeader(title, width, onNewSession, panelMenuAnchor, onCollapse) {
                if (panelMenuAnchor.isPlaced) {
                    onOpenInteractiveOverlay()
                    pathHover = null
                    archiveMenu = ArchiveMenu(panelMenuAnchor, archived, scheduled, toggleScheduled,
                        { toggleArchived.value(!archived.value) })
                }
            }
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f), state = listState) {
                items(rows, key = SessionGroupRow::mosaicKey, contentType = SessionGroupRow::mosaicType) { row ->
                    when (row) {
                        SessionGroupRow.Loading -> SessionCatalogLoadingIndicator(if (title == "Tasks") "Loading tasks…" else "Loading sessions…")
                        SessionGroupRow.Empty -> EllipsizedText(
                            if (title == "Tasks") "No tasks" else "No persisted sessions",
                            color = TuiTheme.colorScheme.onSurface,
                        )
                        is SessionGroupRow.Failed -> Text(
                            row.message.terminalDiagnosticText().wrapToTerminalWidth(width).joinToString("\n"),
                            color = TuiTheme.colorScheme.error,
                        )
                        SessionGroupRow.Retry -> PanelAction("Retry", 0, onRetry)
                        is SessionGroupRow.TaskHeader -> EllipsizedText(
                            catalogHeaderLabel(width, prefix = "", name = row.title, suffix = " (${row.count})"),
                            textStyle = TuiTheme.typography.headline,
                        )
                        is SessionGroupRow.EnvironmentHeader -> EnvironmentHeader(
                            row, width, runningFrame, onToggleEnvironment, onNewInEnvironment,
                        )
                        is SessionGroupRow.TaskEnvironmentHeader -> TaskEnvironmentHeader(
                            row, width, runningFrame, onToggleTaskEnvironment,
                        )
                        is SessionGroupRow.Header -> GroupHeader(
                            row, width, runningFrame, listState, onToggleGroup, onNewInGroup,
                        )
                        is SessionGroupRow.LoadingEntries -> Row(Modifier.padding(left = SessionGroupIndent)) {
                            SessionCatalogLoadingIndicator()
                        }
                        is SessionGroupRow.Entry -> {
                            val summary = readSummary(row.agentId)
                            val frame = if (summary?.displayRunning == true) runningFrame.value else RunningIndicatorFrames.first()
                            val indent = if (row.taskStatus == null) SessionGroupIndent else SessionDirectoryIndent
                            if (summary == null || width <= indent + 2) {
                                Text("", modifier = Modifier.height(1))
                            } else {
                                SessionCatalogRow(
                                    entry = CatalogPresentation(row, summary),
                                    rowKey = row.mosaicKey(),
                                    visibleKeys = visibleKeys,
                                    maximumLabelColumns = width - indent - 2,
                                    runningIndicatorFrame = frame,
                                    indentColumns = indent,
                                    selected = row.selected,
                                    onClick = { onOpen(row) },
                                    onOpenContextMenu = { anchor, position ->
                                        val origin = MosaicCatalogOrigin(anchor, position) { listState.contains(row) }
                                        if (origin.isPlaced) {
                                            onOpenInteractiveOverlay()
                                            pathHover = null
                                            onContextMenu(row, origin)
                                        }
                                    },
                                )
                            }
                        }
                        is SessionGroupRow.Limit -> PanelAction(limitLabel(row.hiddenCount), SessionGroupIndent) { onLimit(row) }
                        is SessionGroupRow.IdleLimit -> PanelAction(limitLabel(row.hiddenCount), SessionGroupIndent) { onIdleLimit(row) }
                    }
                }
            }
        }
    }

    @Composable
    private fun EnvironmentHeader(
        row: SessionGroupRow.EnvironmentHeader,
        width: Int,
        runningFrame: State<String>,
        onToggleEnvironment: (String) -> Unit,
        onNewInEnvironment: (String) -> Unit,
    ) {
        val colors = TuiTheme.colorScheme
        val warningLabel = row.status.catalogWarningLabel
        val statusSuffix = warningLabel?.let { " (${it.lowercase()})" }.orEmpty()
        val newFits = row.environmentId.isNotBlank() && width >= 7
        val titleWidth = width - if (newFits) buttonWidth("+") else 0
        val titleFits = titleWidth > 0
        Row(Modifier.fillMaxWidth().height(1).background(colors.surfaceContainerHigh)) {
            TuiPressable(
                modifier = Modifier.weight(1f),
                enabled = titleFits,
                onClick = { onToggleEnvironment(row.environmentId) },
            ) { isFocused, hovered, pressed ->
                val showSpinner = !row.expanded && row.hasDisplayRunning
                val showError = !row.expanded && row.hasError
                val errorSuffix = if (showError) " [Error]" else ""
                val countSuffix = if (row.expanded) "" else " (${row.directoryCount})"
                val label = catalogHeaderLabel(
                    columns = titleWidth,
                    prefix = (if (row.expanded) "▾ " else "▸ ") + if (showSpinner) runningFrame.value else "",
                    name = row.title.visiblePathText(),
                    suffix = statusSuffix + errorSuffix + countSuffix,
                )
                EllipsizedText(
                    value = label,
                    color = if (warningLabel != null || showError) colors.error else colors.onSurfaceVariant,
                    textStyle = tuiInteractionTextStyle(
                        hovered = hovered, pressed = pressed, focused = isFocused,
                        interactionStyle = TuiInteractionStyle.PreserveColors,
                    ),
                    underlineStyle = if (isFocused) UnderlineStyle.Straight else UnderlineStyle.Unspecified,
                )
            }
            if (newFits) {
                TuiButton(
                    label = "+", color = colors.onSurface, enabled = canStartSessionIn(row.environmentId, row.status),
                    onClick = { onNewInEnvironment(row.environmentId) },
                )
            }
        }
    }

    @Composable
    private fun TaskEnvironmentHeader(
        row: SessionGroupRow.TaskEnvironmentHeader,
        width: Int,
        runningFrame: State<String>,
        onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit,
    ) {
        val hints = foldedHints(row.expanded, row.memberIds.asSequence())
        CatalogEnvironmentHeader(
            title = row.title,
            environmentStatus = row.environmentStatus,
            expanded = row.expanded,
            hints = hints,
            count = row.taskCount,
            width = width,
            runningFrame = runningFrame,
            onToggle = { onToggleTaskEnvironment(row.key) },
        )
    }

    @Composable
    private fun GroupHeader(
        row: SessionGroupRow.Header,
        width: Int,
        runningFrame: State<String>,
        listState: LazyListState,
        onToggleGroup: (SessionGroupKey) -> Unit,
        onNewInGroup: (SessionGroupKey) -> Unit,
    ) {
        val colors = TuiTheme.colorScheme
        val pathAnchor = rememberTuiPopupAnchor()
        val envName = row.environmentLabel?.takeIf(String::isNotBlank) ?: "Unknown".takeIf { row.environmentId.isNotBlank() }
        fun isVisible(): Boolean = listState.contains(row)
        fun clearHover() {
            if (pathHover?.anchor === pathAnchor) pathHover = null
        }
        var hovered by remember { mutableStateOf(false) }
        LaunchedEffect(hovered, row.cwd, envName) {
            if (hovered) {
                delay(350)
                if (pathAnchor.isPlaced && isVisible() &&
                    archiveMenu == null && !entryMenu.isPublished
                ) {
                    val hoverText = if (envName == null) row.cwd else "${envName.visiblePathText()}:${row.cwd}"
                    pathHover = GroupPathHover(pathAnchor, hoverText, ::isVisible)
                }
            }
        }
        DisposableEffect(pathAnchor) { onDispose { clearHover() } }
        Row(
            Modifier.fillMaxWidth().height(1).tuiPopupAnchor(pathAnchor)
                .background(colors.surfaceContainer)
                .padding(left = SessionDirectoryIndent),
        ) {
            val newFits = width >= 7
            val titleFits = width > SessionDirectoryIndent + (if (newFits) 3 else 0)
            TuiPressable(
                modifier = Modifier.weight(1f).onPointerHover(
                    onPointerEnter = { hovered = true },
                    onPointerExit = { hovered = false; clearHover() },
                ),
                enabled = titleFits,
                onClick = { onToggleGroup(row.key) },
            ) { isFocused, over, pressed ->
                val showSpinner = !row.expanded && row.hasDisplayRunning
                val showError = !row.expanded && row.hasError
                val errorSuffix = if (showError) " [Error]" else ""
                val title = (if (row.expanded) "▾ " else "▸ ") + runningIndicatorLabel(
                    name = row.title.visiblePathText() + errorSuffix,
                    running = showSpinner,
                    frame = if (showSpinner) runningFrame.value else "",
                )
                val trailingLabel = row.subtitle?.takeIf(String::isNotBlank)?.let { " (${it.visiblePathText()})" }
                val underline = if (isFocused) UnderlineStyle.Straight else UnderlineStyle.Unspecified
                Layout(
                    content = {
                        EllipsizedText(
                            value = title,
                            color = if (showError) colors.error else colors.onSurface,
                            textStyle = tuiInteractionTextStyle(
                                hovered = over, pressed = pressed, focused = isFocused,
                                interactionStyle = TuiInteractionStyle.PreserveColors,
                            ),
                            underlineStyle = underline,
                        )
                        if (trailingLabel != null) {
                            EllipsizedText(
                                value = trailingLabel,
                                color = colors.onSurfaceVariant,
                                textStyle = TuiTheme.typography.supporting,
                                underlineStyle = underline,
                            )
                        }
                    },
                ) { measurables, constraints ->
                    val maxWidth = constraints.maxWidth.coerceAtLeast(0)
                    if (measurables.size == 1) {
                        val titlePlaceable = measurables[0].measure(constraints.copy(minWidth = 0, maxWidth = maxWidth))
                        layout(titlePlaceable.width, titlePlaceable.height) {
                            titlePlaceable.place(0, 0)
                        }
                    } else {
                        val titleDesired = title.terminalCellWidth()
                        val trailingDesired = trailingLabel!!.terminalCellWidth()
                        val titleMax = if (titleDesired + trailingDesired <= maxWidth) {
                            titleDesired
                        } else {
                            val reservedForTrailing = minOf(trailingDesired, maxWidth / 2)
                            (maxWidth - reservedForTrailing).coerceAtLeast(0)
                        }
                        val titlePlaceable = measurables[0].measure(constraints.copy(minWidth = 0, maxWidth = titleMax))
                        val trailingMax = (maxWidth - titlePlaceable.width).coerceAtLeast(0)
                        val trailingPlaceable = measurables[1].measure(constraints.copy(minWidth = 0, maxWidth = trailingMax))
                        layout(
                            width = titlePlaceable.width + trailingPlaceable.width,
                            height = maxOf(titlePlaceable.height, trailingPlaceable.height),
                        ) {
                            titlePlaceable.place(0, 0)
                            trailingPlaceable.place(titlePlaceable.width, 0)
                        }
                    }
                }
            }
            if (newFits) {
                TuiButton(
                    label = "+", color = colors.onSurface,
                    enabled = canStartSessionIn(row.environmentId, row.environmentStatus),
                    onClick = { onNewInGroup(row.key) },
                )
            }
        }
    }

    @Composable
    override fun ContextMenu(
        row: SessionGroupRow.Entry,
        origin: SessionCatalogMenuOrigin,
        onDismiss: () -> Unit,
        onRename: (() -> Unit)?,
        onDelete: (() -> Unit)?,
        deleteEnabled: Boolean,
        onCopyId: (() -> Unit)?,
        onSetArchived: ((AgentId, Boolean) -> Unit)?,
    ) {
        val native = origin as MosaicCatalogOrigin
        entryMenu.Publish {
            val summary = readSummary(row.agentId) ?: return@Publish
            if (native.isPlaced) key(native) {
                val timeZone = TimeZone.currentSystemDefault()
                with(host) {
                    SessionCatalogContextMenuPopup(
                        entry = CatalogPresentation(row, summary),
                        anchor = native.anchor,
                        clickPosition = native.clickPosition,
                        createdAt = summary.createdAt?.value?.let { formatPopupTimestamp(it, timeZone) },
                        updatedAt = summary.updatedAt?.value?.let { formatPopupTimestamp(it, timeZone) },
                        onDismissRequest = onDismiss,
                        onRename = onRename,
                        onDelete = onDelete,
                        deleteEnabled = deleteEnabled,
                        onCopyId = onCopyId,
                        onSetArchived = onSetArchived,
                    )
                }
            }
        }
    }

    @Composable
    override fun Overlays() = with(host) {
        val groupMenu = archiveMenu
        val hover = pathHover
        if (hover != null) {
            val valid = hover.isPlaced
            LaunchedEffect(hover, valid) {
                if (!valid && pathHover === hover) pathHover = null
            }
            if (valid && groupMenu == null && !entryMenu.isPublished) {
                val colors = TuiTheme.colorScheme
                val path = hover.path.visiblePathText()
                TuiPopup(
                    anchor = hover.anchor,
                    positionProvider = GroupPathPopupPosition,
                    modifier = Modifier.drawBehind { drawRect(char = ' ', textStyle = TextStyle.Empty) }
                        .background(colors.surfaceContainerHigh),
                ) {
                    // Measure against the popup host's side budget, not the sidebar's width.
                    SubcomposeLayout { constraints ->
                        if (constraints.maxWidth == 0 || constraints.maxHeight == 0) {
                            layout(0, 0) {}
                        } else {
                            val wrapped = path.wrapToTerminalWidth(constraints.maxWidth)
                                .take(constraints.maxHeight).joinToString("\n")
                            val text = subcompose(Unit) { Text(wrapped, color = colors.onSurface) }
                                .single().measure(constraints)
                            layout(text.width, text.height) { text.place(0, 0) }
                        }
                    }
                }
            }
        }
        if (groupMenu != null) {
            val valid = groupMenu.isPlaced
            LaunchedEffect(groupMenu, valid) {
                if (!valid) dismissArchiveMenu(groupMenu)
            }
            if (valid && !entryMenu.isPublished) key(groupMenu) {
                TuiPopupMenu(
                    expanded = true,
                    anchor = groupMenu.anchor,
                    onDismissRequest = { dismissArchiveMenu(groupMenu) },
                    backgroundColor = TuiTheme.colorScheme.surfaceContainer,
                ) {
                    TuiPopupMenuItem(
                        key = "show-archived",
                        dismissOnClick = false,
                        onClick = {
                            if (groupMenu.isPlaced && dismissArchiveMenu(groupMenu)) groupMenu.onArchive()
                        },
                    ) { Text((if (groupMenu.archived.value) "[x] " else "[ ] ") + "Show archived") }
                    if (groupMenu.toggleSchedule.value != null) {
                        TuiPopupMenuItem(key = "show-scheduled", dismissOnClick = false, onClick = {
                            if (groupMenu.isPlaced && dismissArchiveMenu(groupMenu)) {
                                groupMenu.toggleSchedule.value?.invoke(!groupMenu.scheduled.value)
                            }
                        }) { Text((if (groupMenu.scheduled.value) "[x] " else "[ ] ") + "Show scheduled") }
                    }
                }
            }
        }
        entryMenu.Render()
    }

    private fun dismissArchiveMenu(expected: ArchiveMenu): Boolean {
        if (archiveMenu !== expected) return false
        archiveMenu = null
        return true
    }
}

private object GroupPathPopupPosition : TuiPopupPositionProvider by
    SidebarHoverPopupPositionProvider(SessionSidebarSide.Left, Int.MAX_VALUE, Int.MAX_VALUE) {
    override fun calculateMaximumSize(anchorBounds: TuiPopupAnchorBounds, surfaceSize: IntSize): IntSize {
        val left = anchorBounds.position.x - SessionSidebarSplitterColumns
        val right = surfaceSize.width - anchorBounds.position.x - anchorBounds.size.width - SessionSidebarSplitterColumns
        return IntSize(
            // Let the shared position provider flip if the measured text only fits on the left.
            width = maxOf(left, right).coerceIn(0, surfaceSize.width),
            height = (surfaceSize.height - SidebarHoverPopupTopRow).coerceAtLeast(0),
        )
    }
}

/** The shared content owns the request; this only moves its drawing to the Mosaic host. */
internal class HostOverlaySlot {
    private var content by mutableStateOf<State<@Composable () -> Unit>?>(null)
    val isPublished: Boolean get() = content != null

    @Composable
    fun Publish(draw: @Composable () -> Unit) {
        val latestDraw = rememberUpdatedState(draw)
        DisposableEffect(this, latestDraw) {
            content = latestDraw
            onDispose { if (content === latestDraw) content = null }
        }
    }

    @Composable
    fun Render() {
        content?.value?.invoke()
    }
}

private class ArchiveMenu(
    val anchor: TuiPopupAnchor,
    val archived: State<Boolean>,
    val scheduled: State<Boolean>,
    val toggleSchedule: State<((Boolean) -> Unit)?>,
    val onArchive: () -> Unit,
) {
    val isPlaced: Boolean get() = anchor.isPlaced
}

private class GroupPathHover(
    val anchor: TuiPopupAnchor,
    val path: String,
    private val isVisible: () -> Boolean,
) {
    val isPlaced: Boolean get() = anchor.isPlaced && isVisible()
}

@Composable
private fun SessionsPanelHeader(
    title: String,
    width: Int,
    onNewSession: (() -> Unit)?,
    menuAnchor: TuiPopupAnchor,
    onCollapse: (() -> Unit)?,
    onOptions: () -> Unit,
) {
    val colors = TuiTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(1).background(colors.surfaceContainerHigh)) {
        EllipsizedText(
            value = title,
            modifier = Modifier.weight(1f),
            color = colors.onSurface,
            textStyle = TuiTheme.typography.headline,
        )
        val collapse = onCollapse?.takeIf { width >= 3 }
        val available = width - if (collapse != null) 3 else 0
        if (available >= 6 && onNewSession != null) TuiButton(label = "+", color = colors.onSurface, onClick = onNewSession)
        if (available >= 3) {
            TuiButton(label = "…", color = colors.onSurface, modifier = Modifier.tuiPopupAnchor(menuAnchor), onClick = onOptions)
        }
        if (collapse != null) TuiButton(label = "—", color = colors.onSurface, onClick = collapse)
    }
}

private const val SessionDirectoryIndent = 1
private const val SessionGroupIndent = 2

@Composable
private fun PanelAction(label: String, indent: Int, onClick: () -> Unit) {
    TuiPressable(modifier = Modifier.fillMaxWidth().height(1).padding(left = indent), onClick = onClick) { focused, hovered, pressed ->
        EllipsizedText(
            value = label,
            color = TuiTheme.colorScheme.onSurfaceVariant,
            textStyle = tuiInteractionTextStyle(hovered = hovered, pressed = pressed, focused = focused),
        )
    }
}

@Composable
internal fun CatalogEnvironmentHeader(
    title: String,
    environmentStatus: EnvironmentStatus?,
    expanded: Boolean,
    hints: FoldedEnvironmentHints,
    count: Int,
    width: Int,
    runningFrame: State<String>,
    onToggle: () -> Unit,
) {
    val colors = TuiTheme.colorScheme
    val warningLabel = environmentStatus.catalogWarningLabel
    val statusSuffix = warningLabel?.let { " (${it.lowercase()})" }.orEmpty()
    val countSuffix = " ($count)"
    val showSpinner = hints.running
    val showError = hints.error
    Row(Modifier.fillMaxWidth().height(1).background(colors.surfaceContainerHigh)) {
        TuiPressable(
            modifier = Modifier.weight(1f),
            enabled = width > 0,
            onClick = onToggle,
        ) { isFocused, hovered, pressed ->
            val errorSuffix = if (showError) " [Error]" else ""
            val label = catalogHeaderLabel(
                columns = width,
                prefix = (if (expanded) "▾ " else "▸ ") + if (showSpinner) runningFrame.value else "",
                name = title.visiblePathText(),
                suffix = statusSuffix + errorSuffix + countSuffix,
            )
            EllipsizedText(
                value = label,
                color = if (warningLabel != null || showError) colors.error else colors.onSurfaceVariant,
                textStyle = tuiInteractionTextStyle(
                    hovered = hovered, pressed = pressed, focused = isFocused,
                    interactionStyle = TuiInteractionStyle.PreserveColors,
                ),
                underlineStyle = if (isFocused) UnderlineStyle.Straight else UnderlineStyle.Unspecified,
            )
        }
    }
}

private fun catalogHeaderLabel(columns: Int, prefix: String, name: String, suffix: String): String {
    val remaining = columns - prefix.terminalCellWidth()
    if (remaining <= 0) return prefix.takeFirstFittingTerminalWidth(columns)
    val nameWidth = remaining - suffix.terminalCellWidth()
    return if (nameWidth >= 0) {
        prefix + name.ellipsizeToTerminalWidth(nameWidth) + suffix
    } else {
        prefix + (name + suffix).ellipsizeToTerminalWidth(remaining)
    }
}

private fun limitLabel(hiddenCount: Int?): String = hiddenCount?.let { "Show more ($it)" } ?: "Show less"

private enum class GroupRowType {
    Loading, Empty, Failed, Retry, TaskHeader, EnvironmentHeader, TaskEnvironmentHeader, Header, LoadingEntries, Entry,
    Limit, IdleLimit,
}

private data class EnvRowKey(val environmentId: String)

private data class TaskEnvRowKey(val key: TaskEnvironmentKey)

private data class CwdRowKey(val type: GroupRowType, val key: SessionGroupKey)
private data class LimitRowKey(val key: SessionGroupKey, val showMore: Boolean)
private data class IdleLimitRowKey(val showMore: Boolean)

private fun SessionGroupRow.mosaicType(): GroupRowType = when (this) {
    SessionGroupRow.Loading -> GroupRowType.Loading
    SessionGroupRow.Empty -> GroupRowType.Empty
    is SessionGroupRow.Failed -> GroupRowType.Failed
    SessionGroupRow.Retry -> GroupRowType.Retry
    is SessionGroupRow.TaskHeader -> GroupRowType.TaskHeader
    is SessionGroupRow.EnvironmentHeader -> GroupRowType.EnvironmentHeader
    is SessionGroupRow.TaskEnvironmentHeader -> GroupRowType.TaskEnvironmentHeader
    is SessionGroupRow.Header -> GroupRowType.Header
    is SessionGroupRow.LoadingEntries -> GroupRowType.LoadingEntries
    is SessionGroupRow.Entry -> GroupRowType.Entry
    is SessionGroupRow.Limit -> GroupRowType.Limit
    is SessionGroupRow.IdleLimit -> GroupRowType.IdleLimit
}

private fun SessionGroupRow.mosaicKey(): Any = when (this) {
    SessionGroupRow.Loading, SessionGroupRow.Empty,
    is SessionGroupRow.Failed, SessionGroupRow.Retry -> mosaicType()
    is SessionGroupRow.TaskHeader -> status
    is SessionGroupRow.EnvironmentHeader -> EnvRowKey(environmentId)
    is SessionGroupRow.TaskEnvironmentHeader -> TaskEnvRowKey(key)
    is SessionGroupRow.Header -> CwdRowKey(GroupRowType.Header, key)
    is SessionGroupRow.LoadingEntries -> CwdRowKey(GroupRowType.LoadingEntries, key)
    is SessionGroupRow.Entry -> agentId
    is SessionGroupRow.Limit -> LimitRowKey(key, hiddenCount != null)
    is SessionGroupRow.IdleLimit -> IdleLimitRowKey(hiddenCount != null)
}

private fun LazyListState.contains(row: SessionGroupRow): Boolean {
    val key = row.mosaicKey()
    return layoutInfo.visibleItemsInfo.any { it.key == key }
}

internal fun String.visiblePathText(): String = replace('\r', '␍').replace('\n', '␊').replace('\t', '␉')
