package io.github.stream29.kodex.app.tui.renderer.historyindex

import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexDetailPresentation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexInteraction
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexListScope
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexMenuAction
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexMenuOpening
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexParentAnchor
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexRenderer
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexRowInteraction
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexRowKey
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexRowPresentation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexSide
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexTarget
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.checkOut

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexLoadFailure
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexViewModel
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexWindow
import io.github.stream29.kodex.cli.app.SessionSidebarSide
import io.github.stream29.kodex.cli.app.SidebarHoverPopupSurface
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*
import io.github.stream29.kodex.app.tui.components.history.WrappedHistoryText

internal open class MosaicHistoryIndexOrigin(
    val request: HistoryIndexInteractionRequest, val clickPosition: IntOffset? = null,
) : HistoryIndexInteraction {
    override val target: HistoryIndexTarget get() = request.sharedTarget
    override val isPlaced: Boolean get() = request.anchor.isPlaced
}

private class MosaicHistoryIndexRowInteraction(
    request: HistoryIndexInteractionRequest,
    private val hover: State<(HistoryIndexInteractionRequest, Boolean) -> Unit>,
    private val menu: State<(HistoryIndexMenuRequest) -> Unit>,
) : MosaicHistoryIndexOrigin(request), HistoryIndexRowInteraction {
    var openingPosition: IntOffset? = null
    override fun emitHover(hovered: Boolean) { hover.value(request, hovered) }
    override fun emitMenu() { menu.value(HistoryIndexMenuRequest(request, openingPosition)) }
}

internal class MosaicHistoryIndexRenderer(
    private val columns: Int, private val rows: Int,
    private val listState: LazyListState? = null,
    private val onHoverChanged: (HistoryIndexInteractionRequest, Boolean) -> Unit = { _, _ -> },
    private val onOpenMenu: (HistoryIndexMenuRequest) -> Unit = {},
    private val popupScope: BoxScope? = null,
) : HistoryIndexRenderer {
    override val canShowHover: Boolean get() = columns > 0 && rows > 0

    @Composable override fun List(
        viewModel: HistoryIndexViewModel, window: HistoryIndexWindow, parentRowCount: Int,
        loadFailure: HistoryIndexLoadFailure?, content: (HistoryIndexListScope) -> Unit,
    ) {
        val list = checkNotNull(listState)
        val followsLatest = remember(viewModel) { mutableStateOf(true) }
        val prependTracker = remember(viewModel) { MosaicIndexPrependTracker() }
        val olderFailureMessage = loadFailure?.takeIf { it.isOlderPage }?.message
        SideEffect {
            val previousFirstIndex = prependTracker.firstIndex
            val previousOlderFailure = prependTracker.olderFailureMessage
            if (!followsLatest.value &&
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
                                list.scrollToItem(prefix + newPos, targetOffset)
                            } else if (firstIsOlderFailure) {
                                when {
                                    olderFailureRemovedOrMoved -> list.scrollToItem(prefix + previousFirstPos, 0)
                                    olderFailureMessageChangedWithOffset ->
                                        list.scrollToItem(if (parentRowCount > 0) 1 else 0, 0)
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
        val interaction = remember(viewModel, list) {
            MutableScrollInteractionSource { input ->
                if (input.orientation == ScrollOrientation.Vertical &&
                    (input.source == ScrollInputSource.Pointer || input.source == ScrollInputSource.Keyboard)
                ) {
                    if (input.consumedDelta < 0) followsLatest.value = false
                    else if (!list.canScrollForward) followsLatest.value = true
                }
            }
        }
        LaunchedEffect(viewModel, list) {
            snapshotFlow { list.canScrollForward }.collect { forward -> if (!forward) followsLatest.value = true }
        }
        LaunchedEffect(
            viewModel, window.generation, window.revision, window.indexes.lastOrNull(),
            window.indexes.size, parentRowCount, loadFailure?.isOlderPage, loadFailure?.message,
            followsLatest.value,
        ) {
            if (followsLatest.value) list.requestScrollToEnd()
        }
        LazyColumn(
            Modifier.width(columns.coerceAtLeast(0)).height(rows.coerceAtLeast(0)), state = list, interactionSource = interaction,
        ) { content(MosaicHistoryIndexListScope(this, olderFailureMessage != null)) }
    }
    @Composable override fun ParentAction(anchor: HistoryIndexParentAnchor, onReturn: () -> Unit) {
        TuiPressable(onClick = onReturn, modifier = Modifier.fillMaxWidth()) { focused, hovered, pressed ->
            EllipsizedText(
                anchor.label, modifier = Modifier.fillMaxWidth(),
                color = TuiTheme.colorScheme.onSurface,
                textStyle = tuiInteractionTextStyle(selected = focused, hovered = hovered, pressed = pressed),
            )
        }
    }

    @Composable override fun Failure(message: String, onRetry: () -> Unit) {
        Column(Modifier.fillMaxWidth().background(TuiTheme.colorScheme.surfaceContainer)) {
            WrappedHistoryText(message.terminalDiagnosticText(), color = TuiTheme.colorScheme.error)
            TuiButton("Retry", onClick = onRetry)
        }
    }

    @Composable override fun rememberInteraction(target: HistoryIndexTarget, side: HistoryIndexSide): HistoryIndexRowInteraction {
        val anchor = rememberTuiPopupAnchor()
        val request = remember(target, side, anchor) {
            HistoryIndexInteractionRequest(
                side, target.viewModel, target.generation, target.index, anchor, target.revision, target.partIndex,
            )
        }
        val hover = rememberUpdatedState(onHoverChanged)
        val menu = rememberUpdatedState(onOpenMenu)
        return remember(request) { MosaicHistoryIndexRowInteraction(request, hover, menu) }
    }
    @Composable override fun Row(
        interaction: HistoryIndexRowInteraction, presentation: HistoryIndexRowPresentation,
        onHoverChanged: (Boolean) -> Unit, onOpenMenu: () -> Unit, onEnterChild: (() -> Unit)?,
    ) {
        val origin = interaction as MosaicHistoryIndexRowInteraction
        val request = origin.request
        // The pressable and full row share a top-left; context menus use only that point.
        Row(Modifier.fillMaxWidth().tuiPopupAnchor(request.anchor).background(TuiTheme.colorScheme.surfaceContainer)) {
            TuiPressable(
                onClick = { request.sharedTarget.checkOut() },
                onSecondaryClick = { position -> origin.openingPosition = position; onOpenMenu() },
                modifier = Modifier.weight(1f)
                    .onPointerHover(
                        onPointerEnter = { onHoverChanged(true) }, onPointerExit = { onHoverChanged(false) },
                    ),
            ) { focused, hovered, pressed -> MosaicHistoryIndexRowText(presentation, hovered, pressed, focused = focused) }
            if (onEnterChild != null) TuiButton("Enter", onClick = onEnterChild)
        }
    }
    @Composable override fun Hover(
        interaction: HistoryIndexInteraction, presentation: HistoryIndexDetailPresentation, timestamp: String?,
        onHoverChanged: (Boolean) -> Unit,
    ) {
        val request = (interaction as MosaicHistoryIndexOrigin).request
        val sidebarSide = if (request.side == HistoryIndexSide.Left) SessionSidebarSide.Left else SessionSidebarSide.Right
        with(checkNotNull(popupScope)) {
            SidebarHoverPopupSurface(
                anchor = request.anchor,
                side = sidebarSide,
                title = presentation.title,
                content = presentation.content,
                contentColumns = columns,
                contentRows = rows,
                metadata = buildList {
                    add("Index: ${interaction.target.index}")
                    if (timestamp != null) add("Timestamp: $timestamp")
                },
                requestUserInputRows = presentation.questionRows,
                titleColor = TuiTheme.colorScheme.onSurface,
                onHoverChanged = onHoverChanged,
            )
        }
    }
    @Composable override fun Menu(
        opening: HistoryIndexMenuOpening, timestamp: String?, actions: List<HistoryIndexMenuAction>, onDismiss: () -> Unit,
    ) {
        val origin = opening.interaction as MosaicHistoryIndexOrigin
        val menuState = remember(opening) { TuiPopupMenuState() }
        with(checkNotNull(popupScope)) {
            HistoryIndexContextMenuPopup(
                origin.request.anchor, origin.clickPosition, origin.target.index, timestamp, actions, onDismiss, menuState,
            )
        }
    }
}

private const val OlderPageFailureKey = "history-index-failure-older"
private const val LatestFailureKey = "history-index-failure-latest"

private class MosaicIndexPrependTracker {
    var generation: Long = Long.MIN_VALUE
    var revision: Long = Long.MIN_VALUE
    var firstIndex: Long? = null
    var olderFailureMessage: String? = null
}

private class MosaicHistoryIndexListScope(
    private val original: LazyListScope,
    private val isOlderPageFailure: Boolean,
) : HistoryIndexListScope {
    override fun ParentRow(anchor: HistoryIndexParentAnchor, content: @Composable () -> Unit) {
        original.item(key = anchor, content = content)
    }

    override fun FailureRow(content: @Composable () -> Unit) {
        original.item(key = if (isOlderPageFailure) OlderPageFailureKey else LatestFailureKey, content = content)
    }

    override fun Rows(window: HistoryIndexWindow, content: @Composable (Long) -> Unit) {
        original.items(
            window.indexes,
            key = { HistoryIndexRowKey(window.generation, window.revision, it) },
        ) { index -> content(index) }
    }
}
