package io.github.stream29.kodex.cli.acp

import androidx.compose.runtime.*
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.modifier.Modifier
import io.github.stream29.kodex.app.acp.*
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.history.HistoryPagingFocusEffect
import kotlinx.coroutines.flow.first

@Composable
internal fun MosaicAcpHistory(
    model: AcpHistoryViewModel,
    state: LazyListState,
    rows: Int,
    runningLabel: String?,
) {
    val window by model.window.collectAsState()
    val loadState by model.loadState.collectAsState()
    val followsLatest by model.followsLatest.collectAsState()
    val effect by model.pendingScrollEffect.collectAsState()
    val currentWindow = rememberUpdatedState(window)
    val interaction = remember(model, state) {
        MutableScrollInteractionSource { input ->
            val current = currentWindow.value
            if (input.orientation == ScrollOrientation.Vertical && input.consumedDelta != 0 &&
                (input.source == ScrollInputSource.Pointer || input.source == ScrollInputSource.Keyboard)
            ) {
                if (input.consumedDelta < 0) model.setFollowsLatest(current, false)
                else if (!state.canScrollForward && !current.hasNewer) model.setFollowsLatest(current, true)
            }
        }
    }
    val showLive = runningLabel != null && !window.hasNewer
    val newerMarker = when (val load = loadState) {
        AcpHistoryLoadState.Initializing -> "Loading history…"
        AcpHistoryLoadState.LoadingNewer -> "Loading newer history…"
        is AcpHistoryLoadState.Failed -> load.message
        else -> null
    }
    val olderMarker = loadState == AcpHistoryLoadState.LoadingOlder
    val firstCommitted = (if (showLive) 1 else 0) + (if (newerMarker != null) 1 else 0)
    val displayedRows = firstCommitted + window.size + (if (olderMarker) 1 else 0)
    val focusRequesters = remember(model, state) { mutableMapOf<AcpCommittedRowKey, FocusRequester>() }
    HistoryPagingFocusEffect(state, interaction) { layout, towardTop ->
        // Layout returns top-to-bottom. In either direction, prefer a fully visible row.
        val rows = if (towardTop) layout.visibleItemsInfo else layout.visibleItemsInfo.asReversed()
        rows.firstNotNullOfOrNull { row ->
            if (row.offset >= layout.viewportStartOffset && row.offset + row.size <= layout.viewportEndOffset) {
                (row.key as? AcpCommittedRowKey)?.let(focusRequesters::get)
            } else null
        }
    }

    DisposableEffect(model, state) {
        onDispose { model.reportViewport(model.window.value, emptyList()) }
    }
    LaunchedEffect(model, state, window) {
        val itemsByKey = (0 until window.size).mapNotNull(window::peek).associateBy { AcpCommittedRowKey(it.commitIndex) }
        snapshotFlow { state.layoutInfo }.collect { layout ->
            val visible = layout.visibleItemsInfo.mapNotNull { row -> (row.key as? AcpCommittedRowKey)?.let(itemsByKey::get) }
            model.reportViewport(window, visible)
        }
    }
    LaunchedEffect(model, state, followsLatest, effect, window.hasNewer) {
        // The lazy list keeps a keyed top anchor when streaming or disclosure changes row heights.
        // Move it only in follow mode; geometry changes alone are not navigation intent.
        snapshotFlow { state.layoutInfo to state.canScrollForward }.collect { (_, canForward) ->
            if (canForward && model.followsLatest.value && !model.window.value.hasNewer &&
                model.pendingScrollEffect.value == null
            ) state.requestScrollToStart()
        }
    }
    LaunchedEffect(model, state, window, effect, firstCommitted, displayedRows) {
        val expected = effect ?: return@LaunchedEffect
        if (model.pendingScrollEffect.value !== expected || model.window.value !== window) return@LaunchedEffect
        when (val target = expected.target) {
            AcpHistoryScrollTarget.Latest -> {
                if (window.hasNewer) return@LaunchedEffect
                state.requestScrollToStart()
                withFrameNanos {}
                withFrameNanos {}
                snapshotFlow { state.layoutInfo to state.canScrollForward }.first { (layout, canForward) ->
                    layout.viewportSize > 0 && layout.totalItemsCount == displayedRows && !canForward
                }
            }
            is AcpHistoryScrollTarget.Item -> {
                val position = (0 until window.size).firstOrNull { window.peek(it) === target.item }
                    ?: return@LaunchedEffect
                val rowIndex = firstCommitted + position
                val rowKey = AcpCommittedRowKey(target.item.commitIndex)
                state.scrollToItem(rowIndex)
                withFrameNanos {}
                withFrameNanos {}
                snapshotFlow { state.layoutInfo }.first { layout ->
                    layout.visibleItemsInfo.any { it.index == rowIndex && it.key == rowKey }
                }
            }
        }
        if (model.window.value === window && model.pendingScrollEffect.value === expected) {
            model.acknowledgeScrollEffect(expected)
        }
    }

    LazyColumn(
        Modifier.fillMaxWidth().height(rows), state = state, reverseLayout = true,
        interactionSource = interaction, keyboardPageSize = { (it / 2).coerceAtLeast(1) },
    ) {
        if (showLive) {
            item(key = AcpHistoryMarker.Live) {
                MosaicAcpLiveHistory(model, checkNotNull(runningLabel), window.peek(0) is AcpHistoryItem.Assistant)
            }
        }
        if (newerMarker != null) {
            item(key = AcpHistoryMarker.Newer) {
                AcpHistoryMarkerText(newerMarker, loadState is AcpHistoryLoadState.Failed)
            }
        }
        items(
            count = window.size,
            key = { index -> window.peek(index)?.let { AcpCommittedRowKey(it.commitIndex) } ?: AcpMissingRowKey(index) },
            contentType = { window.peek(it)?.let { item -> item::class } ?: AcpMissingRowKey::class },
        ) { index ->
            window[index]?.let { item ->
                val rowKey = AcpCommittedRowKey(item.commitIndex)
                val focus = remember(rowKey) { FocusRequester() }
                DisposableEffect(rowKey, focus) {
                    focusRequesters[rowKey] = focus
                    onDispose { if (focusRequesters[rowKey] === focus) focusRequesters.remove(rowKey) }
                }
                MosaicAcpHistoryRow(
                    item,
                    consecutiveAssistant = index + 1 < window.size && window.peek(index + 1) is AcpHistoryItem.Assistant,
                    focusRequester = focus,
                )
            }
        }
        if (olderMarker) item(key = AcpHistoryMarker.Older) { AcpHistoryMarkerText("Loading older history…") }
    }
}

private data class AcpCommittedRowKey(val commitIndex: Int)
private data class AcpMissingRowKey(val position: Int)
private enum class AcpHistoryMarker { Live, Older, Newer }
