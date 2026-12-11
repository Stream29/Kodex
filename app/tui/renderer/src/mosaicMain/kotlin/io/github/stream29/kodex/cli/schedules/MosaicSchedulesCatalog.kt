package io.github.stream29.kodex.cli.schedules

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxSize
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.padding
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Spacer
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.ScheduleItem
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.schedules.scheduleTriggerTimeLabel
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogActions
import io.github.stream29.kodex.app.schedules.view.SchedulesCatalogContent
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.cli.components.EllipsizedText
import io.github.stream29.kodex.cli.components.LazyColumn
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.TuiCheckbox
import io.github.stream29.kodex.cli.components.TuiContextMenu
import io.github.stream29.kodex.cli.components.TuiPopupAnchor
import io.github.stream29.kodex.cli.components.TuiPopupMenuItem
import io.github.stream29.kodex.cli.components.TuiPressable
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.cli.components.rememberLazyListState
import io.github.stream29.kodex.cli.components.rememberRunningIndicatorFrame
import io.github.stream29.kodex.cli.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.cli.components.runningIndicatorLabel
import io.github.stream29.kodex.cli.components.terminalDiagnosticText
import io.github.stream29.kodex.cli.components.tuiPopupAnchor
import io.github.stream29.kodex.cli.components.tuiInteractionTextStyle
import io.github.stream29.kodex.cli.components.wrapToTerminalWidth
import io.github.stream29.kodex.cli.sessioncatalog.HostOverlaySlot
import io.github.stream29.kodex.cli.sessioncatalog.MosaicCatalogOrigin
import io.github.stream29.kodex.cli.sessioncatalog.visiblePathText
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth

@Composable
public actual fun BoxScope.rememberMosaicSchedulesCatalog(
    viewModel: SchedulesCatalogViewModel,
    onFailure: (Throwable) -> Unit,
): MosaicSchedulesCatalogRenderer {
    val report = rememberUpdatedState(onFailure)
    return remember(this, viewModel) { SchedulesRenderer(this, viewModel) { report.value(it) } }
}

private class SchedulesRenderer(
    private val host: BoxScope,
    private val model: SchedulesCatalogViewModel,
    private val onFailure: (Throwable) -> Unit,
) : MosaicSchedulesCatalogRenderer {
    private val overlays = HostOverlaySlot()
    private var menu by mutableStateOf<ScheduleMenu?>(null)
    private var dialog by mutableStateOf<ScheduleDialog?>(null)

    @Composable
    override fun Content(columns: Int) {
        if (columns <= 0) return
        SchedulesCatalogContent(model, onFailure) { state, actions ->
            val list = rememberLazyListState()
            val collapsedEnvironments = remember { mutableStateMapOf<String, Unit>() }
            val collapsedDirectories = remember { mutableStateMapOf<SessionGroupKey, Unit>() }
            fun openMenu(target: ScheduleRowTarget, anchor: TuiPopupAnchor, click: IntOffset?) {
                val origin = MosaicCatalogOrigin(anchor, click) {
                    list.layoutInfo.visibleItemsInfo.any { it.key == target }
                }
                if (origin.isPlaced) menu = ScheduleMenu(target, origin)
            }
            val colors = TuiTheme.colorScheme
            Column(Modifier.fillMaxSize().background(colors.surfaceContainer)) {
                EllipsizedText("Schedules", Modifier.fillMaxWidth().background(colors.surfaceContainerHigh),
                    textStyle = TuiTheme.typography.headline)
                TuiCheckbox("Show archived".ellipsizeToTerminalWidth((columns - 4).coerceAtLeast(0)),
                    state.showArchived, actions::showArchived)
                if (state.loadError != null) {
                    TuiButton("Retry", onClick = actions::refresh)
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list) {
                    listOfNotNull(state.loadError, state.actionError).forEach { diagnostic ->
                        for (line in diagnostic.terminalDiagnosticText().wrapToTerminalWidth(columns)) {
                            item { Text(line.ifEmpty { " " }, color = colors.error) }
                        }
                    }
                    if (state.loading) item { EllipsizedText("Loading schedules…") }
                    if (!state.loading && state.groups.isEmpty() && state.loadError == null) item { Text("No schedules") }
                    for (environment in state.groups) {
                        val environmentId = environment.environmentId
                        val environmentExpanded = environmentId !in collapsedEnvironments
                        item(key = EnvironmentRowKey(environmentId)) {
                            ScheduleGroupHeading(
                                environmentId.ifBlank { "Unbound environment" }, environmentExpanded,
                                Modifier.background(colors.surfaceContainerHigh),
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
                                    val disclosure = if (session.expanded) "▾" else "▸ (${session.scheduleCount})"
                                    val frame by rememberRunningIndicatorFrame(session.running)
                                    ScheduleSidebarRow(
                                        columns, depth = 2,
                                        title = runningIndicatorLabel(session.title.visiblePathText(), session.running, frame),
                                        disclosure = disclosure,
                                        onToggle = { actions.toggleSession(session.rootAgentId) },
                                        onOpen = { actions.openSession(session.rootAgentId) },
                                        onMenu = { anchor, click -> openMenu(sessionTarget, anchor, click) },
                                    ) {
                                        if (session.hasPendingAsk) ScheduleMetadata("Awaiting reply")
                                        if (session.archived) ScheduleMetadata("Archived")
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
            overlays.Publish { with(host) { MenusAndDialogs(state, actions) } }
        }
    }

    @Composable
    override fun Overlays() = overlays.Render()

    @Composable
    private fun BoxScope.MenusAndDialogs(state: SchedulesCatalogState, actions: SchedulesCatalogActions) {
        menu?.let { opening ->
            val target = opening.target
            val session = state.session(target.rootAgentId)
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
                            action("Rename") { actions.renameSession(it.rootAgentId) }
                            action(if (session.archived) "Unarchive" else "Archive") {
                                actions.archiveSession(it.rootAgentId, !it.archived)
                            }
                            if (!session.running) action("Delete") { if (!it.running) actions.deleteSession(it.rootAgentId) }
                        }
                        is ScheduleRowTarget.Item -> {
                            action("Edit…") { dialog = ScheduleDialog(target, checkNotNull(it.visibleItem(target.id)), false) }
                            action("Delete…") { dialog = ScheduleDialog(target, checkNotNull(it.visibleItem(target.id)), true) }
                        }
                    }
                }
            }
        }
        dialog?.let { opening ->
            val session = state.session(opening.target.rootAgentId)
            val live = session?.items?.any { it.scheduleId == opening.target.id } == true
            fun dismiss() { if (dialog === opening) dialog = null }
            fun consume(command: (Long) -> Unit) {
                if (dialog !== opening) return
                val current = model.state.value.session(opening.target.rootAgentId)
                if (current?.items?.any { it.scheduleId == opening.target.id } == true) command(opening.target.id)
                dismiss()
            }
            LaunchedEffect(opening, live) { if (!live) dismiss() }
            if (live) key(opening) {
                if (opening.deleting) DeleteScheduleDialog(session, opening.item, ::dismiss) { consume(actions::deleteSchedule) }
                else EditScheduleDialog(opening.item, ::dismiss) { trigger, description ->
                    consume { actions.updateSchedule(it, trigger, description) }
                }
            }
        }
    }
}

@Composable
private fun ScheduleGroupHeading(title: String, expanded: Boolean, modifier: Modifier, onToggle: () -> Unit) {
    TuiPressable(modifier = modifier.fillMaxWidth(), onClick = onToggle) { _, hovered, pressed ->
        EllipsizedText(
            "${if (expanded) "▾" else "▸"} ${title.visiblePathText()}",
            textStyle = tuiInteractionTextStyle(hovered = hovered, pressed = pressed),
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
    val menuFits = titleBudget >= 8
    val anchor = rememberTuiPopupAnchor()
    Column(Modifier.fillMaxWidth().padding(left = depth)) {
        Row(Modifier.fillMaxWidth()) {
            if (arrow != null) TuiButton(arrow, onClick = onToggle)
            if (titleBudget >= 3) {
                TuiButton(
                    title.ellipsizeToTerminalWidth(titleBudget - if (menuFits) 5 else 2),
                    modifier = Modifier.weight(1f).tuiPopupAnchor(anchor),
                    onClick = onOpen, onSecondaryClick = { onMenu(anchor, it) },
                )
                if (menuFits) TuiButton("…", onClick = { onMenu(anchor, null) })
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
    val next = "Next ${scheduleTriggerTimeLabel(item.nextTriggerAt)}"
    if (period.terminalCellWidth() + next.terminalCellWidth() + 1 <= width) {
        Row(Modifier.fillMaxWidth()) {
            ScheduleMetadata(period)
            Spacer(Modifier.weight(1f))
            ScheduleMetadata(next)
        }
    } else {
        ScheduleMetadata(period)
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

private fun SchedulesCatalogState.session(rootAgentId: AgentId) = groups.asSequence()
    .flatMap { it.directories.asSequence() }.flatMap { it.sessions.asSequence() }.find { it.rootAgentId == rootAgentId }

private fun ScheduleSessionGroup.visibleItem(id: Long) = if (expanded) items.find { it.scheduleId == id } else null

internal fun ScheduleItem.title(): String = description.ifBlank { "Schedule #$scheduleId" }
