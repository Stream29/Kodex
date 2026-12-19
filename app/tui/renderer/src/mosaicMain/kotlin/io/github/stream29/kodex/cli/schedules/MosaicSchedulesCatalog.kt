package io.github.stream29.kodex.cli.schedules

import io.github.stream29.kodex.app.ui.readSummary
import io.github.stream29.kodex.app.ui.LocalAgentSummaryReader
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
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Spacer
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.UnderlineStyle
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.*
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogActions
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogContent
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.sessioncatalog.HostOverlaySlot
import io.github.stream29.kodex.cli.sessioncatalog.MosaicCatalogOrigin
import io.github.stream29.kodex.cli.sessioncatalog.visiblePathText
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlinx.coroutines.Deferred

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
    onCopyId: ((String, String) -> Unit)?,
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
    private val copy: State<((String, String) -> Unit)?>,
    private val openOverlay: State<() -> Unit>,
    private val onFailure: (Throwable) -> Unit,
) : MosaicSchedulesCatalogRenderer {
    private val overlays = HostOverlaySlot()
    private var menu by mutableStateOf<ScheduleMenu?>(null)
    private var dialog by mutableStateOf<ScheduleDialog?>(null)

    @Composable
    override fun Content(columns: Int) {
        if (columns <= 0) return
        SchedulesCatalogContent(
            model, onFailure,
            onCopyId = copy.value,
        ) { state, actions ->
            val list = rememberLazyListState()
            val collapsedEnvironments = remember { mutableStateMapOf<String, Unit>() }
            val collapsedDirectories = remember { mutableStateMapOf<SessionGroupKey, Unit>() }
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
                            ScheduleGroupHeading(
                                environmentName(environmentId) ?: "Unknown", environmentExpanded,
                                Modifier.background(colors.surfaceContainerHigh),
                                interactionStyle = TuiInteractionStyle.PreserveColors,
                            ) {
                                if (environmentExpanded) collapsedEnvironments[environmentId] = Unit
                                else collapsedEnvironments.remove(environmentId)
                            }
                        }
                        if (!environmentExpanded) continue
                        for (directory in environment.directories) {
                            val directoryKey = SessionGroupKey(environmentId, directory.cwd)
                            val directoryExpanded = directoryKey !in collapsedDirectories
                            item(key = directoryKey) {
                                ScheduleGroupHeading(directory.cwd ?: "No directory", directoryExpanded, Modifier.padding(left = 1)) {
                                    if (directoryExpanded) collapsedDirectories[directoryKey] = Unit
                                    else collapsedDirectories.remove(directoryKey)
                                }
                            }
                            if (!directoryExpanded) continue
                            for (session in directory.sessions) {
                                val sessionTarget = ScheduleRowTarget.Session(session.rootAgentId)
                                item(key = sessionTarget) {
                                    val summary = readSummary(session.rootAgentId) ?: return@item
                                    val disclosure = if (session.expanded) "▾" else "▸ (${session.scheduleCount})"
                                    val frame by rememberRunningIndicatorFrame(summary.running == true)
                                    ScheduleSidebarRow(
                                        columns, depth = 2,
                                        title = runningIndicatorLabel(summary.displayTitle().visiblePathText(), summary.running == true, frame),
                                        disclosure = disclosure,
                                        onToggle = { actions.toggleSession(session.rootAgentId) },
                                        onOpen = { actions.openSession(session.rootAgentId) },
                                        onMenu = { anchor, click -> openMenu(sessionTarget, anchor, click) },
                                    ) {
                                        if (summary.hasPendingAsk == true) ScheduleMetadata("Awaiting reply")
                                        if (summary.awaitingEvent == true) ScheduleMetadata("Awaiting event")
                                        if (summary.hasError == true) {
                                            EllipsizedText("Error", color = colors.error, textStyle = TuiTheme.typography.supporting)
                                        }
                                        if (offline(environmentId, summary)) {
                                            EllipsizedText("Offline", color = colors.error, textStyle = TuiTheme.typography.supporting)
                                        }
                                    }
                                }
                                if (session.expanded) for (item in session.items) {
                                    val target = ScheduleRowTarget.Item(session.rootAgentId, item.scheduleId)
                                    item(key = target) {
                                        ScheduleSidebarRow(
                                            columns, depth = 3, title = item.title().visiblePathText(),
                                            onOpen = { actions.openSession(session.rootAgentId) },
                                            onMenu = { anchor, click -> openMenu(target, anchor, click) },
                                        ) { ScheduleItemMetadata(item, (columns - 3).coerceAtLeast(0)) }
                                    }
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

    private fun offline(id: String, summary: AgentSummary) =
        inventory.value[id]?.status?.let { it != EnvironmentStatus.Online } ?: (summary.online == false)

    private fun environmentName(id: String): String? = inventory.value[id]?.displayName?.takeIf(String::isNotBlank)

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
                            val (environmentId, row) = checkNotNull(located)
                            val summary = reader.readSummary(target.rootAgentId) ?: return@TuiContextMenu
                            val projection = actions.sessionMenu(row, summary, environmentName(environmentId), offline(environmentId, summary))
                            TuiPopupMenuItem(key = "session-information", onClick = {}, enabled = false) {
                                Column { projection.lines.forEach { Text(it.visiblePathText()) } }
                            }
                            for (entry in projection.actions) {
                                TuiPopupMenuItem(
                                    key = entry.key, enabled = entry.enabled, dismissOnClick = false,
                                    onClick = {
                                        if (menu === opening && opening.origin.isPlaced) {
                                            val (liveEnvironmentId, live) = model.state.value.locateSession(target.rootAgentId)
                                                ?: return@TuiPopupMenuItem
                                            val latest = reader.readSummary(target.rootAgentId) ?: return@TuiPopupMenuItem
                                            val current = actions.sessionMenu(live, latest, environmentName(liveEnvironmentId), offline(liveEnvironmentId, latest)).actions
                                                .firstOrNull { it.key == entry.key && it.enabled }
                                                ?: return@TuiPopupMenuItem
                                            dismiss()
                                            current.onClick()
                                        }
                                    },
                                ) { Text(entry.label, color = if (entry.destructive) TuiTheme.colorScheme.error else Color.Unspecified) }
                            }
                        }
                        is ScheduleRowTarget.Item -> {
                            val schedule = checkNotNull(item)
                            action("Edit…") {
                                openOverlay.value()
                                dialog = ScheduleDialog(target, checkNotNull(it.visibleItem(target.id)), false)
                            }
                            action(schedule.toggleLabel) {
                                model.submitScheduleMutation(target.rootAgentId, target.id, schedule.toggleMutation())
                            }
                            action("Delete…") {
                                openOverlay.value()
                                dialog = ScheduleDialog(target, checkNotNull(it.visibleItem(target.id)), true)
                            }
                        }
                    }
                }
            }
        }
        dialog?.let { opening -> key(opening) {
            val session = state.session(opening.target.rootAgentId)
            val live = session?.items?.any { it.scheduleId == opening.target.id } == true
            var receipt by remember { mutableStateOf<Deferred<String?>?>(null) }
            var error by remember { mutableStateOf<String?>(null) }
            fun dismiss() { if (dialog === opening && receipt == null) dialog = null }
            LaunchedEffect(live, receipt, error) {
                if (!live && receipt == null && error == null) dismiss()
            }
            receipt?.let { request -> LaunchedEffect(request) {
                error = request.await()
                receipt = null
                if (error == null) dismiss()
            } }
            if (live || receipt != null || error != null) {
                ScheduleMutationDialog(opening.item, reader.readSummary(opening.target.rootAgentId)?.displayTitle() ?: "Session ${opening.target.rootAgentId}", opening.deleting, receipt != null, error, live, ::dismiss) { mutation ->
                    if (dialog === opening && receipt == null) {
                        error = null
                        receipt = model.submitScheduleMutation(opening.target.rootAgentId, opening.target.id, mutation)
                    }
                }
            }
        } }
    }
}

@Composable
private fun ScheduleGroupHeading(
    title: String,
    expanded: Boolean,
    modifier: Modifier,
    interactionStyle: TuiInteractionStyle = TuiInteractionStyle.TerminalInvert,
    onToggle: () -> Unit,
) {
    TuiPressable(modifier = modifier.fillMaxWidth(), onClick = onToggle) { isFocused, hovered, pressed ->
        EllipsizedText(
            "${if (expanded) "▾" else "▸"} ${title.visiblePathText()}",
            color = TuiTheme.colorScheme.onSurface,
            textStyle = tuiInteractionTextStyle(
                hovered = hovered, pressed = pressed, focused = isFocused, interactionStyle = interactionStyle,
            ),
            underlineStyle = if (isFocused && interactionStyle == TuiInteractionStyle.PreserveColors) {
                UnderlineStyle.Straight
            } else UnderlineStyle.Unspecified,
        )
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
    metadata: @Composable () -> Unit,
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
        metadata()
    }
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
private sealed interface ScheduleRowTarget {
    val rootAgentId: AgentId
    data class Session(override val rootAgentId: AgentId) : ScheduleRowTarget
    data class Item(override val rootAgentId: AgentId, val id: Long) : ScheduleRowTarget
}

private class ScheduleMenu(val target: ScheduleRowTarget, val origin: MosaicCatalogOrigin)
private class ScheduleDialog(val target: ScheduleRowTarget.Item, val item: ScheduleItem, val deleting: Boolean)

private fun SchedulesCatalogState.locateSession(rootAgentId: AgentId): Pair<String, ScheduleSessionGroup>? {
    for (environment in groups) for (directory in environment.directories) {
        val session = directory.sessions.firstOrNull { it.rootAgentId == rootAgentId }
        if (session != null) return environment.environmentId to session
    }
    return null
}

private fun SchedulesCatalogState.session(rootAgentId: AgentId) = locateSession(rootAgentId)?.second

private fun ScheduleSessionGroup.visibleItem(id: Long) = if (expanded) items.find { it.scheduleId == id } else null

internal fun ScheduleItem.title(): String = description.ifBlank { "Schedule #$scheduleId" }
