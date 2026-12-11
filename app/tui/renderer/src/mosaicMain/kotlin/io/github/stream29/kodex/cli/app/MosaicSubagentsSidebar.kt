package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import com.jakewharton.mosaic.focus.*
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.app.application.contract.*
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
        val focus = remember { FocusRequester() }
        val list = rememberLazyListState()
        val ready = state as? SubagentsSidebarState.Ready
        val items = remember(state, columns) { sidebarItems(state, columns) }
        var keyboardIndex by remember(ready?.agentId) { mutableStateOf(0) }
        var focused by remember { mutableStateOf(false) }
        val actions = items.indices.filter { items[it] is SidebarItem.Agent || items[it] is SidebarItem.Retry }
        val selected = actions.getOrNull(keyboardIndex.coerceAtMost(actions.lastIndex))
        val runningFrame = rememberRunningIndicatorFrame(items.any { it is SidebarItem.Agent && !it.parent && it.row.running })
        val report by rememberUpdatedState(reportFailure)
        var focusAfterNavigation by remember { mutableStateOf(0) }
        LaunchedEffect(focusAfterNavigation) {
            if (focusAfterNavigation > 0) {
                list.scrollToItem(0)
                withFrameNanos { }
                focus.requestFocus()
            }
        }
        fun activate(item: SidebarItem) {
            when (item) {
                SidebarItem.Retry -> viewModel.retry()
                is SidebarItem.Agent -> if (ready != null) scope.launch {
                    try {
                        if (viewModel.activate(ready, item.row.agentId)) {
                            keyboardIndex = 0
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
                "Enter", " " -> selected?.let { activate(items[it]) } ?: return false
                "ArrowUp", "ArrowDown", "Home", "End" -> {
                    if (actions.isEmpty()) return false
                    val index = keyboardIndex.coerceIn(0, actions.lastIndex)
                    keyboardIndex = when (event.key) {
                        "ArrowUp" -> (index - 1).coerceAtLeast(0)
                        "ArrowDown" -> (index + 1).coerceAtMost(actions.lastIndex)
                        "Home" -> 0
                        else -> actions.lastIndex
                    }
                    val item = actions[keyboardIndex]
                    if (list.layoutInfo.visibleItemsInfo.none { it.index == item }) list.scrollToItem(item)
                    focus.requestFocus()
                }
                else -> return false
            }
            return true
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f).focusRequester(focus)
                .onFocusChanged { focused = it == FocusState.Active }.focusable().onKeyEvent(::handleKey),
            state = list,
        ) {
            items(items.size) { index ->
                when (val item = items[index]) {
                    is SidebarItem.Heading -> EllipsizedText(item.label, textStyle = TuiTheme.typography.headline)
                    is SidebarItem.Notice -> EllipsizedText(item.label, color = TuiTheme.colorScheme.onSurfaceVariant)
                    is SidebarItem.Error -> Text(item.line, color = TuiTheme.colorScheme.error)
                    SidebarItem.Retry -> MosaicSubagentRow("Retry", null, null, focused && selected == index) { activate(item) }
                    is SidebarItem.Agent -> {
                        val row = item.row
                        val title = if (item.parent) "← ${row.title}" else if (row.running) runningFrame.value + row.title else row.title
                        val time = if (item.parent) null else row.updatedAt?.relativeTimeFrom(Clock.System.now())
                        val trailing = if (!item.parent && row.completedBadge) listOfNotNull(time, "Completed").joinToString("  ") else time
                        MosaicSubagentRow(title, trailing, row.cwd.takeUnless { item.parent }, focused && selected == index) { activate(item) }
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
private fun MosaicSubagentRow(title: String, trailing: String?, cwd: String?, selected: Boolean, open: () -> Unit) {
    val colors = TuiTheme.colorScheme
    TuiPressable(onClick = open, modifier = Modifier.fillMaxWidth()) { focused, hovered, pressed ->
        val highlighted = selected || focused
        Column(Modifier.fillMaxWidth().background(if (highlighted) colors.secondaryContainer else colors.surfaceContainer)) {
            Row(Modifier.fillMaxWidth()) {
                EllipsizedText(title.visiblePathText(), Modifier.weight(1f),
                    textStyle = tuiInteractionTextStyle(hovered = hovered, pressed = pressed, selected = highlighted))
                if (trailing != null) EllipsizedText(" $trailing", color = colors.onSurfaceVariant)
            }
            if (cwd != null) EllipsizedText("  ${cwd.visiblePathText()}", color = colors.onSurfaceVariant)
        }
    }
}
