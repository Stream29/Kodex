@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.focusable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry
import io.github.stream29.kodex.app.history.contract.*
import io.github.stream29.kodex.app.history.contract.item.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.cli.history.*
import io.github.stream29.kodex.cli.app.ApplicationHistoryMenuPlacement
import kotlinx.coroutines.flow.first

internal val LocalHistoryEntryFocus = staticCompositionLocalOf<MutableMap<HistoryItemViewModel, FocusRequester>?> { null }

public actual class ComposeHistoryViewState actual constructor() {
    internal val list = LazyListState()
    internal val markdownModes = AssistantMarkdownModes()
    internal var owner: AgentHistoryViewModel? = null
    internal var mount: Any? = null
}

internal fun HistoryStreamingItem.Output.streamIdentity(): Any = typed?.stream ?: events

internal fun HistoryStreamingItem.Output.hasAssistantMessage(): Boolean =
    typed?.parts?.any { it is HistoryStreamingPart.Message } ?: (kind == HistoryStreamingKind.Message)

internal fun HistoryStreamingItem.Output.sameStreamAs(other: HistoryStreamingItem.Output): Boolean =
    HistoryStreamingIdentity(streamIdentity()) == HistoryStreamingIdentity(other.streamIdentity())

private fun AgentHistoryViewModel.currentWindow(): HistoryItemWindow =
    presentation?.value?.window ?: historyItems.value

private fun AgentHistoryViewModel.currentStreaming(): HistoryStreamingItem? =
    presentation?.value?.streaming ?: streamingItem.value

internal fun ComposeHistoryViewState.canToggleStoredMarkdown(
    model: AgentHistoryViewModel, generation: Long, index: Int, item: HistoryItemViewModel,
): Boolean {
    if (owner !== model || mount == null || !model.contains(generation, index)) return false
    val message = item as? MessageHistoryItemViewModel ?: return false
    if (message.index != index || (message.state.value as? MessageHistoryItemState.Ready)?.event !is StableAssistantMessage) return false
    val current = model.currentWindow()
    return current.generation == generation && (0 until current.size).any { current.peek(it) === item }
}

internal fun ComposeHistoryViewState.canToggleStreamingMarkdown(
    model: AgentHistoryViewModel, generation: Long, item: HistoryStreamingItem.Output,
): Boolean {
    if (owner !== model || mount == null || model.currentWindow().generation != generation) return false
    val current = model.currentStreaming() as? HistoryStreamingItem.Output ?: return false
    if (!current.hasAssistantMessage() || !item.hasAssistantMessage() || !current.sameStreamAs(item)) return false
    return item.typed != null || markdownModes.streamIsEligible(generation, item.streamIdentity())
}

@Composable
public actual fun rememberComposeHistoryListRenderer(
    state: ComposeHistoryViewState,
    onOpenContextMenu: ((generation: Long, storageIndex: Int, item: HistoryItemViewModel, placement: ApplicationHistoryMenuPlacement) -> Unit)?,
    canEditHistory: Boolean,
    onOpenStreamingMenu: ((generation: Long, item: HistoryStreamingItem.Output, placement: ApplicationHistoryMenuPlacement) -> Unit)?,
): HistoryListRenderer {
    val base = rememberComposeHistoryContentRenderer()
    val callback = rememberUpdatedState(onOpenContextMenu)
    val editable = rememberUpdatedState(canEditHistory)
    val streamingMenu = rememberUpdatedState(onOpenStreamingMenu)
    return remember(state, base) { ComposeHistoryListRenderer(state, base, callback, editable, streamingMenu) }
}

private class ComposeHistoryListRenderer(
    private val state: ComposeHistoryViewState, base: HistoryContentRenderer,
    private val menu: State<((Long, Int, HistoryItemViewModel, ApplicationHistoryMenuPlacement) -> Unit)?>,
    private val editable: State<Boolean>,
    private val streamingMenu: State<((Long, HistoryStreamingItem.Output, ApplicationHistoryMenuPlacement) -> Unit)?>,
) : HistoryListRenderer, HistoryContentRenderer by base {
    @Composable override fun List(
        model: AgentHistoryViewModel, window: HistoryItemWindow, followsLatest: Boolean,
        effect: HistoryScrollEffect?, firstCommittedIndex: Int, latestKey: Any?,
        content: (HistoryListScope) -> Unit,
    ) {
        val list = state.list
        val scope = rememberCoroutineScope()
        val entryFocus = remember(model) { mutableMapOf<HistoryItemViewModel, FocusRequester>() }
        val currentWindow by rememberUpdatedState(window)
        val currentFirstCommittedIndex by rememberUpdatedState(firstCommittedIndex)
        val presentation = model.presentation?.collectAsState()?.value
        val streaming = (presentation?.streaming ?: model.streamingItem.collectAsState().value) as? HistoryStreamingItem.Output
        val effectiveLatestKey = if (firstCommittedIndex == 0 && window.size > 0 && latestKey === window.peek(0)) {
            CommittedRowKey(window.generation, window.keyAt(0))
        } else latestKey
        var lastUserScrollDelta by remember(model, state, window.generation) { mutableFloatStateOf(0f) }
        var clampedTargetItem by remember(model, state, window.generation) { mutableStateOf<HistoryItemViewModel?>(null) }
        LaunchedEffect(state, model, window.generation) {
            state.markdownModes.retainGeneration(window.generation)
        }
        LaunchedEffect(
            state, model, window.generation,
            HistoryStreamingIdentity(streaming?.streamIdentity()),
            streaming?.hasAssistantMessage(),
        ) {
            state.markdownModes.retainStream(
                window.generation, streaming?.takeIf { it.hasAssistantMessage() }?.streamIdentity(),
            )
        }
        DisposableEffect(model, state) {
            check(state.owner == null || state.owner === model) { "History widget state belongs to another owner" }
            check(state.mount == null) { "History widget state is already mounted" }
            val mount = Any()
            state.owner = model
            state.mount = mount
            onDispose {
                if (state.mount === mount) state.mount = null
                model.reportViewport(model.currentWindow(), emptyList())
            }
        }
        LaunchedEffect(model, state, window, effect, effectiveLatestKey, firstCommittedIndex) {
            if (effect != null) lastUserScrollDelta = 0f
            var previousAnchor: LazyListItemInfo? = null
            snapshotFlow { list.layoutInfo to lastUserScrollDelta }.collect { (layout, delta) ->
                val anchor = layout.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex }
                val previous = previousAnchor
                previousAnchor = anchor
                if (anchor != null && previous?.key == anchor.key && previous.size != anchor.size &&
                    !model.followsLatest.value && model.pendingScrollEffect.value == null &&
                    model.currentWindow() === window && !list.isScrollInProgress
                ) {
                    // Reverse layout retains distance from the row's bottom. Preserve its reading
                    // position from the top instead when an already-visible row changes height.
                    list.requestScrollToItem(anchor.index,
                        (list.firstVisibleItemScrollOffset + anchor.size - previous.size).coerceAtLeast(0))
                }
                model.reportViewport(
                    window,
                    layout.visibleItemsInfo.mapNotNull { committedItemFor(it, window, firstCommittedIndex) },
                )
                // The last newer page can arrive after the input animation has already stopped.
                // Settle that genuine return only against the new provider's measured latest key.
                if (delta < 0f && !window.hasNewer && model.loadState.value == AgentHistoryLoadState.Ready &&
                    model.currentWindow() === window &&
                    model.pendingScrollEffect.value == null && effectiveLatestKey != null &&
                    list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0 &&
                    layout.visibleItemsInfo.any { it.index == 0 && it.key == effectiveLatestKey }
                ) {
                    lastUserScrollDelta = 0f
                    model.setFollowsLatest(window, true)
                }
            }
        }
        LaunchedEffect(model, state, window, followsLatest, effect, firstCommittedIndex) {
            if (followsLatest && !window.hasNewer && effect == null) {
                clampedTargetItem = null
                list.requestScrollToItem(0)
            } else if (!followsLatest && effect == null) {
                val anchored = clampedTargetItem
                val targetPos = if (anchored == null) null else (0 until window.size).firstOrNull { window.peek(it) === anchored }
                if (targetPos != null) {
                    val targetIdx = targetPos + firstCommittedIndex
                    val before = list.layoutInfo
                    list.requestScrollToItem(targetIdx)
                    snapshotFlow { list.layoutInfo }.first { it !== before }
                    if (list.firstVisibleItemIndex >= targetIdx) clampedTargetItem = null
                }
            }
        }
        LaunchedEffect(model, state, window, effect, firstCommittedIndex, effectiveLatestKey) {
            val expected = effect ?: return@LaunchedEffect
            clampedTargetItem = null
            if (expected.generation != window.generation || model.pendingScrollEffect.value !== expected) return@LaunchedEffect
            val target = expected.target
            val index = when (target) {
                HistoryScrollTarget.Latest -> 0
                is HistoryScrollTarget.Item -> (0 until window.size).firstOrNull { window.peek(it) === target.item }
                    ?.plus(firstCommittedIndex) ?: return@LaunchedEffect
            }
            while (true) {
                if (!expected.isCurrent() || model.pendingScrollEffect.value !== expected) {
                    model.acknowledgeScrollEffect(expected)
                    return@LaunchedEffect
                }
                val before = list.layoutInfo
                list.requestScrollToItem(index)
                val measured = snapshotFlow { list.layoutInfo }.first { it !== before }
                val reached = when (target) {
                    HistoryScrollTarget.Latest -> effectiveLatestKey != null &&
                        measured.visibleItemsInfo.any { it.index == 0 && it.key == effectiveLatestKey } &&
                        list.firstVisibleItemScrollOffset == 0
                    is HistoryScrollTarget.Item -> measured.visibleItemsInfo.any {
                        committedItemFor(it, window, firstCommittedIndex) === target.item
                    }
                }
                if (reached) break
            }
            if (model.pendingScrollEffect.value === expected && model.currentWindow() === window &&
                window.generation == expected.generation
            ) {
                if (target is HistoryScrollTarget.Item && list.firstVisibleItemIndex < index) {
                    clampedTargetItem = target.item
                }
                model.acknowledgeScrollEffect(expected)
            }
        }
        val gesture = remember(model, state, window.generation) {
            object : NestedScrollConnection {
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    if (source == NestedScrollSource.UserInput && consumed.y != 0f) {
                        clampedTargetItem = null
                        val newest = list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0
                        lastUserScrollDelta = if (currentWindow.hasNewer && model.pendingScrollEffect.value == null) consumed.y else 0f
                        model.setFollowsLatest(currentWindow, newest && !currentWindow.hasNewer)
                    }
                    return Offset.Zero
                }
            }
        }
        CompositionLocalProvider(LocalHistoryEntryFocus provides entryFocus) {
            LazyColumn(
                state = list,
                reverseLayout = true,
                verticalArrangement = Arrangement.Top,
                modifier = Modifier.fillMaxSize().nestedScroll(gesture)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || event.isShiftPressed || event.isCtrlPressed ||
                        event.isAltPressed || event.isMetaPressed) return@onPreviewKeyEvent false
                    val direction = when (event.key) {
                        Key.PageUp -> 1
                        Key.PageDown -> -1
                        else -> return@onPreviewKeyEvent false
                    }
                    if (if (direction > 0) !list.canScrollForward else !list.canScrollBackward)
                        return@onPreviewKeyEvent false
                    val generation = currentWindow.generation
                    scope.launch {
                        val viewport = list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset
                        val consumed = list.scrollBy(direction * (viewport / 2f).coerceAtLeast(1f))
                        if (consumed == 0f || state.owner !== model || model.currentWindow().generation != generation)
                            return@launch
                        clampedTargetItem = null
                        val newest = list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0
                        lastUserScrollDelta = if (currentWindow.hasNewer && model.pendingScrollEffect.value == null) -consumed else 0f
                        model.setFollowsLatest(currentWindow, newest && !currentWindow.hasNewer)
                        withFrameNanos { }
                        val layout = list.layoutInfo
                        val candidates = layout.visibleItemsInfo.mapNotNull { info ->
                            val item = committedItemFor(info, currentWindow, currentFirstCommittedIndex)
                            if (item != null && item !is WorkGroupHistoryItemViewModel &&
                                info.offset >= layout.viewportStartOffset && info.offset + info.size <= layout.viewportEndOffset
                            ) info to item else null
                        }
                        val target = if (direction > 0) candidates.maxByOrNull { it.first.offset + it.first.size }
                            else candidates.minByOrNull { it.first.offset }
                        target?.second?.let { entryFocus[it]?.requestFocus() }
                    }
                    true
                }) {
                content(ComposeHistoryListScope(this))
            }
        }
    }
    @Composable override fun StoredItem(item: HistoryItemViewModel, generation: Long, shellSessions: AgentShellSessionRegistry?) {
        val message = item as? MessageHistoryItemViewModel
        val messageState = message?.state?.collectAsState()?.value
        val displayable = (messageState as? MessageHistoryItemState.Ready)?.event is StableAssistantMessage
        val callback = if (menu.value == null || (!editable.value && !displayable)) null else { child: HistoryItemViewModel, index: Int, placement: ApplicationHistoryMenuPlacement ->
            menu.value?.invoke(generation, index, child, placement)
            Unit
        }
        val messageIndex = message?.index
        CompositionLocalProvider(
            LocalHistoryNestingDepth provides 0,
            LocalAssistantMarkdownRaw provides (messageIndex != null && state.markdownModes.storedIsRaw(generation, messageIndex)),
        ) {
            HistoryItemContent(item, rememberComposeHistoryItemRenderer(callback), shellSessions)
        }
    }
    @Composable override fun StreamingItem(
        model: AgentHistoryViewModel, generation: Long, item: HistoryStreamingItem,
        content: @Composable () -> Unit,
    ) {
        val output = item as? HistoryStreamingItem.Output
        if (output == null || !output.hasAssistantMessage()) {
            CompositionLocalProvider(LocalInsideStreamingItem provides (output != null)) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    content()
                }
            }
            return
        }
        val streamId = output.streamIdentity()
        val origin = remember(model, HistoryStreamingIdentity(streamId)) { ComposeMenuOrigin() }
        if (output.typed != null) {
            SideEffect {
                val current = model.currentStreaming() as? HistoryStreamingItem.Output
                if ((state.owner == null || state.owner === model) && model.currentWindow().generation == generation &&
                    current != null && current.sameStreamAs(output)
                ) state.markdownModes.reportStreamEligibility(generation, streamId, true)
            }
        }
        val eligible = output.typed != null || state.markdownModes.streamIsEligible(generation, streamId)
        DisposableEffect(origin) { onDispose { origin.bounds = null } }
        Box(
            Modifier.fillMaxWidth().semantics {
                if (eligible) contentDescription = "Streaming assistant message"
            }
                .onGloballyPositioned { origin.bounds = it.boundsInWindow() }
                .onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) { event ->
                    val open = streamingMenu.value
                    if (open != null && event.buttons.isSecondaryPressed &&
                        state.canToggleStreamingMarkdown(model, generation, output)
                    ) origin.bounds?.let { bounds ->
                        event.changes.forEach { it.consume() }
                        open(generation, output, ComposeHistoryMenuPlacement(origin, bounds, event.changes.firstOrNull()?.position))
                    }
                }
                .onPreviewKeyEvent { event ->
                    val open = streamingMenu.value
                    val bounds = origin.bounds
                    if (open != null && event.type == KeyEventType.KeyDown &&
                        (event.key == Key.Menu || event.key == Key.F10 && event.isShiftPressed) &&
                        bounds != null && state.canToggleStreamingMarkdown(model, generation, output)
                    ) {
                        open(generation, output, ComposeHistoryMenuPlacement(origin, bounds, null))
                        true
                    } else false
                }
                .focusable(enabled = streamingMenu.value != null && eligible),
        ) {
            CompositionLocalProvider(
                LocalInsideStreamingItem provides true,
                LocalAssistantMarkdownRaw provides state.markdownModes.streamIsRaw(generation, streamId),
                LocalAssistantStreamEligibility provides { isEligible ->
                    val current = model.currentStreaming() as? HistoryStreamingItem.Output
                    if (isEligible != null && (state.owner == null || state.owner === model) && model.currentWindow().generation == generation &&
                        current != null && current.hasAssistantMessage() && current.sameStreamAs(output)
                    ) state.markdownModes.reportStreamEligibility(generation, streamId, isEligible)
                },
            ) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    content()
                }
            }
        }
    }
    @Composable override fun Marker(value: String, failed: Boolean) {
        Text(value, color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    override fun streamingContentChanged(model: AgentHistoryViewModel) {
        if (model.followsLatest.value && model.pendingScrollEffect.value == null) state.list.requestScrollToItem(0)
    }
}

private data class CommittedRowKey(val generation: Long, val rowKey: Any)

private fun committedItemFor(
    info: LazyListItemInfo, window: HistoryItemWindow, firstCommittedIndex: Int,
): HistoryItemViewModel? {
    val pos = info.index - firstCommittedIndex
    if (pos !in 0 until window.size) return null
    val expected = CommittedRowKey(window.generation, window.keyAt(pos))
    return if (info.key == expected) window.peek(pos) else null
}

private class ComposeHistoryListScope(private val original: androidx.compose.foundation.lazy.LazyListScope) : HistoryListScope {
    override fun Row(key: Any, contentType: Any, content: @Composable () -> Unit) {
        original.item(key, contentType) { content() }
    }
    override fun Committed(
        window: HistoryItemWindow, contentType: (HistoryItemViewModel) -> Any,
        content: @Composable (HistoryItemViewModel) -> Unit,
    ) {
        original.items(
            window.size,
            { CommittedRowKey(window.generation, window.keyAt(it)) },
            { contentType(window.peek(it)) },
        ) { pos ->
            val current = window[pos]
            // In reverseLayout, index pos + 1 is the immediately preceding older committed item.
            val older = if (pos + 1 < window.size) window.peek(pos + 1) else null
            val olderIsAssistant = ((older as? MessageHistoryItemViewModel)?.state?.collectAsState()?.value as? MessageHistoryItemState.Ready)?.event is StableAssistantMessage
            CompositionLocalProvider(LocalSuppressAssistantHeading provides olderIsAssistant) {
                content(current)
            }
        }
    }
}
