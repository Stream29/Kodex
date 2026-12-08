@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.app.acp.*
import kotlinx.coroutines.delay

@Composable
internal fun ComposeAcpHistoryIndex(
    model: AcpHistoryIndexViewModel,
    widget: ComposeAcpSessionState,
    allowHover: Boolean = true,
) = key(model) {
    val window by model.window.collectAsState()
    val load by model.loadState.collectAsState()
    val list = widget.index
    var hover by remember { mutableStateOf<AcpIndexRowOrigin?>(null) }
    var hoverEntered by remember { mutableStateOf(false) }
    fun hoverChanged(origin: AcpIndexRowOrigin, entered: Boolean) {
        if (entered) {
            hover = origin
            hoverEntered = true
        } else if (hover === origin) hoverEntered = false
    }
    LaunchedEffect(hover, hoverEntered, allowHover) {
        if (!allowHover) hover = null
        else if (!hoverEntered) {
            delay(140) // Keep the preview open while crossing the row-to-popup gap.
            hover = null
        }
    }
    LaunchedEffect(model, list) {
        snapshotFlow {
            val current = window.entries
            list.layoutInfo.visibleItemsInfo.mapNotNull { measured ->
                current.getOrNull(measured.index)?.commitIndex?.takeIf { it == measured.key }
            }
        }.collect { visible -> visible.forEach(model::onRowVisible) }
    }
    LaunchedEffect(model, list, widget) {
        snapshotFlow { list.layoutInfo.totalItemsCount > 0 && !list.canScrollForward }.collect {
            if (it) widget.indexFollowsLatest = true
        }
    }
    LaunchedEffect(model, window, widget.indexFollowsLatest) {
        if (widget.indexFollowsLatest && window.entries.isNotEmpty()) list.requestScrollToItem(window.entries.lastIndex)
    }
    val gesture = remember(list, widget) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && consumed.y != 0f) widget.indexFollowsLatest = !list.canScrollForward
                return Offset.Zero
            }
        }
    }
    Column(Modifier.fillMaxSize().semantics { contentDescription = "ACP History Index" }) {
        val message = when (val status = load) {
            AcpHistoryLoadState.Initializing -> "Loading history index…"
            AcpHistoryLoadState.LoadingOlder -> "Loading older entries…"
            AcpHistoryLoadState.LoadingNewer -> "Loading newer entries…"
            is AcpHistoryLoadState.Failed -> status.message
            AcpHistoryLoadState.Ready -> if (window.entries.isEmpty()) "No history yet." else null
        }
        if (message != null) Text(
            message, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
            color = if (load is AcpHistoryLoadState.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyColumn(Modifier.fillMaxWidth().weight(1f).nestedScroll(gesture), state = list) {
            items(window.entries, key = { it.commitIndex }) { entry ->
                val origin = remember(entry.commitIndex) { AcpIndexRowOrigin(entry.commitIndex) }
                DisposableEffect(origin) {
                    onDispose {
                        origin.bounds = null
                        if (hover === origin) hover = null
                    }
                }
                AcpIndexRow(entry, origin, hover === origin, { hoverChanged(origin, it) },
                    onFocused = { if (list.canScrollForward) widget.indexFollowsLatest = false },
                ) {
                    if (origin.isPlaced && model.window.value.entries.any { it.commitIndex == origin.commitIndex }) {
                        hover = null
                        model.checkOut(origin.commitIndex)
                    }
                }
            }
        }
    }
    val origin = hover
    val entry = origin?.let { current -> window.entries.firstOrNull { it.commitIndex == current.commitIndex } }
    if (allowHover && origin != null && entry != null && origin.isPlaced) {
        val scroll = key(origin) { rememberScrollState() }
        SidebarHoverPopup(origin, entry.type.acpIndexLabel(), { hoverChanged(origin, it) }) {
            HistoryIndexMetadata(entry.commitIndex, entry.createdAt.toString())
            if (entry.detail.isNotBlank() || entry.summary.isNotBlank()) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(scroll)) {
                    SelectionContainer { Text(entry.detail.ifBlank { entry.summary }) }
                }
            }
        }
    }
}

private class AcpIndexRowOrigin(val commitIndex: Int) : ComposeSidebarRowOrigin(preferAfter = false, fallback = null)

@Composable
private fun AcpIndexRow(
    entry: AcpHistoryIndexEntry,
    origin: AcpIndexRowOrigin,
    hovered: Boolean,
    onHoverChanged: (Boolean) -> Unit,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    val category = entry.type.acpIndexLabel()
    CompactTextButton(
        onClick,
        Modifier.fillMaxWidth()
            .onGloballyPositioned { origin.bounds = it.boundsInWindow() }
            .onPointerEvent(PointerEventType.Enter) { onHoverChanged(true) }
            .onPointerEvent(PointerEventType.Exit) { onHoverChanged(false) }
            .onFocusChanged { if (it.isFocused) onFocused() }
            .semantics { contentDescription = "ACP history index ${entry.commitIndex}" },
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                "$category #${entry.commitIndex}", maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                color = if (entry.type == AcpCommitType.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
            if (entry.summary.isNotBlank()) Text(
                entry.summary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (hovered) FontWeight.SemiBold else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun AcpCommitType.acpIndexLabel(): String = when (this) {
    AcpCommitType.UserMessage -> "User"
    AcpCommitType.AssistantMessage -> "Assistant"
    AcpCommitType.Plan -> "Plan"
    AcpCommitType.AskUserSnapshot -> "Questionnaire"
    AcpCommitType.Error -> "Error"
    AcpCommitType.Stopped -> "Stopped"
    AcpCommitType.TurnFinished -> "Turn ended"
    AcpCommitType.Reasoning -> "Think"
    AcpCommitType.ToolCall -> "Tool"
}
