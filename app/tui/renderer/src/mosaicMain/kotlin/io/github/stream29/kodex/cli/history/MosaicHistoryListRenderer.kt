package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.drawBehind
import com.jakewharton.mosaic.layout.fillMaxSize
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.padding
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.cli.components.LazyColumn
import io.github.stream29.kodex.cli.components.LazyListItemInfo
import io.github.stream29.kodex.cli.components.LazyListLayoutInfo
import io.github.stream29.kodex.cli.components.LazyListState
import io.github.stream29.kodex.cli.components.MutableScrollInteractionSource
import io.github.stream29.kodex.cli.components.ScrollInputSource
import io.github.stream29.kodex.cli.components.ScrollOrientation
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.TuiPopupAnchor
import io.github.stream29.kodex.cli.components.TuiPressable
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.terminalDiagnosticText
import io.github.stream29.kodex.cli.components.tuiInteractionTextStyle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlin.time.Duration

internal class MosaicHistoryListRenderer(
    private val viewState: AgentHistoryViewState,
    private val onOpenEntryContextMenu: ((
        generation: Long,
        storageIndex: Long,
        item: HistoryItemViewModel,
        anchor: TuiPopupAnchor,
        clickPosition: IntOffset?,
    ) -> Unit)?,
) : HistoryListRenderer, HistoryContentRenderer by MosaicHistoryContentRenderer() {
    @Composable override fun List(
        model: AgentHistoryViewModel, window: HistoryItemWindow, followsLatest: Boolean,
        effect: HistoryScrollEffect?, firstCommittedIndex: Int, latestKey: Any?,
        content: (HistoryListScope) -> Unit,
    ) {
        val historyItems = window
        val pendingScrollEffect = effect
        val listState = viewState.listState
        val interactionSource = viewState.scrollInteractionSource
        val transientPrefix = firstCommittedIndex
        val entryFocusRequesters = remember(model) {
            mutableMapOf<HistoryItemViewModel, FocusRequester>()
        }

        val displayedWindow = rememberUpdatedState(historyItems)
        val displayedPrefix = rememberUpdatedState(transientPrefix)
        var pendingLatestReturn by remember(model, viewState, historyItems.generation) { mutableStateOf(false) }
        SideEffect {
            if (pendingScrollEffect != null) pendingLatestReturn = false
        }
        HistoryPagingFocusEffect(listState, interactionSource) { layout, towardTop ->
            layout.historyPageFocusItem(displayedWindow.value, displayedPrefix.value, towardTop)
                ?.let(entryFocusRequesters::get)
        }
        DisposableEffect(model, viewState) {
            // Classify on the input emitter before its following measure pass can locally follow.
            // Keep this listener across window replacement; unbind only the actual surface.
            val unbindInput = viewState.bindInput { interaction ->
                val current = displayedWindow.value
                if (interaction.orientation == ScrollOrientation.Vertical &&
                    interaction.consumedDelta != 0 &&
                    (interaction.source == ScrollInputSource.Pointer || interaction.source == ScrollInputSource.Keyboard)
                ) {
                    if (interaction.consumedDelta < 0) {
                        pendingLatestReturn = false
                        model.setFollowsLatest(current, false)
                    } else {
                        pendingLatestReturn = current.hasNewer && model.pendingScrollEffect.value == null
                        if (!listState.canScrollForward && !current.hasNewer) {
                            pendingLatestReturn = false
                            model.setFollowsLatest(current, true)
                        }
                    }
                }
            }
            onDispose {
                unbindInput()
                model.reportViewport(model.historyItems.value, emptyList())
            }
        }
        LaunchedEffect(model, viewState, historyItems, transientPrefix) {
            snapshotFlow { Triple(listState.layoutInfo, pendingLatestReturn, model.loadState.value) }.collect { (layout, returning, load) ->
                model.reportViewport(historyItems, layout.visibleHistoryItems(historyItems, transientPrefix))
                if (returning && !historyItems.hasNewer && load == AgentHistoryLoadState.Ready &&
                    model.historyItems.value === historyItems &&
                    model.pendingScrollEffect.value == null &&
                    layout.totalItemsCount > 0
                ) {
                    pendingLatestReturn = false
                    if (!listState.canScrollForward) model.setFollowsLatest(historyItems, true)
                }
            }
        }
        LaunchedEffect(model, viewState, followsLatest, pendingScrollEffect) {
            // Layout/payload/stream height changes are local, not VM navigation requests.
            snapshotFlow { listState.layoutInfo to listState.canScrollForward }.collect { (_, canScroll) ->
                if (model.followsLatest.value && model.pendingScrollEffect.value == null && canScroll) {
                    listState.requestScrollToStart()
                }
            }
        }
        LaunchedEffect(model, viewState, historyItems, pendingScrollEffect, transientPrefix) {
            val expected = pendingScrollEffect ?: return@LaunchedEffect
            if (expected.generation != historyItems.generation || model.pendingScrollEffect.value !== expected) {
                return@LaunchedEffect
            }
            if (!expected.isCurrent()) {
                model.acknowledgeScrollEffect(expected)
                return@LaunchedEffect
            }
            when (val target = expected.target) {
                HistoryScrollTarget.Latest -> {
                    listState.requestScrollToStart()
                    // Wait for layout to consume the request before inspecting provider geometry.
                    withFrameNanos {}
                    withFrameNanos {}
                    snapshotFlow { listState.layoutInfo to listState.canScrollForward }
                        .first { (layout, canScroll) -> layout.totalItemsCount > 0 && !canScroll }
                }
                is HistoryScrollTarget.Item -> {
                    val position = (0 until historyItems.size).firstOrNull {
                        historyItems.peek(it) === target.item
                    } ?: return@LaunchedEffect
                    val expectedKey = historyItems.keyAt(position)
                    val rowIndex = transientPrefix + position
                    listState.scrollToItem(rowIndex)
                    withFrameNanos {}
                    withFrameNanos {}
                    snapshotFlow { listState.layoutInfo }.first { layout ->
                        layout.visibleItemsInfo.any { it.index == rowIndex && it.key == expectedKey }
                    }
                }
            }
            if (model.historyItems.value === historyItems) model.acknowledgeScrollEffect(expected)
        }

        CompositionLocalProvider(LocalHistoryEntryFocus provides entryFocusRequesters) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(), state = listState, reverseLayout = true,
                interactionSource = interactionSource,
                keyboardPageSize = { viewportSize -> (viewportSize / 2).coerceAtLeast(1) },
            ) {
                content(MosaicHistoryListScope(this))
            }
        }
    }

    @Composable override fun StoredItem(item: HistoryItemViewModel, generation: Long) {
        val registry = LocalHistoryEntryFocus.current
        val focus = remember(item) { FocusRequester() }
        DisposableEffect(item, focus) {
            registry[item] = focus
            onDispose { if (registry[item] === focus) registry.remove(item) }
        }
        HistoryItemContent(item, MosaicHistoryItemRenderer(item, generation, focus, onOpenEntryContextMenu))
    }
    @Composable override fun NestedRow(depth: Int, content: @Composable () -> Unit) {
        HistoryNestedRow(depth, content)
    }
    @Composable override fun StreamingWorkGroupHeading(
        title: String, expanded: Boolean, onToggle: () -> Unit,
    ) {
        TuiPressable(onToggle, Modifier.fillMaxWidth()) { focused, hovered, pressed ->
            val marker = if (expanded) "v" else ">"
            HistoryItemHeader(
                "$marker $title",
                elapsed = null,
                modifier = Modifier.fillMaxWidth(),
                textStyle = tuiInteractionTextStyle(selected = focused, hovered = hovered, pressed = pressed),
            )
        }
    }
    @Composable override fun Marker(value: String, failed: Boolean) {
        WrappedHistoryText(
            if (failed) value.terminalDiagnosticText() else value,
            textStyle = if (failed) TextStyle.Unspecified else TextStyle.Dim,
            color = if (failed) TuiTheme.colorScheme.error else Color.Unspecified,
        )
    }
    @Composable override fun Marker(value: String, failed: Boolean, onRetry: (() -> Unit)?) {
        if (onRetry == null) {
            Marker(value, failed)
            return
        }
        Column(Modifier.fillMaxWidth()) {
            Marker(value, failed)
            TuiButton("Retry", onClick = onRetry)
        }
    }
    override fun streamingContentChanged(model: AgentHistoryViewModel) {
        if (model.followsLatest.value && model.pendingScrollEffect.value == null) viewState.listState.requestScrollToStart()
    }
}

private val LocalHistoryEntryFocus = staticCompositionLocalOf<MutableMap<HistoryItemViewModel, FocusRequester>> {
    error("History list focus registry is not mounted")
}

/** Each expanded ancestor contributes one guide without inserting extra focus targets. */
@Composable
internal fun HistoryNestedItems(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().drawBehind {
        if (width > 0) {
            for (row in 0 until height) drawText(row, 0, "│", textStyle = TextStyle.Dim)
        }
    }.padding(left = 2)) {
        content()
    }
}

@Composable
private fun HistoryNestedRow(depth: Int, content: @Composable () -> Unit) {
    if (depth > 0) HistoryNestedItems { HistoryNestedRow(depth - 1, content) } else content()
}

private class MosaicHistoryListScope(private val original: io.github.stream29.kodex.cli.components.LazyListScope) : HistoryListScope {
    override fun Row(key: Any, contentType: Any, content: @Composable () -> Unit) { original.item(key, contentType, content) }
    override fun Committed(
        window: HistoryItemWindow, contentType: (HistoryItemViewModel) -> Any,
        content: @Composable (HistoryItemViewModel) -> Unit,
    ) {
        original.items(window.size, window::keyAt, { contentType(window.peek(it)) }) { position ->
            HistoryNestedRow(window.nestingDepthAt(position)) { content(window[position]) }
        }
    }
}

private fun LazyListLayoutInfo.visibleHistoryItems(
    window: HistoryItemWindow,
    firstCommittedIndex: Int,
): List<HistoryItemViewModel> = visibleItemsInfo.mapNotNull { info ->
    info.historyItem(window, firstCommittedIndex)
}

private fun LazyListItemInfo.historyItem(
    window: HistoryItemWindow,
    firstCommittedIndex: Int,
): HistoryItemViewModel? {
    (key as? HistoryItemViewModel)?.let { return it }
    val position = index - firstCommittedIndex
    if (position in 0 until window.size && window.keyAt(position) == key) return window.peek(position)
    return null
}

@Composable
internal fun HistoryTurnTimeMarkerRow(duration: Duration) {
    Text(
        value = "---Worked for ${duration.roundToMilliseconds()}---",
        modifier = Modifier.fillMaxWidth(),
        color = Color.Unspecified,
        textStyle = TextStyle.Dim,
    )
}

@Composable
internal fun HistoryPagingFocusEffect(
    listState: LazyListState,
    interactionSource: MutableScrollInteractionSource,
    focusTarget: (LazyListLayoutInfo, towardTop: Boolean) -> FocusRequester?,
) {
    val currentTarget = rememberUpdatedState(focusTarget)
    LaunchedEffect(listState, interactionSource) {
        interactionSource.interactions
            .filter { interaction ->
                interaction.source == ScrollInputSource.Keyboard &&
                    interaction.orientation == ScrollOrientation.Vertical
            }
            .collectLatest { interaction ->
                val expectedAnchorIndex = listState.firstVisibleItemIndex
                val expectedAnchorOffset = listState.firstVisibleItemScrollOffset
                snapshotFlow { listState.layoutInfo }
                    .first { layout ->
                        layout.matchesAnchor(
                            index = expectedAnchorIndex,
                            scrollOffset = expectedAnchorOffset,
                        )
                    }
                // Layout info is published during measure. Requesting focus then may re-enter
                // measure through BringIntoView, or compete with a dock resize on the same frame.
                withFrameNanos {}
                withFrameNanos {}
                val layoutInfo = listState.layoutInfo
                if (!layoutInfo.matchesAnchor(expectedAnchorIndex, expectedAnchorOffset)) return@collectLatest
                currentTarget.value(layoutInfo, interaction.consumedDelta < 0)?.requestFocus()
            }
    }
}

private fun LazyListLayoutInfo.matchesAnchor(
    index: Int,
    scrollOffset: Int,
): Boolean {
    val firstVisibleItem = visibleItemsInfo.firstOrNull() ?: return false
    return firstVisibleItem.index == index &&
        firstVisibleItem.offset == viewportStartOffset - scrollOffset
}

internal fun LazyListLayoutInfo.historyPageFocusItem(
    window: HistoryItemWindow,
    firstCommittedIndex: Int,
    towardTop: Boolean,
): HistoryItemViewModel? {
    val candidates = visibleItemsInfo.mapNotNull { info ->
        val item = info.historyItem(window, firstCommittedIndex) ?: return@mapNotNull null
        if (item is WorkGroupHistoryItemViewModel) return@mapNotNull null
        if (info.offset < viewportStartOffset || info.offset + info.size > viewportEndOffset) return@mapNotNull null
        info to item
    }
    val target = if (towardTop) {
        candidates.minByOrNull { (info, _) -> info.offset }
    } else {
        candidates.maxByOrNull { (info, _) -> info.offset + info.size }
    }
    return target?.second
}

@Composable
internal fun CollapsedToolHistoryRow(
    summary: String,
    status: String,
    elapsed: Duration,
    onClick: () -> Unit,
) {
    val binding = LocalMosaicEntryBinding.current
    TuiPressable(
        onClick = onClick,
        focusRequester = binding?.focusRequester,
        onSecondaryClick = binding?.onSecondaryClick,
        modifier = Modifier.fillMaxWidth(),
    ) { isFocused, isHovered, isPressed ->
        HistoryItemHeader(
            value = "> $summary",
            elapsed = elapsed,
            modifier = Modifier.fillMaxWidth(),
            color = toolHeaderColor(status),
            textStyle = tuiInteractionTextStyle(
                selected = isFocused,
                hovered = isHovered,
                pressed = isPressed,
            ),
        )
    }
}
