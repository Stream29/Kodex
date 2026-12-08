@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.acp

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.onPointerHover
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.app.acp.AcpHistoryIndexViewModel
import io.github.stream29.kodex.app.acp.AcpHistoryLoadState
import io.github.stream29.kodex.cli.app.SessionSidebarSide
import io.github.stream29.kodex.cli.app.SidebarHoverPopupSurface
import io.github.stream29.kodex.cli.components.*
import kotlinx.coroutines.delay

@Stable
public actual class MosaicAcpHistoryIndexState actual constructor() {
    internal val list = LazyListState().apply { requestScrollToEnd() }
    internal var followsLatest by mutableStateOf(true)
    internal var preview by mutableStateOf<AcpIndexPreview?>(null)
}

internal class AcpIndexPreview(val commitIndex: Int, val anchor: TuiPopupAnchor) {
    var rowHovered by mutableStateOf(false)
    var popupHovered by mutableStateOf(false)
}

@Composable
internal fun MosaicAcpHistoryIndex(
    model: AcpHistoryIndexViewModel,
    state: MosaicAcpHistoryIndexState,
    rows: Int,
) {
    val window by model.window.collectAsState()
    val load by model.loadState.collectAsState()
    val list = state.list
    val interaction = remember(state) {
        MutableScrollInteractionSource { input ->
            if (input.orientation == ScrollOrientation.Vertical &&
                (input.source == ScrollInputSource.Pointer || input.source == ScrollInputSource.Keyboard)
            ) {
                if (input.consumedDelta < 0) state.followsLatest = false
                else if (!list.canScrollForward) state.followsLatest = true
            }
        }
    }
    LaunchedEffect(model, state, window, state.followsLatest) {
        if (state.followsLatest) list.requestScrollToEnd()
    }
    LaunchedEffect(model, list) {
        snapshotFlow { list.layoutInfo.visibleItemsInfo.mapNotNull { (it.key as? AcpIndexRowKey)?.commitIndex } }
            .collect { visible ->
                visible.forEach(model::onRowVisible)
            }
    }
    DisposableEffect(state) { onDispose { state.preview = null } }

    LazyColumn(Modifier.fillMaxWidth().height(rows), state = list, interactionSource = interaction) {
        val marker = when (val status = load) {
            AcpHistoryLoadState.Initializing -> "Loading history index…"
            AcpHistoryLoadState.LoadingOlder -> "Loading older entries…"
            is AcpHistoryLoadState.Failed -> status.message
            else -> if (window.entries.isEmpty()) "No indexed entries" else null
        }
        if (marker != null) item(key = "acp-index-marker") {
            AcpHistoryMarkerText(marker, failed = load is AcpHistoryLoadState.Failed)
        }
        items(window.entries, key = { AcpIndexRowKey(it.commitIndex) }) { entry ->
            val anchor = rememberTuiPopupAnchor()
            val target = remember(entry.commitIndex, anchor) { AcpIndexPreview(entry.commitIndex, anchor) }
            DisposableEffect(target) {
                onDispose { if (state.preview === target) state.preview = null }
            }
            TuiPressable(
                onClick = {
                    if (model.window.value.entries.any { it.commitIndex == entry.commitIndex }) {
                        state.preview = null
                        model.checkOut(entry.commitIndex)
                    }
                },
                modifier = Modifier.fillMaxWidth().tuiPopupAnchor(anchor).onPointerHover(
                    onPointerEnter = { target.rowHovered = true; state.preview = target },
                    onPointerExit = { target.rowHovered = false },
                ),
            ) { focused, hovered, pressed ->
                val label = entry.type.acpIndexLabel()
                val summary = entry.summary.lineSequence().first().takeIf { it.isNotBlank() && it != label }
                    ?.let { ": $it" }.orEmpty()
                EllipsizedText(
                    "● $label$summary",
                    modifier = Modifier.fillMaxWidth(),
                    color = TuiTheme.colorScheme.onSurface,
                    textStyle = tuiInteractionTextStyle(
                        selected = focused, hovered = hovered, pressed = pressed, idleTextStyle = TextStyle.Dim,
                    ),
                )
            }
        }
    }
}

@Composable
public actual fun BoxScope.MosaicAcpHistoryIndexPreview(
    viewModel: AcpHistoryIndexViewModel,
    state: MosaicAcpHistoryIndexState,
    contentColumns: Int,
    contentRows: Int,
) {
    DisposableEffect(viewModel, state) { onDispose { state.preview = null } }
    val target = state.preview ?: return
    val window by viewModel.window.collectAsState()
    val entry = window.entries.firstOrNull { it.commitIndex == target.commitIndex }
    LaunchedEffect(target, target.rowHovered, target.popupHovered, target.anchor.isPlaced, entry != null) {
        if (target.anchor.isPlaced && entry != null && (target.rowHovered || target.popupHovered)) return@LaunchedEffect
        if (target.anchor.isPlaced && entry != null) delay(175)
        if (state.preview === target) state.preview = null
    }
    if (entry == null || !target.anchor.isPlaced) return
    SidebarHoverPopupSurface(
        anchor = target.anchor,
        side = SessionSidebarSide.Right,
        title = entry.type.acpIndexLabel(),
        content = entry.detail,
        contentColumns = contentColumns,
        contentRows = contentRows,
        metadata = listOf("Index: ${entry.commitIndex}", "Timestamp: ${entry.createdAt}"),
        titleColor = TuiTheme.colorScheme.onSurface,
        onHoverChanged = { target.popupHovered = it },
    )
}

private data class AcpIndexRowKey(val commitIndex: Int)

private fun AcpCommitType.acpIndexLabel(): String = when (this) {
    AcpCommitType.UserMessage -> "User"
    AcpCommitType.AssistantMessage -> "Assistant"
    AcpCommitType.Plan -> "Plan"
    AcpCommitType.AskUserSnapshot -> "Ask User"
    AcpCommitType.Error -> "Error"
    AcpCommitType.TurnFinished -> "Turn finished"
    AcpCommitType.Stopped -> "Stopped"
    AcpCommitType.Reasoning -> "Think"
    AcpCommitType.ToolCall -> "Tool"
}
