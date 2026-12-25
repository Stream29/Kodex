package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexLoadFailure
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexViewModel
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexWindow
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.*
import kotlinx.coroutines.launch

@Composable
internal fun rememberComposeHistoryIndexRenderer(
    onHoverChanged: (HistoryIndexInteraction, Boolean) -> Unit = { _, _ -> },
    onOpenMenu: (HistoryIndexMenuOpening) -> Unit = {},
): HistoryIndexRenderer {
    val hover = rememberUpdatedState(onHoverChanged)
    val menu = rememberUpdatedState(onOpenMenu)
    val scope = rememberCoroutineScope()
    return remember(scope) { ComposeHistoryIndexRenderer(hover, menu, RowMenuFocusRestoration(scope)) }
}

private class ComposeIndexRowOrigin(
    override val target: HistoryIndexTarget,
    side: HistoryIndexSide,
    fallback: FocusRequester?,
    private val hover: State<(HistoryIndexInteraction, Boolean) -> Unit>,
    private val menu: State<(HistoryIndexMenuOpening) -> Unit>,
) : ComposeSidebarRowOrigin(side == HistoryIndexSide.Left, fallback), HistoryIndexRowInteraction {
    override fun emitHover(hovered: Boolean) { hover.value(this, hovered) }
    override fun emitMenu() {
        if (isPlaced && target.isCurrent()) menu.value(HistoryIndexMenuOpening(ComposeIndexMenuOrigin(this, openingPoint)))
    }
}

private class ComposeIndexMenuOrigin(
    private val row: ComposeIndexRowOrigin, override val point: Offset?,
) : HistoryIndexInteraction, ComposeSidebarMenuPlacement {
    val rowFocus get() = row.rowFocus
    override val target: HistoryIndexTarget get() = row.target
    override val preferAfter: Boolean get() = row.preferAfter
    override val bounds: Rect? get() = row.bounds
    override val isPlaced: Boolean get() = row.isPlaced
    override val fallback: FocusRequester? get() = row.fallback
}

private val LocalIndexRowFocused = staticCompositionLocalOf<(() -> Unit)?> { null }

private class ComposeHistoryIndexRenderer(
    private val hover: State<(HistoryIndexInteraction, Boolean) -> Unit>,
    private val menu: State<(HistoryIndexMenuOpening) -> Unit>,
    private val restoration: RowMenuFocusRestoration,
) : HistoryIndexRenderer {
    override val canShowHover: Boolean get() = true

    @Composable override fun List(
        viewModel: HistoryIndexViewModel, window: HistoryIndexWindow, parentRowCount: Int,
        loadFailure: HistoryIndexLoadFailure?, content: (HistoryIndexListScope) -> Unit,
    ) {
        val list = rememberLazyListState()
        val scope = rememberCoroutineScope()
        var follows by remember(viewModel) { mutableStateOf(true) }
        val prependTracker = remember(viewModel) { IndexPrependTracker() }
        val followState = remember(viewModel) { IndexFollowState() }
        val olderFailureMessage = loadFailure?.takeIf { it.isOlderPage }?.message
        val followKey = IndexFollowKey(
            generation = window.generation,
            revision = window.revision,
            lastIndex = window.indexes.lastOrNull(),
            indexCount = window.indexes.size,
            parentRowCount = parentRowCount,
            isOlderPageFailure = loadFailure?.isOlderPage,
            failureMessage = loadFailure?.message,
        )
        SideEffect {
            val previousFirstIndex = prependTracker.firstIndex
            val previousOlderFailure = prependTracker.olderFailureMessage
            if (!follows &&
                prependTracker.generation == window.generation &&
                prependTracker.revision == window.revision &&
                previousFirstIndex != null
            ) {
                val previousFirstPos = window.indexes.binarySearch(previousFirstIndex)
                if (previousFirstPos >= 0) {
                    val visible = list.layoutInfo.visibleItemsInfo
                    val firstVisible = visible.firstOrNull()
                    val currentFirstIndex = list.firstVisibleItemIndex
                    val currentFirstOffset = list.firstVisibleItemScrollOffset
                    if (firstVisible != null &&
                        firstVisible.index == currentFirstIndex &&
                        firstVisible.offset == -currentFirstOffset
                    ) {
                        val hasPrepend = previousFirstPos > 0
                        val firstIsOlderFailure = firstVisible.key == OlderPageFailureKey
                        val olderFailureRemovedOrMoved = previousOlderFailure != null && olderFailureMessage == null
                        val olderFailureMessageChangedWithOffset =
                            previousOlderFailure != null &&
                                olderFailureMessage != null &&
                                olderFailureMessage != previousOlderFailure &&
                                currentFirstOffset > 0
                        if (hasPrepend ||
                            (firstIsOlderFailure && (olderFailureRemovedOrMoved || olderFailureMessageChangedWithOffset))
                        ) {
                            val prefix = (if (parentRowCount > 0) 1 else 0) + (if (olderFailureMessage != null) 1 else 0)
                            val anchor = visible.firstNotNullOfOrNull { item ->
                                val rowKey = item.key as? HistoryIndexRowKey ?: return@firstNotNullOfOrNull null
                                if (rowKey.generation != window.generation || rowKey.revision != window.revision) {
                                    return@firstNotNullOfOrNull null
                                }
                                val newPos = window.indexes.binarySearch(rowKey.index)
                                if (newPos < 0) null else item to newPos
                            }
                            if (anchor != null) {
                                val (anchorItem, newPos) = anchor
                                val targetOffset = if (anchorItem.index == currentFirstIndex) currentFirstOffset else 0
                                list.requestScrollToItem(prefix + newPos, targetOffset)
                            } else if (firstIsOlderFailure) {
                                when {
                                    olderFailureRemovedOrMoved -> list.requestScrollToItem(prefix + previousFirstPos, 0)
                                    olderFailureMessageChangedWithOffset ->
                                        list.requestScrollToItem(if (parentRowCount > 0) 1 else 0, 0)
                                }
                            }
                        }
                    }
                }
            }
            prependTracker.generation = window.generation
            prependTracker.revision = window.revision
            prependTracker.firstIndex = window.indexes.firstOrNull()
            prependTracker.olderFailureMessage = olderFailureMessage
        }
        LaunchedEffect(viewModel, list) {
            snapshotFlow { list.canScrollForward }.collect { if (!it) follows = true }
        }
        LaunchedEffect(viewModel, followKey, follows) {
            val contentChanged = followState.lastContentKey != followKey
            followState.lastContentKey = followKey
            val tailIsFailure = loadFailure != null && !loadFailure.isOlderPage && parentRowCount < 2
            val last = window.indexes.lastIndex + parentRowCount + if (loadFailure != null) 1 else 0
            if (follows && last >= 0 && (contentChanged || !tailIsFailure)) {
                list.requestScrollToItem(last)
            }
        }
        val gesture = remember(viewModel, list) {
            object : NestedScrollConnection {
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    if (source == NestedScrollSource.UserInput && consumed.y != 0f) follows = !list.canScrollForward
                    return Offset.Zero
                }
            }
        }
        CompositionLocalProvider(LocalIndexRowFocused provides {
            follows = false
            scope.launch {
                withFrameNanos { }
                follows = !list.canScrollForward
            }
        }) {
            LazyColumn(state = list, modifier = Modifier.fillMaxSize().nestedScroll(gesture)) {
                content(ComposeHistoryIndexListScope(this, olderFailureMessage != null))
            }
        }
    }

    @Composable override fun ParentAction(anchor: HistoryIndexParentAnchor, onReturn: () -> Unit) {
        CompactTextButton(onClick = onReturn, modifier = Modifier.fillMaxWidth()) {
            Text(anchor.label, modifier = Modifier.weight(1f))
        }
    }

    @Composable override fun Failure(message: String, onRetry: () -> Unit) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
            CompactTextButton(onClick = onRetry) { Text("Retry") }
        }
    }

    @Composable override fun rememberInteraction(target: HistoryIndexTarget, side: HistoryIndexSide): HistoryIndexRowInteraction {
        val fallback = LocalRowMenuFallback.current
        return remember(target, side, fallback) { ComposeIndexRowOrigin(target, side, fallback, hover, menu) }
    }

    @Composable override fun Row(
        interaction: HistoryIndexRowInteraction, presentation: HistoryIndexRowPresentation,
        onHoverChanged: (Boolean) -> Unit, onOpenMenu: () -> Unit, onEnterChild: (() -> Unit)?,
    ) {
        val origin = interaction as ComposeIndexRowOrigin
        Row(
            Modifier.fillMaxWidth().onGloballyPositioned { origin.hoverBounds = it.boundsInWindow() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) {
                SidebarPopupRow(
                    origin = origin,
                    summary = presentation.summary,
                    rowDescription = "History index ${origin.target.index}",
                    rowStateDescription = "",
                    menuActionDescription = "Open menu for history index ${origin.target.index}",
                    boldOnHover = true,
                    onFocused = LocalIndexRowFocused.current,
                    onHoverChanged = onHoverChanged,
                    onOpenMenu = onOpenMenu,
                    onClick = { origin.target.checkOut() },
                    onClickLabel = "Go to",
                )
            }
            if (onEnterChild != null) {
                CompactTextButton(
                    onClick = onEnterChild,
                    modifier = Modifier.semantics { contentDescription = "Enter subagent" },
                ) { Text("Enter", maxLines = 1) }
            }
        }
    }

    @Composable override fun Hover(
        interaction: HistoryIndexInteraction, presentation: HistoryIndexDetailPresentation, timestamp: String?,
        onHoverChanged: (Boolean) -> Unit,
    ) {
        val scroll = key(interaction) { rememberScrollState() }
        SidebarHoverPopup(interaction as ComposeIndexRowOrigin, presentation.title, onHoverChanged) {
            HistoryIndexMetadata(interaction.target.index, timestamp)
            Column(Modifier.weight(1f, fill = false).verticalScroll(scroll)) {
                HistoryIndexDetailBody(presentation)
            }
        }
    }

    @Composable override fun Menu(
        opening: HistoryIndexMenuOpening, timestamp: String?, actions: List<HistoryIndexMenuAction>, onDismiss: () -> Unit,
    ) {
        val origin = opening.interaction as ComposeIndexMenuOrigin
        val target = opening.interaction.target
        val goTo = actions.first()
        SidebarMenuPopup(
            opening = opening,
            origin = origin,
            restoration = restoration,
            rowFocus = origin.rowFocus,
            isOriginValid = {
                origin.isPlaced && target.isCurrent() && target.viewModel.window.value.revision == target.revision
            },
            actionLabel = goTo.label,
            onDismiss = onDismiss,
            onAction = goTo.onClick,
            afterAction = {
                actions.drop(1).forEach { action ->
                    key(action.key) {
                        CompactTextButton(onClick = action.onClick, modifier = Modifier.fillMaxWidth()) {
                            Text(action.label, Modifier.weight(1f))
                        }
                    }
                }
            },
        ) {
            HistoryIndexMetadata(target.index, timestamp)
        }
    }
}

@Composable
internal fun HistoryIndexMetadata(index: Long, timestamp: String?) {
    val style = MaterialTheme.typography.bodySmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Column {
        Text("Index: $index", style = style, color = color)
        if (timestamp != null) Text("Timestamp: $timestamp", style = style, color = color)
    }
}

@Composable
private fun HistoryIndexDetailBody(detail: HistoryIndexDetailPresentation) {
    val questions = detail.questionRows
    when {
        questions != null -> {
            val renderer = rememberComposeHistoryFormRenderer()
            questions.forEach { renderer.Row(it) }
        }
        else -> KodexSelectionContainer { Text(detail.content) }
    }
}

private const val OlderPageFailureKey = "history-index-failure-older"
private const val LatestFailureKey = "history-index-failure-latest"

private data class IndexFollowKey(
    val generation: Long,
    val revision: Long,
    val lastIndex: Long?,
    val indexCount: Int,
    val parentRowCount: Int,
    val isOlderPageFailure: Boolean?,
    val failureMessage: String?,
)

private class IndexFollowState {
    var lastContentKey: IndexFollowKey? = null
}

private class IndexPrependTracker {
    var generation: Long = Long.MIN_VALUE
    var revision: Long = Long.MIN_VALUE
    var firstIndex: Long? = null
    var olderFailureMessage: String? = null
}

private class ComposeHistoryIndexListScope(
    private val original: androidx.compose.foundation.lazy.LazyListScope,
    private val isOlderPageFailure: Boolean,
) : HistoryIndexListScope {
    override fun ParentRow(anchor: HistoryIndexParentAnchor, content: @Composable () -> Unit) {
        original.item(key = anchor.name) { content() }
    }

    override fun FailureRow(content: @Composable () -> Unit) {
        original.item(key = if (isOlderPageFailure) OlderPageFailureKey else LatestFailureKey) { content() }
    }

    override fun Rows(window: HistoryIndexWindow, content: @Composable (Long) -> Unit) {
        original.items(
            window.indexes.size,
            { HistoryIndexRowKey(window.generation, window.revision, window.indexes[it]) },
        ) {
            content(window.indexes[it])
        }
    }
}
