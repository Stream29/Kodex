@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.app.history.contract.*
import io.github.stream29.kodex.app.history.contract.item.*
import io.github.stream29.kodex.frontend.component.history.view.*
import io.github.stream29.kodex.frontend.component.history.viewmodel.*
import io.github.stream29.kodex.cli.app.ApplicationHistoryMenuPlacement
import kotlinx.coroutines.flow.first
import androidx.compose.ui.unit.Velocity
import kotlinx.browser.window as browserWindow
import kotlinx.coroutines.currentCoroutineContext
import org.w3c.dom.events.Event
import org.w3c.dom.pointerevents.PointerEvent as BrowserPointerEvent

internal val LocalHistoryEntryFocus = staticCompositionLocalOf<MutableMap<HistoryItemViewModel, FocusRequester>?> { null }
private val LocalHistoryStreamingMarkdown = staticCompositionLocalOf<HistoryStreamingMarkdown?> { null }

private class HistoryStreamingMarkdown(val generation: Long, val identity: HistoryStreamingIdentity) {
    val parts = mutableMapOf<Any, AssistantStreamingMarkdownHost>()
}

@Composable
internal fun retainedStreamingMarkdownHost(): AssistantStreamingMarkdownHost? {
    if (!LocalInsideStreamingItem.current) return null
    val stream = LocalHistoryStreamingMarkdown.current ?: return null
    // Both typed and legacy stream composers key each Markdown body before calling the renderer.
    val part = currentCompositeKeyHashCode
    return stream.parts.getOrPut(part, ::AssistantStreamingMarkdownHost)
}

/**
 * @property owner Null until the first mount. Unmounting does not transfer ownership.
 * @property revokeMountedGesture Null while the list is unmounted. The callback revokes gesture
 * attribution without cancelling the framework's scroll job.
 */
public actual class ComposeHistoryViewState actual constructor() {
    internal val list = LazyListState()
    internal val markdownModes = AssistantMarkdownModes()
    internal val markdownCache = AssistantMarkdownCache()
    private var streamingMarkdown: HistoryStreamingMarkdown? = null
    internal var owner: AgentHistoryViewModel? = null
    internal var revokeMountedGesture: (() -> Unit)? = null

    internal fun retainStreamingMarkdown(generation: Long, identity: Any?) {
        val key = HistoryStreamingIdentity(identity)
        if (streamingMarkdown?.let { it.generation == generation && it.identity == key } == true) return
        streamingMarkdown = identity?.let { HistoryStreamingMarkdown(generation, key) }
    }

    internal fun streamingMarkdownScope(generation: Long, identity: Any?): ProvidedValue<*> {
        retainStreamingMarkdown(generation, identity)
        return LocalHistoryStreamingMarkdown provides streamingMarkdown
    }
}

internal fun HistoryStreamingItem.Output.streamIdentity(): Any = typed?.stream ?: events

internal fun HistoryStreamingItem.Output.hasAssistantMessage(): Boolean =
    typed?.parts?.any { it is HistoryStreamingPart.Message } ?: (kind == HistoryStreamingKind.Message)

internal fun HistoryStreamingItem.Output.sameStreamAs(other: HistoryStreamingItem.Output): Boolean =
    HistoryStreamingIdentity(streamIdentity()) == HistoryStreamingIdentity(other.streamIdentity())

private fun AgentHistoryViewModel.currentWindow(): HistoryItemWindow =
    presentation?.value?.window ?: historyItems.value

private fun AgentHistoryViewModel.sampleWindowAndStreaming(): Pair<HistoryItemWindow, HistoryStreamingItem?> {
    val frame = presentation?.value
    return if (frame != null) frame.window to frame.streaming
    else historyItems.value to streamingItem.value
}

private fun isCurrentStreamingMessage(
    generation: Long,
    item: HistoryStreamingItem.Output,
    window: HistoryItemWindow,
    streaming: HistoryStreamingItem?,
): Boolean {
    if (window.generation != generation) return false
    val current = streaming as? HistoryStreamingItem.Output ?: return false
    return current.hasAssistantMessage() && item.hasAssistantMessage() && current.sameStreamAs(item)
}

internal fun ComposeHistoryViewState.canToggleStoredMarkdown(
    model: AgentHistoryViewModel, generation: Long, index: Long, item: HistoryItemViewModel,
): Boolean {
    if (owner !== model || revokeMountedGesture == null || !model.contains(generation, index)) return false
    val message = item as? MessageHistoryItemViewModel ?: return false
    if (message.index != index || message.message !is HistoryMessageEvent.Assistant) return false
    val current = model.currentWindow()
    return current.generation == generation && (0 until current.size).any { current.peek(it) === item }
}

internal fun ComposeHistoryViewState.canToggleStreamingMarkdown(
    model: AgentHistoryViewModel, generation: Long, item: HistoryStreamingItem.Output,
): Boolean {
    if (owner !== model || revokeMountedGesture == null) return false
    val (window, streaming) = model.sampleWindowAndStreaming()
    return canToggleStreamingMarkdown(model, generation, item, window, streaming)
}

internal fun ComposeHistoryViewState.canToggleStreamingMarkdown(
    model: AgentHistoryViewModel,
    generation: Long,
    item: HistoryStreamingItem.Output,
    window: HistoryItemWindow,
    streaming: HistoryStreamingItem?,
): Boolean {
    if (owner !== model || revokeMountedGesture == null) return false
    if (!isCurrentStreamingMessage(generation, item, window, streaming)) return false
    return item.typed != null || markdownModes.streamIsEligible(generation, item.streamIdentity())
}

@Composable
public actual fun rememberComposeHistoryListRenderer(
    state: ComposeHistoryViewState,
    onOpenContextMenu: ((generation: Long, storageIndex: Long, item: HistoryItemViewModel, placement: ApplicationHistoryMenuPlacement) -> Unit)?,
    canEditHistory: Boolean,
    onOpenStreamingMenu: ((generation: Long, item: HistoryStreamingItem.Output, placement: ApplicationHistoryMenuPlacement) -> Unit)?,
): HistoryListRenderer {
    val base = rememberComposeHistoryContentRenderer()
    val callback = rememberUpdatedState(onOpenContextMenu)
    val editable = rememberUpdatedState(canEditHistory)
    val streamingMenu = rememberUpdatedState(onOpenStreamingMenu)
    return remember(state, base) { ComposeHistoryListRenderer(state, base, callback, editable, streamingMenu) }
}

/**
 * @property candidate Null when no trusted primary touch is eligible for handoff. A matching
 * pointerup can hand off to a fling only during that event's DOM dispatch.
 * @property fling Null when no vertical fling owns touch attribution for this list.
 */
private class HistoryGesture(
    private val valid: () -> Boolean,
    private val onScroll: (Boolean) -> Unit,
) : NestedScrollConnection {
    private var candidate: BrowserPointerEvent? = null
    private var fling: Job? = null

    fun revoke() {
        candidate = null
        fling = null
    }

    // A second pointer may hit the native editor instead of the Compose canvas.
    fun captureDown(event: Event) {
        if (event is BrowserPointerEvent && event.isTrusted) candidate = null
    }

    fun observe(event: PointerEvent) {
        if (!valid() || event.type == PointerEventType.Scroll || event.type == PointerEventType.PanStart ||
            event.type == PointerEventType.PanMove || event.type == PointerEventType.PanEnd
        ) return revoke()
        val native = event.nativeEvent as? BrowserPointerEvent
        if (candidate?.type == "pointerup") candidate = null
        if (native != null && native.isTrusted && native.type == "pointerdown") {
            revoke()
            if (native.pointerType == "touch" && native.isPrimary && event.changes.any {
                    it.id.value == native.pointerId.toLong() && it.changedToDownIgnoreConsumed()
                }
            ) candidate = native
            return
        }
        val down = candidate ?: return
        if (native?.type == "pointercancel") {
            candidate = null
        } else if (event.type == PointerEventType.Release || native?.type == "pointerup" ||
            event.changes.any { it.id.value == down.pointerId.toLong() && it.changedToUpIgnoreConsumed() }
        ) {
            candidate = native?.takeIf { up ->
                up.isTrusted && up.pointerType == "touch" && up.isPrimary && up.type == "pointerup" &&
                    up.pointerId == down.pointerId && event.changes.any {
                        it.id.value == up.pointerId.toLong() && it.changedToUpIgnoreConsumed()
                    }
            }
        }
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (!valid()) revoke()
        if (available.x != 0f || available.y == 0f) return Velocity.Zero
        fling = null
        val release = candidate
        if (release?.type == "pointerup") {
            candidate = null
            // The scene drains the drag stop before this DOM dispatch returns.
            if (release.currentTarget != null) {
                val job = currentCoroutineContext().job
                fling = job
                job.invokeOnCompletion { finish(job) }
            }
        }
        return Velocity.Zero
    }

    private fun finish(job: Job) {
        if (fling === job) fling = null
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        finish(currentCoroutineContext().job)
        return Velocity.Zero
    }

    fun hasTouchFling(): Boolean {
        if (!valid()) revoke()
        return fling?.isActive == true
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (consumed.y == 0f) return Offset.Zero
        // Descendants scroll horizontally only; the vertical page is an ancestor.
        // Thus only this list's decay contributes vertical SideEffect consumption here.
        if (source == NestedScrollSource.UserInput) {
            fling = null
            if (!valid()) revoke()
        } else if (source != NestedScrollSource.SideEffect || !hasTouchFling()) return Offset.Zero
        onScroll(consumed.y < 0f)
        return Offset.Zero
    }
}

private class ComposeHistoryListRenderer(
    private val state: ComposeHistoryViewState, base: HistoryContentRenderer,
    private val menu: State<((Long, Long, HistoryItemViewModel, ApplicationHistoryMenuPlacement) -> Unit)?>,
    private val editable: State<Boolean>,
    private val streamingMenu: State<((Long, HistoryStreamingItem.Output, ApplicationHistoryMenuPlacement) -> Unit)?>,
) : HistoryListRenderer, HistoryContentRenderer by base {
    @Composable override fun List(
        model: AgentHistoryViewModel, window: HistoryItemWindow, followsLatest: Boolean,
        effect: HistoryScrollEffect?, firstCommittedIndex: Int, latestKey: Any?,
        failure: String?,
        content: (scope: HistoryListScope, pinned: Boolean) -> Unit,
    ) {
        val list = state.list
        val scope = rememberCoroutineScope()
        val entryFocus = remember(model) { mutableMapOf<HistoryItemViewModel, FocusRequester>() }
        val currentWindow by rememberUpdatedState(window)
        val currentFirstCommittedIndex by rememberUpdatedState(firstCommittedIndex)
        val sampled = currentHistoryPresentation(model, window)
        val presentationFlow = model.presentation
        val streaming = when {
            sampled != null -> sampled.streaming
            presentationFlow != null -> {
                val currentFrame = presentationFlow.collectAsState().value
                if (currentFrame.window.generation == window.generation) currentFrame.streaming else null
            }
            else -> model.streamingItem.collectAsState().value
        } as? HistoryStreamingItem.Output
        val effectiveLatestKey = if (firstCommittedIndex == 0 && window.size > 0 && latestKey === window.peek(0)) {
            CommittedRowKey(window.generation, window.keyAt(0))
        } else latestKey
        val reading = remember(model, state, window.generation) { HistoryReadingPosition() }
        val currentReading by rememberUpdatedState(reading)
        val focus = remember(model, state, window.generation) { HistoryViewportFocus() }
        val scene = LocalSceneFocusScope.current
        var clampedTargetItem by remember(model, state, window.generation) { mutableStateOf<HistoryItemViewModel?>(null) }
        val onLatestReturn = key(state) {
            rememberHistoryLatestReturn(
                model = model,
                window = window,
                effect = effect,
                measuredAtLatest = {
                    val layout = list.layoutInfo
                    val measuredLatest = effectiveLatestKey != null &&
                        layout.visibleItemsInfo.any { it.index == 0 && it.key == effectiveLatestKey }
                    val measuredCommitted = layout.visibleItemsInfo.any {
                        committedItemFor(it, window, firstCommittedIndex) != null
                    }
                    when {
                        !measuredLatest && !measuredCommitted -> null
                        measuredLatest && list.firstVisibleItemIndex == 0 &&
                            list.firstVisibleItemScrollOffset == 0 -> true
                        else -> false
                    }
                },
            )
        }
        val handleHistoryScroll: (towardLatest: Boolean) -> Unit = { towardLatest ->
            clampedTargetItem = null
            onLatestReturn(towardLatest)
            model.setFollowsLatest(
                window,
                !window.hasNewer && isAtLatest(list, effectiveLatestKey),
            )
        }
        val currentHandleHistoryScroll = key(model, state, window.generation) {
            rememberUpdatedState(handleHistoryScroll)
        }
        val currentLatestKey by rememberUpdatedState(effectiveLatestKey)
        val gesture = remember(model, state, window.generation) {
            val generation = window.generation
            HistoryGesture(
                valid = {
                    state.owner === model && state.revokeMountedGesture != null &&
                        model.currentWindow().generation == generation && model.pendingScrollEffect.value == null
                },
                onScroll = { towardLatest ->
                    if (model.currentWindow() === currentWindow) currentHandleHistoryScroll.value(towardLatest)
                },
            )
        }
        val currentGesture by rememberUpdatedState(gesture)
        fun compensateAnchorHeightIfNeeded() {
            val activeReading = currentReading
            if (activeReading.compensating) return
            val layout = list.layoutInfo
            val firstIndex = list.firstVisibleItemIndex
            val anchor = layout.visibleItemsInfo.firstOrNull { it.index == firstIndex }
            val previous = activeReading.measuredAnchor
            activeReading.measuredAnchor = anchor
            if (anchor != null && previous?.key == anchor.key && previous.size != anchor.size &&
                !model.followsLatest.value && model.pendingScrollEffect.value == null &&
                model.currentWindow() === currentWindow
            ) {
                // Reverse layout retains distance from the row's bottom. Compensate before draw
                // so live height changes preserve reading depth on the same frame without cancelling
                // an active wheel animation.
                val offset = list.firstVisibleItemScrollOffset
                val corrected = (offset + anchor.size - previous.size).coerceAtLeast(0)
                if (corrected != offset) {
                    activeReading.compensating = true
                    try {
                        if (list.isScrollInProgress) list.dispatchRawDelta((corrected - offset).toFloat())
                        else list.requestScrollToItem(anchor.index, corrected)
                    } finally {
                        activeReading.compensating = false
                    }
                    activeReading.measuredAnchor =
                        list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex }
                }
            }
        }
        val onRowPositioned by rememberUpdatedState(::compensateAnchorHeightIfNeeded)
        val rowPositionedCallback = remember(list) { { onRowPositioned() } }
        LaunchedEffect(state, model, window.generation) {
            state.markdownModes.retainGeneration(window.generation)
            state.markdownCache.retainGeneration(window.generation)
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
            check(state.revokeMountedGesture == null) { "History widget state is already mounted" }
            val mount = { currentGesture.revoke() }
            state.owner = model
            state.revokeMountedGesture = mount
            onDispose {
                if (state.revokeMountedGesture === mount) state.revokeMountedGesture = null
                model.reportViewport(model.currentWindow(), emptyList())
            }
        }
        SideEffect {
            if (effect != null) gesture.revoke()
            val previousWindow = reading.window
            if ((previousWindow !== window || reading.firstCommittedIndex != firstCommittedIndex) &&
                !followsLatest && effect == null
            ) {
                val layout = list.layoutInfo
                val first = layout.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex }
                val liveTailAnchor = first != null &&
                    previousWindow != null &&
                    committedItemFor(first, previousWindow, reading.firstCommittedIndex) == null
                val preservedLiveTail = if (liveTailAnchor) {
                    val collector = PrefixKeyCollectorScope()
                    content(collector, false)
                    val newIdx = collector.keys.indexOf(first.key)
                    if (newIdx >= 0) {
                        if (kotlin.math.abs(newIdx - first.index) >= 90) {
                            list.requestScrollToItem(newIdx, list.firstVisibleItemScrollOffset)
                        }
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
                if (!preservedLiveTail) {
                    // Read the last measured window directly: an input frame can run before the
                    // viewport collector is resumed, especially when the page arrives during a fling.
                    val visible = layout.visibleItemsInfo.firstOrNull {
                        previousWindow != null && committedItemFor(it, previousWindow, reading.firstCommittedIndex) != null
                    }
                    val anchor = visible?.let {
                        HistoryReadingAnchor(
                            it.key as CommittedRowKey, it.index,
                            if (it.index == list.firstVisibleItemIndex) list.firstVisibleItemScrollOffset else 0,
                        )
                    } ?: reading.anchor
                    if (anchor != null) {
                        val exact = (0 until window.size).firstOrNull { window.keyAt(it) == anchor.key.rowKey }
                        val target = exact ?: window.closestReadingPosition(anchor.key.rowKey)
                        if (target != null) {
                            val index = firstCommittedIndex + target
                            // Keep the ordinary 64-row prepend on Compose's native keyed path so
                            // it preserves the offset without cancelling active scroll input.
                            if (exact == null || first?.key != anchor.key || kotlin.math.abs(index - anchor.index) >= 90) {
                                list.requestScrollToItem(index, if (exact != null) anchor.offset else 0)
                            }
                        }
                    }
                }
            }
            reading.window = window
            reading.firstCommittedIndex = firstCommittedIndex
        }
        LaunchedEffect(model, state, window, firstCommittedIndex) {
            snapshotFlow { list.layoutInfo }.collect { layout ->
                val firstIndex = list.firstVisibleItemIndex
                val anchor = layout.visibleItemsInfo.firstOrNull { it.index == firstIndex }
                val visible = layout.visibleItemsInfo.mapNotNull { committedItemFor(it, window, firstCommittedIndex) }
                layout.visibleItemsInfo.firstOrNull { committedItemFor(it, window, firstCommittedIndex) != null }?.let {
                    reading.anchor = HistoryReadingAnchor(
                        it.key as CommittedRowKey, it.index,
                        if (it.index == firstIndex) list.firstVisibleItemScrollOffset else 0,
                    )
                }
                if (!reading.compensating && list.layoutInfo === layout &&
                    (anchor == null || reading.measuredAnchor?.key != anchor.key)
                ) {
                    reading.measuredAnchor = anchor
                }
                model.reportViewport(window, visible)
            }
        }
        LaunchedEffect(model, state, window, followsLatest, effect, firstCommittedIndex) {
            if (followsLatest && !window.hasNewer && effect == null) {
                clampedTargetItem = null
                // Even a no-op request cancels decay while the outer page may still be scrolling.
                if (!gesture.hasTouchFling() || !isAtLatest(list, currentLatestKey)) {
                    list.requestScrollToItem(0)
                }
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
        fun focusVisibleEdge(forward: Boolean) {
            if (focus.pressed || scene?.isTop == false || scene?.host?.browser?.allowsRecovery == false ||
                model.pendingScrollEffect.value != null || model.currentWindow() !== currentWindow
            ) return
            val layout = list.layoutInfo
            // Reverse layout: increasing offsets lead towards the visual top.
            val visible = layout.visibleItemsInfo
            for (info in if (forward) visible.asReversed() else visible) {
                if (info.offset < layout.viewportStartOffset || info.offset + info.size > layout.viewportEndOffset) continue
                val item = committedItemFor(info, currentWindow, currentFirstCommittedIndex) ?: continue
                if (item !is WorkGroupHistoryItemViewModel && entryFocus[item]?.requestFocus() == true) return
            }
        }
        LaunchedEffect(model, state, focus, effect, scene) {
            if (effect != null) return@LaunchedEffect
            snapshotFlow { if (focus.pressed) null else list.layoutInfo }
                .collect { layout ->
                    // A focused lazy item stays pinned even after all of its pixels leave the viewport.
                    val key = focus.row ?: return@collect
                    if (layout != null && layout === list.layoutInfo && focus.page?.isActive != true &&
                        layout.visibleItemsInfo.none { it.key == key }
                    ) {
                        focusVisibleEdge(list.lastScrolledForward)
                    }
                }
        }
        val failureScroll = if (failure != null) {
            key(model, window.generation, failure) { rememberScrollState() }
        } else null
        CompositionLocalProvider(
            LocalHistoryEntryFocus provides entryFocus,
            LocalAssistantMarkdownCache provides state.markdownCache,
            LocalMarkdownRecordedImages provides remember(model, window.generation) {
                MarkdownRecordedImages(model, window.generation, model::readRecordedImage)
            },
            state.streamingMarkdownScope(window.generation, streaming?.streamIdentity()),
        ) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val pinnedFailure = if (maxHeight >= 64.dp && maxWidth >= 144.dp) failure else null
                val pinnedScroll = if (pinnedFailure != null) failureScroll else null
                Column(Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = list,
                        reverseLayout = true,
                        verticalArrangement = Arrangement.Top,
                        modifier = Modifier.fillMaxWidth().weight(1f).nestedScroll(gesture)
                .pointerInput(focus) {
                    val capture: (Event) -> Unit = gesture::captureDown
                    try {
                        browserWindow.addEventListener("pointerdown", capture, true)
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                focus.pressed = event.changes.any { it.pressed }
                                gesture.observe(event)
                            }
                        }
                    } finally {
                        browserWindow.removeEventListener("pointerdown", capture, true)
                        gesture.revoke()
                        focus.pressed = false
                    }
                }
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
                    gesture.revoke()
                    focus.page?.cancel()
                    scope.launch {
                        focus.page = coroutineContext.job
                        val viewport = list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset
                        val consumed = list.scrollBy(direction * (viewport / 2f).coerceAtLeast(1f))
                        if (consumed == 0f || state.owner !== model || model.currentWindow().generation != generation)
                            return@launch
                        currentHandleHistoryScroll.value(consumed < 0f)
                        withFrameNanos { }
                        if (focus.row != null && currentWindow.generation == generation) focusVisibleEdge(direction > 0)
                    }
                    true
                }) {
                        content(
                            ComposeHistoryListScope(this, focus, rowPositionedCallback),
                            pinnedFailure != null && pinnedScroll != null,
                        )
                    }
                    if (pinnedFailure != null && pinnedScroll != null) {
                        PinnedHistoryFailureBanner(pinnedFailure, pinnedScroll, model::retry)
                    }
                }
            }
        }
    }
    @Composable override fun StoredItem(item: HistoryItemViewModel, generation: Long) {
        val message = item as? MessageHistoryItemViewModel
        val displayable = message?.message is HistoryMessageEvent.Assistant
        val callback = if (menu.value == null || (!editable.value && !displayable)) null else { child: HistoryItemViewModel, index: Long, placement: ApplicationHistoryMenuPlacement ->
            menu.value?.invoke(generation, index, child, placement)
            Unit
        }
        val messageIndex = message?.index
        CompositionLocalProvider(
            LocalEnvironmentHistoryGeneration provides generation,
            LocalAssistantMarkdownRaw provides (messageIndex != null && state.markdownModes.storedIsRaw(generation, messageIndex)),
        ) {
            HistoryItemContent(item, rememberComposeHistoryItemRenderer(callback))
        }
    }
    @Composable override fun NestedRow(depth: Int, content: @Composable () -> Unit) {
        if (depth == 0) {
            content()
        } else {
            Box(
                Modifier.fillMaxWidth()
                    .historyNestingGuides(depth, MaterialTheme.colorScheme.outlineVariant.copy(alpha = HistoryGuideLineAlpha))
                    .testTag("history-open-commit-guide"),
            ) { content() }
        }
    }
    @Composable override fun StreamingWorkGroupHeading(
        title: String, expanded: Boolean, onToggle: () -> Unit,
    ) {
        val colors = MaterialTheme.colorScheme
        val disclosure = if (expanded) HistoryDisclosureState.Expanded else HistoryDisclosureState.Collapsed
        CompactTextButton(
            onToggle,
            Modifier.fillMaxWidth().semantics {
                contentDescription = "History group: $title"
                stateDescription = disclosure.name
            },
            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
        ) {
            HistoryDisclosureIndicator(disclosure, colors.onSurfaceVariant)
            CompositionLocalProvider(LocalInsideGroupHeading provides true) {
                Box(Modifier.weight(1f).padding(start = 4.dp)) { Heading(title, HistoryTextStyle.Dim) }
            }
        }
    }
    @Composable override fun StreamingItem(
        model: AgentHistoryViewModel, generation: Long, item: HistoryStreamingItem,
        content: @Composable () -> Unit,
    ) {
        val output = item as? HistoryStreamingItem.Output
        val inheritedMarkdown = LocalHistoryStreamingMarkdown.current
        val matchingMarkdown = output?.let {
            val identity = HistoryStreamingIdentity(it.streamIdentity())
            inheritedMarkdown?.takeIf { retained -> retained.generation == generation && retained.identity == identity }
        }
        if (output == null || !output.hasAssistantMessage()) {
            CompositionLocalProvider(
                LocalInsideStreamingItem provides (output != null),
                LocalHistoryStreamingMarkdown provides matchingMarkdown,
            ) {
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
                val (window, currentStreaming) = model.sampleWindowAndStreaming()
                if ((state.owner == null || state.owner === model) &&
                    isCurrentStreamingMessage(generation, output, window, currentStreaming)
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
                .then(if (streamingMenu.value != null && eligible) {
                    Modifier.kodexFocusRing(MaterialTheme.shapes.extraSmall)
                } else Modifier)
                .focusable(enabled = streamingMenu.value != null && eligible),
        ) {
            CompositionLocalProvider(
                LocalInsideStreamingItem provides true,
                LocalHistoryStreamingMarkdown provides matchingMarkdown,
                LocalAssistantMarkdownRaw provides state.markdownModes.streamIsRaw(generation, streamId),
                LocalAssistantStreamEligibility provides { isEligible ->
                    if (isEligible != null && (state.owner == null || state.owner === model)) {
                        val (window, currentStreaming) = model.sampleWindowAndStreaming()
                        if (isCurrentStreamingMessage(generation, output, window, currentStreaming)) {
                            state.markdownModes.reportStreamEligibility(generation, streamId, isEligible)
                        }
                    }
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
    @Composable override fun Marker(value: String, failed: Boolean, onRetry: (() -> Unit)?) {
        if (onRetry == null) {
            Marker(value, failed)
            return
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Marker(value, failed)
            CompactTextButton(onClick = onRetry) { Text("Retry") }
        }
    }
    override fun streamingContentChanged(model: AgentHistoryViewModel) {
        if (model.followsLatest.value && model.pendingScrollEffect.value == null &&
            (state.list.firstVisibleItemIndex != 0 || state.list.firstVisibleItemScrollOffset != 0)
        ) {
            state.list.requestScrollToItem(0)
        }
    }
}

@Composable
private fun PinnedHistoryFailureBanner(
    message: String,
    scrollState: ScrollState,
    onRetry: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().height(32.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .kodexFocusRing(MaterialTheme.shapes.extraSmall)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown || event.isShiftPressed ||
                            event.isCtrlPressed || event.isAltPressed || event.isMetaPressed
                        ) {
                            return@onPreviewKeyEvent false
                        }
                        val direction = when (event.key) {
                            Key.PageUp -> -1
                            Key.PageDown -> 1
                            else -> return@onPreviewKeyEvent false
                        }
                        val viewport = scrollState.viewportSize
                        if (viewport <= 0) return@onPreviewKeyEvent false
                        scrollState.dispatchRawDelta((direction * viewport).toFloat()) != 0f
                    }
                    .focusable(),
            ) {
                Text(
                    text = message,
                    modifier = Modifier.fillMaxSize().verticalScroll(scrollState),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            CompactTextButton(onClick = onRetry) { Text("Retry") }
        }
    }
}

private data class CommittedRowKey(val generation: Long, val rowKey: Any)

private class HistoryViewportFocus {
    var row: CommittedRowKey? = null
    var pressed by mutableStateOf(false)
    var page: Job? = null
}

private data class HistoryReadingAnchor(val key: CommittedRowKey, val index: Int, val offset: Int)

private class HistoryReadingPosition {
    var window: HistoryItemWindow? = null
    var firstCommittedIndex = 0
    var anchor: HistoryReadingAnchor? = null
    var measuredAnchor: LazyListItemInfo? = null
    var compensating = false
}

private class PrefixKeyCollectorScope : HistoryListScope {
    val keys = mutableListOf<Any>()
    private var seenCommitted = false

    override fun Row(key: Any, contentType: Any, content: @Composable () -> Unit) {
        if (!seenCommitted) keys.add(key)
    }

    override fun Committed(
        window: HistoryItemWindow,
        contentType: (HistoryItemViewModel) -> Any,
        content: @Composable (HistoryItemViewModel) -> Unit,
    ) {
        seenCommitted = true
    }
}

internal fun HistoryItemWindow.closestReadingPosition(key: Any): Int? {
    val rowKey = key as? HistoryRowKey ?: return null
    val committedPos = if (rowKey.kind == HistoryRowKind.Committed && rowKey.commitIndex > 0L && rowKey.partIndex >= 0) {
        HistoryPosition(rowKey.commitIndex, rowKey.partIndex)
    } else null
    if (committedPos != null) {
        var groupIndex: Int? = null
        for (index in 0 until size) {
            when (val item = peek(index)) {
                is ProgressNoteHistoryItemViewModel -> {
                    val range = item.workPositionRange
                    if (range != null && committedPos in range) return index
                }
                is WorkGroupHistoryItemViewModel -> {
                    if (groupIndex == null && committedPos in item.positionRange) {
                        groupIndex = index
                    }
                }
                else -> Unit
            }
        }
        groupIndex?.let { return it }
    }
    return (0 until size).firstOrNull {
        val row = keyAt(it) as? HistoryRowKey
        row != null && (row.commitIndex < rowKey.commitIndex ||
            (row.commitIndex == rowKey.commitIndex && row.partIndex <= rowKey.partIndex))
    } ?: (size - 1).takeIf { it >= 0 }
}

private fun isAtLatest(list: LazyListState, latestKey: Any?): Boolean =
    latestKey != null && list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0 &&
        list.layoutInfo.visibleItemsInfo.any { it.index == 0 && it.key == latestKey }

private fun committedItemFor(
    info: LazyListItemInfo, window: HistoryItemWindow, firstCommittedIndex: Int,
): HistoryItemViewModel? {
    val pos = info.index - firstCommittedIndex
    if (pos !in 0 until window.size) return null
    val expected = CommittedRowKey(window.generation, window.keyAt(pos))
    return if (info.key == expected) window.peek(pos) else null
}

private class ComposeHistoryListScope(
    private val original: androidx.compose.foundation.lazy.LazyListScope,
    private val focus: HistoryViewportFocus,
    private val onRowPositioned: () -> Unit,
) : HistoryListScope {
    override fun Row(key: Any, contentType: Any, content: @Composable () -> Unit) {
        original.item(key, contentType) {
            Box(Modifier.onGloballyPositioned { onRowPositioned() }) {
                content()
            }
        }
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
            val olderIsAssistant = (older as? MessageHistoryItemViewModel)?.message is HistoryMessageEvent.Assistant
            val depth = window.nestingDepthAt(pos)
            CompositionLocalProvider(
                LocalSuppressAssistantHeading provides olderIsAssistant,
                LocalHistoryNestingDepth provides depth,
            ) {
                val key = CommittedRowKey(window.generation, window.keyAt(pos))
                Box(Modifier.onGloballyPositioned { onRowPositioned() }.onFocusChanged {
                    if (it.hasFocus) focus.row = key
                    else if (focus.row == key) focus.row = null
                }.focusGroup()) {
                    content(current)
                }
            }
        }
    }
}
