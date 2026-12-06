@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.app.acp.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.time.Duration

private const val AcpLiveKey = "acp-live-tail"

@Composable
internal fun ComposeAcpHistory(
    model: AcpHistoryViewModel,
    state: ComposeAcpSessionState,
    running: AcpSessionStateValue.Running?,
) {
    val window by model.window.collectAsState()
    val load by model.loadState.collectAsState()
    val follows by model.followsLatest.collectAsState()
    val effect by model.pendingScrollEffect.collectAsState()
    // An older window must not bridge the unseen gap by showing the current stream.
    val showLive = running != null && !window.hasNewer
    val liveRows = if (showLive) 1 else 0
    val latestKey = if (showLive) AcpLiveKey else window.peek(0)?.commitIndex
    val list = state.history
    val current by rememberUpdatedState(window)
    val currentLiveRows by rememberUpdatedState(liveRows)
    val currentLatestKey by rememberUpdatedState(latestKey)
    val scope = rememberCoroutineScope()
    var returningToLatest by remember(model, list) { mutableStateOf(false) }

    fun userScrolled(towardLatest: Boolean) {
        val activeWindow = model.window.value
        returningToLatest = towardLatest && model.pendingScrollEffect.value == null
        // A stream update can publish a new window just before the user wheels away.
        // Stop following immediately, but only resume against its measured latest row.
        if (!towardLatest || activeWindow === current) {
            model.setFollowsLatest(activeWindow, towardLatest && list.atAcpTail(current, currentLatestKey))
        }
    }
    val gesture = remember(model, list) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) {
                    if (consumed.y != 0f) userScrolled(towardLatest = consumed.y < 0)
                    else if (available.y < 0f && current.hasNewer) userScrolled(towardLatest = true)
                }
                return Offset.Zero
            }
        }
    }
    DisposableEffect(model, list) {
        onDispose { model.reportViewport(model.window.value, emptyList()) }
    }
    LaunchedEffect(model, list) {
        var previousAnchor: AcpMeasuredAnchor? = null
        snapshotFlow {
            AcpViewportSnapshot(current, currentLiveRows, list.layoutInfo, list.firstVisibleItemIndex,
                list.firstVisibleItemScrollOffset, list.isScrollInProgress)
        }.collect { snapshot ->
            if (model.window.value !== snapshot.window) return@collect
            val visible = snapshot.layout.visibleItemsInfo
            val expectedCount = snapshot.window.size + snapshot.liveRows
            if (snapshot.layout.totalItemsCount != expectedCount || visible.any { measured ->
                    val expected = if (snapshot.liveRows == 1 && measured.index == 0) AcpLiveKey
                        else snapshot.window.peek(measured.index - snapshot.liveRows)?.commitIndex
                    expected != measured.key
                }
            ) return@collect // The previous provider can still be measured during a window change.

            model.reportViewport(snapshot.window, visible.mapNotNull {
                if (it.index >= snapshot.liveRows) snapshot.window.peek(it.index - snapshot.liveRows) else null
            })
            val anchor = visible.firstOrNull { it.index == snapshot.firstIndex }?.let {
                AcpMeasuredAnchor(it.key, it.size)
            }
            val previous = previousAnchor
            previousAnchor = anchor
            if (anchor != null && previous?.key == anchor.key && previous.height != anchor.height &&
                !snapshot.scrolling && model.window.value === snapshot.window &&
                !model.followsLatest.value && model.pendingScrollEffect.value == null
            ) {
                // Reverse layout anchors from a row's bottom. Preserve its top instead when
                // a visible disclosure grows or shrinks around the user's reading position.
                list.requestScrollToItem(snapshot.firstIndex,
                    (snapshot.firstOffset + anchor.height - previous.height).coerceAtLeast(0))
            }
        }
    }
    LaunchedEffect(model, list) {
        snapshotFlow {
            returningToLatest && load == AcpHistoryLoadState.Ready && effect == null &&
                model.window.value === current && list.atAcpTail(current, currentLatestKey)
        }.collect { atTail ->
            if (atTail) {
                returningToLatest = false
                model.setFollowsLatest(current, true)
            }
        }
    }
    LaunchedEffect(model, list, window, follows, effect, latestKey) {
        if (follows && !window.hasNewer && effect == null && latestKey != null) {
            list.requestScrollToItem(0)
        }
    }
    LaunchedEffect(model, list, window, effect, liveRows, latestKey) {
        val pending = effect ?: return@LaunchedEffect
        returningToLatest = false
        val target = pending.target
        val index = when (target) {
            AcpHistoryScrollTarget.Latest -> 0
            is AcpHistoryScrollTarget.Item -> (0 until window.size).firstOrNull { window.peek(it) === target.item }
                ?.plus(liveRows) ?: return@LaunchedEffect
        }
        if (latestKey != null) {
            snapshotFlow { list.layoutInfo.viewportSize.height }.first { it > 0 }
        }
        while (model.pendingScrollEffect.value === pending && model.window.value === window) {
            val reached = when (target) {
                AcpHistoryScrollTarget.Latest -> latestKey == null && !window.hasNewer || list.atAcpTail(window, latestKey)
                is AcpHistoryScrollTarget.Item -> list.layoutInfo.visibleItemsInfo.any {
                    it.key == target.item.commitIndex && it.index == index
                }
            }
            // Item navigation should request placement at least once even if already visible.
            if (target == AcpHistoryScrollTarget.Latest && reached) {
                model.acknowledgeScrollEffect(pending)
                break
            }
            val before = list.layoutInfo
            list.requestScrollToItem(index)
            val measured = snapshotFlow { list.layoutInfo }.first { it !== before }
            if (target is AcpHistoryScrollTarget.Item &&
                measured.visibleItemsInfo.any { it.key == target.item.commitIndex } &&
                model.pendingScrollEffect.value === pending && model.window.value === window
            ) {
                model.acknowledgeScrollEffect(pending)
                break
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = list,
            reverseLayout = true,
            verticalArrangement = Arrangement.Top,
            modifier = Modifier.fillMaxSize().nestedScroll(gesture)
                .semantics { contentDescription = "ACP session history" }
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || event.isShiftPressed || event.isCtrlPressed ||
                        event.isAltPressed || event.isMetaPressed
                    ) return@onPreviewKeyEvent false
                    val direction = when (event.key) {
                        Key.PageUp -> 1
                        Key.PageDown -> -1
                        else -> return@onPreviewKeyEvent false
                    }
                    if (direction > 0 && !list.canScrollForward || direction < 0 && !list.canScrollBackward && !current.hasNewer) {
                        return@onPreviewKeyEvent false
                    }
                    scope.launch {
                        val viewport = list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset
                        val consumed = list.scrollBy(direction * (viewport / 2f).coerceAtLeast(1f))
                        if (consumed != 0f || direction < 0 && current.hasNewer) userScrolled(towardLatest = direction < 0)
                    }
                    true
                }
                .focusable(),
        ) {
            if (showLive) {
                item(key = AcpLiveKey) {
                    AcpLiveTail(model, running, suppressAssistantHeading = window.peek(0) is AcpHistoryItem.Assistant)
                }
            }
            items(window.size, key = { requireNotNull(window.peek(it)).commitIndex }) { position ->
                val item = window[position] ?: return@items
                val older = if (position + 1 < window.size) window.peek(position + 1) else null
                AcpRowHeightFloor(item.commitIndex, state) {
                    Box(Modifier.padding(bottom = 8.dp).semantics { contentDescription = "ACP history entry ${item.commitIndex}" }) {
                        AcpHistoryRow(item, state, older?.let { (item.createdAt - it.createdAt).coerceAtLeast(Duration.ZERO) },
                            suppressAssistantHeading = older is AcpHistoryItem.Assistant)
                    }
                }
            }
        }
        val marker = when (val status = load) {
            AcpHistoryLoadState.Initializing -> "Loading history…"
            AcpHistoryLoadState.LoadingOlder -> "Loading older history…"
            AcpHistoryLoadState.LoadingNewer -> "Loading newer history…"
            is AcpHistoryLoadState.Failed -> status.message
            AcpHistoryLoadState.Ready -> null
        }
        if (marker != null) {
            Surface(Modifier.align(if (load == AcpHistoryLoadState.LoadingNewer) Alignment.BottomCenter else Alignment.TopCenter),
                color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.small) {
                Text(marker, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
                    color = if (load is AcpHistoryLoadState.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

/**
 * Keeps a recomposed row at its last settled height until its asynchronous content (Markdown) has
 * filled in, or briefly gives up, so retained scroll offsets survive leaving and re-entering the page.
 */
@Composable
private fun AcpRowHeightFloor(commitIndex: Int, state: ComposeAcpSessionState, content: @Composable () -> Unit) {
    val saved = remember(commitIndex) { state.rowHeights[commitIndex] }
    var holding by remember(commitIndex) { mutableStateOf(saved != null) }
    LaunchedEffect(commitIndex, holding) {
        if (holding) {
            delay(AcpRowHeightHoldMillis)
            holding = false
        }
    }
    val floor = if (holding) with(LocalDensity.current) { (saved ?: 0).toDp() } else 0.dp
    Box(Modifier.heightIn(min = floor)) {
        Box(Modifier.onSizeChanged { size ->
            if (holding) {
                if (size.height >= (saved ?: 0)) holding = false
            } else state.rowHeights[commitIndex] = size.height
        }) { content() }
    }
}

private const val AcpRowHeightHoldMillis = 600L

private data class AcpMeasuredAnchor(val key: Any, val height: Int)

private data class AcpViewportSnapshot(
    val window: AcpHistoryWindow,
    val liveRows: Int,
    val layout: LazyListLayoutInfo,
    val firstIndex: Int,
    val firstOffset: Int,
    val scrolling: Boolean,
)

private fun LazyListState.atAcpTail(window: AcpHistoryWindow, latestKey: Any?): Boolean =
    !window.hasNewer && firstVisibleItemIndex == 0 && firstVisibleItemScrollOffset == 0 &&
        (latestKey == null && layoutInfo.totalItemsCount == 0 ||
            layoutInfo.visibleItemsInfo.any { it.index == 0 && it.key == latestKey })
