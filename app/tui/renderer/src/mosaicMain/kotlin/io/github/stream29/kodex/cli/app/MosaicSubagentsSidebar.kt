package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import com.jakewharton.mosaic.focus.*
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.sessioncatalog.relativeTimeFrom
import io.github.stream29.kodex.cli.sessioncatalog.visiblePathText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.time.Clock

@Composable
public actual fun MosaicSubagentsSidebar(
    viewModel: SubagentsSidebarViewModel?,
    columns: Int,
    rows: Int,
    onCollapse: () -> Unit,
    reportFailure: (Throwable) -> Unit,
) {
    Column(Modifier.width(columns).height(rows).background(TuiTheme.colorScheme.surfaceContainer)) {
        SessionSidebarHeader("Subagents", columns, onCollapse)
        if (rows <= 1) return@Column
        if (viewModel == null) {
            EllipsizedText("Subagents are unavailable.")
            return@Column
        }
        DisposableEffect(viewModel) {
            viewModel.setVisible(true)
            onDispose { viewModel.setVisible(false) }
        }
        val state by viewModel.state.collectAsState()
        val scope = rememberCoroutineScope()
        val emptyFocus = remember { FocusRequester() }
        val itemFocusRequesters = remember { mutableMapOf<Int, FocusRequester>() }
        val list = rememberLazyListState()
        val ready = state as? SubagentsSidebarState.Ready
        val items = remember(state, columns) { sidebarItems(state, columns) }
        val actions = remember(items) {
            items.indices.filter { items[it] is SidebarItem.Agent || items[it] is SidebarItem.Retry }
        }
        val currentActions by rememberUpdatedState(actions)
        var focusedItemIndex by remember { mutableStateOf<Int?>(null) }
        var pendingFocusIndex by remember { mutableStateOf<Int?>(null) }
        val runningFrame = rememberRunningIndicatorFrame(items.any { it is SidebarItem.Agent && !it.parent && it.row.running })
        val report by rememberUpdatedState(reportFailure)
        var focusAfterNavigation by remember { mutableStateOf(0) }
        LaunchedEffect(actions) {
            itemFocusRequesters.keys.retainAll(actions.toSet())
            if (focusedItemIndex != null && focusedItemIndex !in actions) focusedItemIndex = null
        }
        LaunchedEffect(pendingFocusIndex, items) {
            val target = pendingFocusIndex ?: return@LaunchedEffect
            if (target !in items.indices) {
                pendingFocusIndex = null
                return@LaunchedEffect
            }
            if (list.layoutInfo.visibleItemsInfo.none { it.index == target }) {
                list.scrollToItem(target)
            }
            repeat(4) {
                withFrameNanos { }
                if (itemFocusRequesters[target]?.requestFocus() == true) {
                    focusedItemIndex = target
                    pendingFocusIndex = null
                    return@LaunchedEffect
                }
            }
            pendingFocusIndex = null
        }
        LaunchedEffect(focusAfterNavigation) {
            if (focusAfterNavigation > 0) {
                list.scrollToItem(0)
                repeat(4) {
                    withFrameNanos { }
                    val firstAction = currentActions.firstOrNull()
                    val admitted = if (firstAction != null) {
                        itemFocusRequesters[firstAction]?.requestFocus() == true
                    } else {
                        emptyFocus.requestFocus()
                    }
                    if (admitted) {
                        focusedItemIndex = firstAction
                        return@LaunchedEffect
                    }
                }
            }
        }
        fun focusAction(target: Int) {
            focusedItemIndex = target
            val visible = list.layoutInfo.visibleItemsInfo.any { it.index == target }
            if (visible && itemFocusRequesters[target]?.requestFocus() == true) {
                pendingFocusIndex = null
            } else {
                pendingFocusIndex = target
            }
        }
        fun activate(item: SidebarItem) {
            when (item) {
                SidebarItem.Retry -> viewModel.retry()
                is SidebarItem.Agent -> if (ready != null) scope.launch {
                    try {
                        if (viewModel.activate(ready, item.row.agentId)) {
                            pendingFocusIndex = null
                            focusAfterNavigation++
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        report(failure)
                    }
                }
                else -> Unit
            }
        }
        fun handleKey(event: KeyEvent): Boolean {
            if (event.alt || event.ctrl || event.shift) return false
            when (event.key) {
                "Escape" -> onCollapse()
                "s", "f", "r" -> {
                    val from = ready ?: return false
                    val item = focusedItemIndex?.let(items::getOrNull) as? SidebarItem.Agent ?: return false
                    if (item.parent) return false
                    val outcome = when (event.key) {
                        "s" -> AgentCompletionOutcome.Success
                        "f" -> AgentCompletionOutcome.Failure
                        else -> null
                    }
                    scope.launch {
                        try {
                            viewModel.setCompletion(from, item.row.agentId, outcome)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            report(failure)
                        }
                    }
                }
                "ArrowUp", "ArrowDown", "Home", "End" -> {
                    if (actions.isEmpty()) return false
                    val currentPosition = actions.indexOf(focusedItemIndex)
                    val nextPosition = when (event.key) {
                        "ArrowUp" -> if (currentPosition <= 0) 0 else currentPosition - 1
                        "ArrowDown" -> if (currentPosition < 0) 0 else (currentPosition + 1).coerceAtMost(actions.lastIndex)
                        "Home" -> 0
                        else -> actions.lastIndex
                    }
                    focusAction(actions[nextPosition])
                }
                else -> return false
            }
            return true
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f).focusRequester(emptyFocus)
                .focusable(enabled = actions.isEmpty()).onKeyEvent(::handleKey),
            state = list,
        ) {
            items(items.size) { index ->
                when (val item = items[index]) {
                    is SidebarItem.Heading -> EllipsizedText(item.label, textStyle = TuiTheme.typography.headline)
                    is SidebarItem.Notice -> EllipsizedText(item.label, color = TuiTheme.colorScheme.onSurfaceVariant)
                    is SidebarItem.Error -> Text(item.line, color = TuiTheme.colorScheme.error)
                    SidebarItem.Retry -> {
                        val requester = itemFocusRequesters.getOrPut(index) { FocusRequester() }
                        MosaicSubagentRow(
                            title = "Retry",
                            trailing = null,
                            cwd = null,
                            focusRequester = requester,
                            onFocusedChanged = { isFocused ->
                                if (isFocused) focusedItemIndex = index
                                else if (focusedItemIndex == index) focusedItemIndex = null
                            },
                        ) { activate(item) }
                    }
                    is SidebarItem.Agent -> {
                        val row = item.row
                        val title = if (item.parent) "← ${row.title}" else if (row.running) runningFrame.value + row.title else row.title
                        val time = if (item.parent) null else row.updatedAt?.relativeTimeFrom(Clock.System.now())
                        val trailing = row.completionLabel?.let { listOfNotNull(time, it).joinToString("  ") } ?: time
                        val requester = itemFocusRequesters.getOrPut(index) { FocusRequester() }
                        MosaicSubagentRow(
                            title = title,
                            trailing = trailing,
                            cwd = row.cwd.takeUnless { item.parent },
                            focusRequester = requester,
                            onFocusedChanged = { isFocused ->
                                if (isFocused) focusedItemIndex = index
                                else if (focusedItemIndex == index) focusedItemIndex = null
                            },
                        ) { activate(item) }
                    }
                }
            }
        }
    }
}

private sealed interface SidebarItem {
    data class Heading(val label: String) : SidebarItem
    data class Notice(val label: String) : SidebarItem
    data class Error(val line: String) : SidebarItem
    data class Agent(val row: SubagentSidebarRow, val parent: Boolean = false) : SidebarItem
    data object Retry : SidebarItem
}

private fun sidebarItems(state: SubagentsSidebarState, columns: Int): List<SidebarItem> = when (state) {
    SubagentsSidebarState.Closed, SubagentsSidebarState.Loading -> listOf(SidebarItem.Notice("Loading subagents…"))
    SubagentsSidebarState.Draft -> listOf(SidebarItem.Notice("Open a session to see its subagents."))
    is SubagentsSidebarState.Failed ->
        state.message.terminalDiagnosticText().wrapToTerminalWidth(columns.coerceAtLeast(1))
            .map { SidebarItem.Error(it.ifEmpty { " " }) } + SidebarItem.Retry
    is SubagentsSidebarState.Ready -> buildList {
        state.parent?.let { add(SidebarItem.Agent(it, parent = true)) }
        if (state.groups.isEmpty()) add(SidebarItem.Notice("No subagents yet"))
        for (group in state.groups) {
            add(SidebarItem.Heading("${group.kind.label} (${group.rows.size})"))
            group.rows.forEach { add(SidebarItem.Agent(it)) }
        }
    }
}

@Composable
private fun MosaicSubagentRow(
    title: String,
    trailing: String?,
    cwd: String?,
    focusRequester: FocusRequester,
    onFocusedChanged: (Boolean) -> Unit,
    open: () -> Unit,
) {
    val colors = TuiTheme.colorScheme
    TuiPressable(
        onClick = open,
        focusRequester = focusRequester,
        modifier = Modifier.fillMaxWidth().onFocusChanged { onFocusedChanged(it == FocusState.Active) },
    ) { focused, hovered, pressed ->
        Column(Modifier.fillMaxWidth().background(if (focused) colors.secondaryContainer else colors.surfaceContainer)) {
            Row(Modifier.fillMaxWidth()) {
                EllipsizedText(
                    title.visiblePathText(),
                    Modifier.weight(1f),
                    textStyle = tuiInteractionTextStyle(
                        hovered = hovered,
                        pressed = pressed,
                        focused = focused,
                    ),
                )
                if (trailing != null) EllipsizedText(" $trailing", color = colors.onSurfaceVariant)
            }
            if (cwd != null) EllipsizedText("  ${cwd.visiblePathText()}", color = colors.onSurfaceVariant)
        }
    }
}
