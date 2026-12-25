package io.github.stream29.kodex.cli.schedules

import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Spacer
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.*
import io.github.stream29.kodex.app.schedules.view.ScheduleDialogHost
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogActions
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogContent
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.app.tui.renderer.sessioncatalog.CatalogEnvironmentHeader
import io.github.stream29.kodex.app.tui.renderer.sessioncatalog.HostOverlaySlot
import io.github.stream29.kodex.app.tui.renderer.sessioncatalog.MosaicCatalogOrigin
import io.github.stream29.kodex.app.tui.renderer.sessioncatalog.visiblePathText
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog.foldedHints
import io.github.stream29.kodex.utils.terminaltext.takeLastFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth

@Composable
public actual fun BoxScope.rememberMosaicSchedulesCatalog(
    viewModel: SchedulesCatalogViewModel,
    onFailure: (Throwable) -> Unit,
): MosaicSchedulesCatalogRenderer = rememberMosaicSchedulesSidebar(viewModel, emptyList(), null, onFailure)

/** Mount [MosaicSchedulesCatalogRenderer.Overlays] at the root popup host. */
@Composable
public actual fun BoxScope.rememberMosaicSchedulesSidebar(
    viewModel: SchedulesCatalogViewModel,
    environments: List<EnvironmentDescriptor>,
    onCollapse: (() -> Unit)?,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((String) -> Unit)?,
    onOpenInteractiveOverlay: () -> Unit,
): MosaicSchedulesCatalogRenderer {
    val report = rememberUpdatedState(onFailure)
    val collapse = rememberUpdatedState(onCollapse)
    val labels = remember(environments) {
        environments.associateBy { it.environmentId.value }
    }
    val names = rememberUpdatedState(labels)
    val copy = rememberUpdatedState(onCopyId)
    val openOverlay = rememberUpdatedState(onOpenInteractiveOverlay)
    return remember(this, viewModel) { SchedulesRenderer(this, viewModel, names, collapse, copy, openOverlay) { report.value(it) } }
}

private class SchedulesRenderer(
    private val host: BoxScope,
    private val model: SchedulesCatalogViewModel,
    private val inventory: State<Map<String, EnvironmentDescriptor>>,
    private val collapse: State<(() -> Unit)?>,
    private val copy: State<((String) -> Unit)?>,
    private val openOverlay: State<() -> Unit>,
    private val onFailure: (Throwable) -> Unit,
) : MosaicSchedulesCatalogRenderer {
    private val overlays = HostOverlaySlot()
    private var menu by mutableStateOf<ScheduleMenu?>(null)
    private var dialog by mutableStateOf<ScheduleDialogHandle?>(null)

    @Composable
    override fun Content(columns: Int) {
        if (columns <= 0) return
        SchedulesCatalogContent(
            model, onFailure,
            onCopyId = copy.value,
        ) { state, actions ->
            val list = rememberLazyListState()
            val collapsedEnvironments = remember { mutableStateMapOf<String, Unit>() }
            fun openMenu(target: ScheduleRowTarget, anchor: TuiPopupAnchor, click: IntOffset?) {
                val origin = MosaicCatalogOrigin(anchor, click) {
                    list.layoutInfo.visibleItemsInfo.any { it.key == target }
                }
                if (origin.isPlaced) {
                    openOverlay.value()
                    menu = ScheduleMenu(target, origin)
                }
            }
            val colors = TuiTheme.colorScheme
            Column(Modifier.fillMaxSize().background(colors.surfaceContainer)) {
                Row(Modifier.fillMaxWidth().background(colors.surfaceContainerHigh)) {
                    EllipsizedText("Schedules", Modifier.weight(1f), textStyle = TuiTheme.typography.headline)
                    collapse.value?.let { onCollapse -> TuiButton("‹", onClick = onCollapse) }
                }
                if (state.loadError != null) {
                    TuiButton("Retry", onClick = actions::refresh)
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list) {
                    listOfNotNull(state.loadError, state.actionError?.takeIf { dialog == null }).forEach { diagnostic ->
                        for (line in diagnostic.terminalDiagnosticText().wrapToTerminalWidth(columns)) {
                            item { Text(line.ifEmpty { " " }, color = colors.error) }
                        }
                    }
                    if (state.actionError != null && dialog == null) item {
                        TuiButton("Dismiss error", onClick = model::clearActionError)
                    }
                    if (state.loading) item { EllipsizedText("Loading schedules…") }
                    if (!state.loading && state.groups.isEmpty() && state.loadError == null) item { Text("No schedules") }
                    for (environment in state.groups) {
                        val environmentId = environment.environmentId
                        val environmentExpanded = environmentId !in collapsedEnvironments
                        item(key = EnvironmentRowKey(environmentId)) {
                            val descriptor = inventory.value[environmentId]
                            val hints = foldedHints(environmentExpanded, environment.sessions.asSequence().map { it.rootAgentId })
                            val runningFrame = rememberRunningIndicatorFrame(hints.running)
                            CatalogEnvironmentHeader(
                                title = descriptor?.displayName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel,
                                environmentStatus = descriptor?.status,
                                expanded = environmentExpanded,
                                hints = hints,
                                count = environment.sessions.size,
                                width = columns,
                                runningFrame = runningFrame,
                                onToggle = {
                                    if (environmentExpanded) collapsedEnvironments[environmentId] = Unit
                                    else collapsedEnvironments.remove(environmentId)
                                },
                            )
                        }
                        if (!environmentExpanded) continue
                        for (session in environment.sessions) {
                            val sessionTarget = ScheduleRowTarget.Session(session.rootAgentId)
                            item(key = sessionTarget) {
                                val summary = readSummary(session.rootAgentId) ?: return@item
                                val resolved = resolveSessionEnvironment(environmentId, summary)
                                val disclosure = if (session.expanded) "▾" else "▸ (${session.scheduleCount})"
                                val frame by rememberRunningIndicatorFrame(summary.displayRunning == true)
                                ScheduleSidebarRow(
                                    columns, depth = 1,
                                    title = runningIndicatorLabel(summary.displayTitle().visiblePathText(), summary.displayRunning == true, frame),
                                    disclosure = disclosure,
                                    onToggle = { actions.toggleSession(session.rootAgentId) },
                                    onOpen = { actions.openSession(session.rootAgentId) },
                                    onMenu = { anchor, click -> openMenu(sessionTarget, anchor, click) },
                                ) { metadataWidth ->
                                    if (metadataWidth > 0) {
                                        if (summary.pendingReply == PendingReply.User) ScheduleMetadata("Awaiting reply")
                                        if (summary.hasError == true) {
                                            EllipsizedText("Error", color = colors.error, textStyle = TuiTheme.typography.supporting)
                                        }
                                        if (resolved.offline) {
                                            EllipsizedText("Offline", color = colors.error, textStyle = TuiTheme.typography.supporting)
                                        }
                                        val directoryLabel = formatScheduleDirectory(
                                            path = summary.cwd?.value?.path,
                                            crossEnvironmentName = resolved.crossEnvironmentName,
                                            width = metadataWidth,
                                        )
                                        if (directoryLabel.isNotEmpty()) ScheduleMetadata(directoryLabel)
                                    }
                                }
                            }
                            if (session.expanded) for (item in session.items) {
                                val target = ScheduleRowTarget.Item(session.rootAgentId, item.scheduleId)
                                item(key = target) {
                                    ScheduleSidebarRow(
                                        columns, depth = 2, title = item.title().visiblePathText(),
                                        onOpen = { actions.openSession(session.rootAgentId) },
                                        onMenu = { anchor, click -> openMenu(target, anchor, click) },
                                    ) { metadataWidth -> ScheduleItemMetadata(item, metadataWidth) }
                                }
                            }
                        }
                    }
                }
            }
            overlays.Publish {
                with(host) {
                    MenusAndDialogs(state, actions)
                }
            }
        }
    }

    @Composable
    override fun Overlays() = overlays.Render()

    private fun resolveSessionEnvironment(
        groupEnvironmentId: String,
        summary: AgentSummary,
    ): ResolvedSessionEnvironment {
        val cwd = summary.cwd?.value
        val effectiveEnvironmentId = cwd?.environmentId ?: groupEnvironmentId
        val crossEnvironment = cwd != null && cwd.environmentId != groupEnvironmentId
        val descriptor = inventory.value[effectiveEnvironmentId]
        val environmentName = descriptor?.displayName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel
        val offline = descriptor?.status?.let { it != EnvironmentStatus.Online }
            ?: (effectiveEnvironmentId == groupEnvironmentId && summary.online == false)
        return ResolvedSessionEnvironment(
            environmentName = environmentName,
            crossEnvironmentName = environmentName.takeIf { crossEnvironment },
            offline = offline,
        )
    }

    @Composable
    private fun BoxScope.MenusAndDialogs(state: SchedulesCatalogState, actions: SchedulesCatalogActions) {
        val reader = LocalAgentSummaryReader.current
        menu?.let { opening ->
            val target = opening.target
            val located = state.locateSession(target.rootAgentId)
            val session = located?.second
            val item = if (target is ScheduleRowTarget.Item) session?.visibleItem(target.id) else null
            val valid = opening.origin.isPlaced && session != null &&
                (target is ScheduleRowTarget.Session || item != null)
            fun dismiss() { if (menu === opening) menu = null }
            LaunchedEffect(opening, valid) { if (!valid) dismiss() }
            if (valid) key(opening) {
                val infoWidth = (LocalTerminalState.current.size.columns - buttonWidth("")).coerceAtLeast(1)
                fun consume(command: (ScheduleSessionGroup) -> Unit) {
                    if (menu !== opening || !opening.origin.isPlaced) return
                    val live = model.state.value.session(target.rootAgentId) ?: return
                    if (target is ScheduleRowTarget.Item && live.visibleItem(target.id) == null) return
                    dismiss()
                    command(live)
                }
                TuiContextMenu(
                    expanded = true, anchor = opening.origin.anchor, clickPosition = opening.origin.clickPosition,
                    onDismissRequest = ::dismiss, backgroundColor = TuiTheme.colorScheme.surfaceContainer,
                ) {
                    fun action(label: String, command: (ScheduleSessionGroup) -> Unit) {
                        TuiPopupMenuItem(key = label, dismissOnClick = false, onClick = { consume(command) }) { Text(label) }
                    }
                    when (target) {
                        is ScheduleRowTarget.Session -> {
                            val (groupEnvironmentId, row) = checkNotNull(located)
                            val summary = reader.readSummary(target.rootAgentId) ?: return@TuiContextMenu
                            val resolved = resolveSessionEnvironment(groupEnvironmentId, summary)
                            val projection = actions.sessionMenu(row, summary, resolved.environmentName, resolved.offline)
                            projection.lines.forEachIndexed { lineIndex, line ->
                                line.visiblePathText().wrapToTerminalWidth(infoWidth).forEachIndexed { segmentIndex, segment ->
                                    TuiPopupMenuItem(
                                        key = SessionMenuInfoKey(lineIndex, segmentIndex),
                                        onClick = {},
                                        enabled = false,
                                    ) { Text(segment) }
                                }
                            }
                            for (entry in projection.actions) {
                                TuiPopupMenuItem(
                                    key = entry.key, enabled = entry.enabled, dismissOnClick = false,
                                    onClick = {
                                        if (menu === opening && opening.origin.isPlaced) {
                                            val live = model.state.value.session(target.rootAgentId) ?: return@TuiPopupMenuItem
                                            val command = actions.sessionCommand(live.rootAgentId, entry.key)
                                                ?: return@TuiPopupMenuItem
                                            dismiss()
                                            command()
                                        }
                                    },
                                ) { Text(entry.label, color = if (entry.destructive) TuiTheme.colorScheme.error else Color.Unspecified) }
                            }
                        }
                        is ScheduleRowTarget.Item -> {
                            val schedule = checkNotNull(item)
                            action("Edit…") {
                                openOverlay.value()
                                dialog = createScheduleDialogHandle(
                                    model,
                                    target.rootAgentId,
                                    checkNotNull(it.visibleItem(target.id)),
                                    ScheduleDialogIntent.Edit,
                                )
                            }
                            action(schedule.toggleLabel) {
                                model.submitScheduleMutation(target.rootAgentId, target.id, schedule.toggleMutation())
                            }
                            action("Delete…") {
                                openOverlay.value()
                                dialog = createScheduleDialogHandle(
                                    model,
                                    target.rootAgentId,
                                    checkNotNull(it.visibleItem(target.id)),
                                    ScheduleDialogIntent.Delete,
                                )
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
                ScheduleMutationDialog(
                    handle = handle,
                    state = dialogState,
                    sessionTitle = reader.readSummary(dialogState.rootAgentId)?.displayTitle()
                        ?: "Session ${dialogState.rootAgentId}",
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun ScheduleSidebarRow(
    columns: Int,
    depth: Int,
    title: String,
    disclosure: String? = null,
    onToggle: () -> Unit = {},
    onOpen: () -> Unit,
    onMenu: (TuiPopupAnchor, IntOffset?) -> Unit,
    metadata: @Composable (Int) -> Unit,
) {
    val width = (columns - depth).coerceAtLeast(0)
    val arrow = disclosure?.takeIf { width >= it.terminalCellWidth() + 5 }
        ?: disclosure?.take(1)?.takeIf { width >= 3 }
    val titleBudget = width - (arrow?.terminalCellWidth()?.plus(2) ?: 0)
    val anchor = rememberTuiPopupAnchor()
    Column(Modifier.fillMaxWidth().padding(left = depth)) {
        Row(Modifier.fillMaxWidth()) {
            if (arrow != null) TuiButton(arrow, onClick = onToggle)
            if (titleBudget >= 3) {
                TuiButton(
                    title.ellipsizeToTerminalWidth(titleBudget - 2),
                    modifier = Modifier.weight(1f).tuiPopupAnchor(anchor),
                    onClick = onOpen, onSecondaryClick = { onMenu(anchor, it) },
                )
            }
        }
        metadata(width)
    }
}

private fun formatScheduleDirectory(
    path: String?,
    crossEnvironmentName: String?,
    width: Int,
): String {
    if (width <= 0) return ""
    if (path == null) return "No directory".ellipsizeToTerminalWidth(width)
    val visiblePath = path.visiblePathText()
    if (crossEnvironmentName == null) {
        if (visiblePath.terminalCellWidth() <= width) return visiblePath
        val tailBudget = width - 1
        return if (tailBudget > 0) "…" + visiblePath.takeLastFittingTerminalWidth(tailBudget) else "…"
    }
    val visibleEnv = crossEnvironmentName.visiblePathText()
    val full = "$visibleEnv:$visiblePath"
    if (full.terminalCellWidth() <= width) return full
    val pathWidth = visiblePath.terminalCellWidth()
    val maxEnvWidth = minOf(width - 2, maxOf(width / 2, width - 1 - pathWidth))
    if (maxEnvWidth <= 0) return full.ellipsizeToTerminalWidth(width)
    val shortEnv = visibleEnv.ellipsizeToTerminalWidth(maxEnvWidth)
    if (shortEnv.isEmpty()) return full.ellipsizeToTerminalWidth(width)
    val prefix = "$shortEnv:"
    val pathBudget = width - prefix.terminalCellWidth()
    if (pathBudget <= 0) return full.ellipsizeToTerminalWidth(width)
    val formattedPath = if (pathWidth <= pathBudget) {
        visiblePath
    } else if (pathBudget == 1) {
        "…"
    } else {
        "…" + visiblePath.takeLastFittingTerminalWidth(pathBudget - 1)
    }
    return prefix + formattedPath
}

@Composable
private fun ScheduleMetadata(value: String) {
    EllipsizedText(value, color = TuiTheme.colorScheme.onSurfaceVariant, textStyle = TuiTheme.typography.supporting)
}

@Composable
private fun ScheduleItemMetadata(item: ScheduleItem, width: Int) {
    if (width <= 0) return
    val period = item.periodLabel.visiblePathText()
    val next = scheduleTriggerTimeLabel(item)
    ScheduleMetadata(item.message.trimStart().lineSequence().first().terminalDiagnosticText().visiblePathText())
    if (period.terminalCellWidth() + next.terminalCellWidth() + 1 <= width) {
        Row(Modifier.fillMaxWidth()) {
            ScheduleMetadata(period)
            Spacer(Modifier.weight(1f))
            ScheduleMetadata(next)
        }
    } else {
        for (line in period.wrapToTerminalWidth(width)) ScheduleMetadata(line)
        for (line in next.wrapToTerminalWidth(width)) {
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1f))
                ScheduleMetadata(line)
            }
        }
    }
}

private data class EnvironmentRowKey(val id: String)
private data class SessionMenuInfoKey(val lineIndex: Int, val segmentIndex: Int)
private class ResolvedSessionEnvironment(
    val environmentName: String,
    val crossEnvironmentName: String?,
    val offline: Boolean,
)
private sealed interface ScheduleRowTarget {
    val rootAgentId: AgentId
    data class Session(override val rootAgentId: AgentId) : ScheduleRowTarget
    data class Item(override val rootAgentId: AgentId, val id: Long) : ScheduleRowTarget
}

private class ScheduleMenu(val target: ScheduleRowTarget, val origin: MosaicCatalogOrigin)

private fun SchedulesCatalogState.locateSession(rootAgentId: AgentId): Pair<String, ScheduleSessionGroup>? {
    for (environment in groups) {
        val session = environment.sessions.firstOrNull { it.rootAgentId == rootAgentId }
        if (session != null) return environment.environmentId to session
    }
    return null
}

private fun SchedulesCatalogState.session(rootAgentId: AgentId) = locateSession(rootAgentId)?.second

private fun ScheduleSessionGroup.visibleItem(id: Long) = if (expanded) items.find { it.scheduleId == id } else null

internal fun ScheduleItem.title(): String = description.ifBlank { "Schedule #$scheduleId" }
