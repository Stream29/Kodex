package io.github.stream29.kodex.app.tui.renderer.history

import io.github.stream29.kodex.app.tui.components.history.WrappedHistoryText
import io.github.stream29.kodex.frontend.component.history.view.HistoryContentRenderer
import io.github.stream29.kodex.frontend.component.history.view.HistoryItemContent
import io.github.stream29.kodex.frontend.component.history.view.HistoryListRenderer
import io.github.stream29.kodex.frontend.component.history.view.HistoryListScope
import io.github.stream29.kodex.frontend.component.history.view.rememberHistoryLatestReturn
import io.github.stream29.kodex.frontend.component.history.view.roundToMilliseconds

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.focus.focusCursor
import com.jakewharton.mosaic.focus.focusable
import com.jakewharton.mosaic.layout.drawBehind
import com.jakewharton.mosaic.layout.fillMaxSize
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.padding
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Spacer
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.app.tui.components.LazyColumn
import io.github.stream29.kodex.app.tui.components.LazyListItemInfo
import io.github.stream29.kodex.app.tui.components.LazyListLayoutInfo
import io.github.stream29.kodex.app.tui.components.LazyListState
import io.github.stream29.kodex.app.tui.components.MutableScrollInteractionSource
import io.github.stream29.kodex.app.tui.components.ScrollInputSource
import io.github.stream29.kodex.app.tui.components.ScrollInteraction
import io.github.stream29.kodex.app.tui.components.ScrollOrientation
import io.github.stream29.kodex.app.tui.components.ScrollState
import io.github.stream29.kodex.app.tui.components.rememberScrollState
import io.github.stream29.kodex.app.tui.components.scrollable
import io.github.stream29.kodex.app.tui.components.scrollablePaging
import io.github.stream29.kodex.app.tui.components.verticalScroll
import io.github.stream29.kodex.app.tui.components.TuiButton
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.TuiPressable
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.renderer.components.terminalDiagnosticText
import io.github.stream29.kodex.app.tui.components.tuiInteractionTextStyle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlin.time.Duration

internal class MosaicHistoryListRenderer(
    private val viewState: AgentHistoryViewState,
    private val columns: Int,
    private val rows: Int,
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
        failure: String?,
        content: (scope: HistoryListScope, pinned: Boolean) -> Unit,
    ) {
        val historyItems = window
        val pendingScrollEffect = effect
        val listState = viewState.listState
        val interactionSource = viewState.scrollInteractionSource
        val transientPrefix = firstCommittedIndex
        val entryFocusRequesters = remember(model) {
            mutableMapOf<HistoryItemViewModel, FocusRequester>()
        }

        val onLatestReturn = key(viewState) {
            rememberHistoryLatestReturn(
                model = model,
                window = historyItems,
                effect = pendingScrollEffect,
                measuredAtLatest = {
                    val layout = listState.layoutInfo
                    if (layout.totalItemsCount > 0 && layout.viewportSize > 0) !listState.canScrollForward else null
                },
            )
        }
        val scrollEffectDispatched = remember(model, viewState, pendingScrollEffect) {
            mutableStateOf(false)
        }
        val currentInput = rememberUpdatedState<(ScrollInteraction) -> Unit> { interaction ->
            if (interaction.orientation == ScrollOrientation.Vertical &&
                interaction.consumedDelta != 0 &&
                (interaction.source == ScrollInputSource.Pointer || interaction.source == ScrollInputSource.Keyboard)
            ) {
                if (pendingScrollEffect != null && scrollEffectDispatched.value) {
                    model.acknowledgeScrollEffect(pendingScrollEffect)
                }
                onLatestReturn(interaction.consumedDelta > 0)
                if (interaction.consumedDelta < 0) {
                    model.setFollowsLatest(historyItems, false)
                } else if (!listState.canScrollForward && !historyItems.hasNewer &&
                    model.pendingScrollEffect.value == null
                ) {
                    model.setFollowsLatest(historyItems, true)
                }
            }
        }
        HistoryPagingFocusEffect(listState, interactionSource) { layout, towardTop ->
            layout.historyPageFocusItem(historyItems, transientPrefix, towardTop)
                ?.let(entryFocusRequesters::get)
        }
        DisposableEffect(model, viewState) {
            // Classify on the input emitter before its following measure pass can locally follow.
            // Keep this listener across window replacement; unbind only the actual surface.
            val unbindInput = viewState.bindInput { interaction ->
                currentInput.value(interaction)
            }
            onDispose {
                unbindInput()
                model.reportViewport(model.historyItems.value, emptyList())
            }
        }
        LaunchedEffect(model, viewState, historyItems, transientPrefix) {
            snapshotFlow { listState.layoutInfo }.collect { layout ->
                model.reportViewport(historyItems, layout.visibleHistoryItems(historyItems, transientPrefix))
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
                    scrollEffectDispatched.value = true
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
                    val expectedKey = historyItems.committedKeyAt(position)
                    val rowIndex = transientPrefix + position
                    listState.scrollToItem(rowIndex)
                    scrollEffectDispatched.value = true
                    withFrameNanos {}
                    withFrameNanos {}
                    snapshotFlow { listState.layoutInfo }.first { layout ->
                        layout.visibleItemsInfo.any { it.index == rowIndex && it.key == expectedKey }
                    }
                }
            }
            if (model.historyItems.value === historyItems) model.acknowledgeScrollEffect(expected)
        }

        val failureScroll = if (failure != null) {
            key(model, window.generation, failure) { rememberScrollState() }
        } else null
        val pinnedFailure = if (rows >= 2 && columns >= 10) failure else null
        val pinnedScroll = if (pinnedFailure != null) failureScroll else null
        CompositionLocalProvider(LocalHistoryEntryFocus provides entryFocusRequesters) {
            Column(Modifier.fillMaxSize()) {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f), state = listState, reverseLayout = true,
                    interactionSource = interactionSource,
                    keyboardPageSize = { viewportSize -> (viewportSize / 2).coerceAtLeast(1) },
                ) {
                    content(MosaicHistoryListScope(this), pinnedFailure != null && pinnedScroll != null)
                }
                if (pinnedFailure != null && pinnedScroll != null) {
                    PinnedHistoryFailureBar(pinnedFailure, pinnedScroll, model::retry)
                }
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

@Composable
private fun PinnedHistoryFailureBar(
    message: String,
    scrollState: ScrollState,
    onRetry: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().height(1)) {
        Box(
            Modifier
                .weight(1f)
                .height(1)
                .scrollable(state = scrollState, wheelScrollLines = 1)
                .scrollablePaging(state = scrollState, viewportSize = { scrollState.viewportSize })
                .focusCursor(0)
                .focusable()
                .verticalScroll(state = scrollState, enabled = false),
        ) {
            WrappedHistoryText(
                message.terminalDiagnosticText(),
                color = TuiTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.width(1))
        TuiButton("Retry", onClick = onRetry)
    }
}

private val LocalHistoryEntryFocus = staticCompositionLocalOf<MutableMap<HistoryItemViewModel, FocusRequester>> {
    error("History list focus registry is not mounted")
}

/** Each expanded ancestor contributes one guide without inserting extra focus targets. */
@Composable
private fun HistoryNestedItems(content: @Composable () -> Unit) {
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

private class MosaicHistoryListScope(private val original: io.github.stream29.kodex.app.tui.components.LazyListScope) : HistoryListScope {
    override fun Row(key: Any, contentType: Any, content: @Composable () -> Unit) { original.item(key, contentType, content) }
    override fun Committed(
        window: HistoryItemWindow, contentType: (HistoryItemViewModel) -> Any,
        content: @Composable (HistoryItemViewModel) -> Unit,
    ) {
        original.items(window.size, window::committedKeyAt, { contentType(window.peek(it)) }) { position ->
            HistoryNestedRow(window.nestingDepthAt(position)) { content(window[position]) }
        }
    }
}

private data class CommittedRowKey(
    val generation: Long,
    val rowKey: Any,
)

private fun HistoryItemWindow.committedKeyAt(position: Int): CommittedRowKey =
    CommittedRowKey(generation, keyAt(position))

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
    val position = index - firstCommittedIndex
    if (position in 0 until window.size && window.committedKeyAt(position) == key) return window.peek(position)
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
