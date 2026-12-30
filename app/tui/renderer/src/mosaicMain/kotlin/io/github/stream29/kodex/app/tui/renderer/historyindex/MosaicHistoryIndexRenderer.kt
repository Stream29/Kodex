package io.github.stream29.kodex.app.tui.renderer.historyindex

import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexDetailPresentation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexInteraction
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexListScope
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexMenuAction
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexMenuOpening
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexParentAnchor
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexPrependEffect
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexRenderer
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexRowInteraction
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexRowKey
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexRowPresentation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexSide
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexTarget
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexViewport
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
    private val onHoverChanged: (HistoryIndexInteractionRequest, Boolean) -> Unit = { _, _ -> },
    private val onOpenMenu: (HistoryIndexMenuRequest) -> Unit = {},
    private val popupScope: BoxScope? = null,
) : HistoryIndexRenderer {
    override val canShowHover: Boolean get() = columns > 0 && rows > 0

    @Composable override fun List(
        viewModel: HistoryIndexViewModel, window: HistoryIndexWindow, parentRowCount: Int,
        loadFailure: HistoryIndexLoadFailure?, content: (HistoryIndexListScope) -> Unit,
    ) {
        val list = remember(viewModel) { LazyListState() }
        val followsLatest = remember(viewModel) { mutableStateOf(true) }
        val olderFailureMessage = loadFailure?.takeIf { it.isOlderPage }?.message
        HistoryIndexPrependEffect(
            viewModel = viewModel,
            window = window,
            parentRowCount = parentRowCount,
            olderFailureMessage = olderFailureMessage,
            followsLatest = { followsLatest.value },
            readViewport = {
                val visible = list.layoutInfo.visibleItemsInfo
                val firstVisible = visible.firstOrNull()
                if (firstVisible == null) {
                    null
                } else {
                    HistoryIndexViewport(
                        currentFirstIndex = list.firstVisibleItemIndex,
                        currentFirstOffset = list.firstVisibleItemScrollOffset,
                        layoutFirstIndex = firstVisible.index,
                        layoutFirstOffset = firstVisible.offset,
                        firstIsOlderFailure = firstVisible.key == OlderPageFailureKey,
                        visibleRowKeys = visible.asSequence().map { it.key as? HistoryIndexRowKey },
                    )
                }
            },
            scrollToItem = list::scrollToItem,
        )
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
        if (columns > 0 && rows > 0) {
            LaunchedEffect(viewModel, list, window.indexes.firstOrNull()) {
                snapshotFlow {
                    val layout = list.layoutInfo
                    if (layout.viewportSize <= 0) return@snapshotFlow null
                    val firstVisible = layout.visibleItemsInfo.firstOrNull() ?: return@snapshotFlow null
                    if (firstVisible.index != list.firstVisibleItemIndex ||
                        firstVisible.offset != -list.firstVisibleItemScrollOffset
                    ) {
                        return@snapshotFlow null
                    }
                    layout.visibleItemsInfo.firstNotNullOfOrNull { it.key as? HistoryIndexRowKey }
                }.collect { key ->
                    if (key != null && viewModel.isActive) {
                        val liveWindow = viewModel.display.value.window
                        if (key.generation == liveWindow.generation && key.revision == liveWindow.revision) {
                            viewModel.onRowVisible(key.generation, key.index)
                        }
                    }
                }
            }
        }
        DisposableEffect(
            viewModel, window.generation, window.revision, window.indexes.lastOrNull(),
            window.indexes.size, parentRowCount, loadFailure?.isOlderPage, loadFailure?.message,
            followsLatest.value,
        ) {
            if (followsLatest.value) list.requestScrollToEnd()
            onDispose {}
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
        val hover = rememberUpdatedState(onHoverChanged)
        val menu = rememberUpdatedState(onOpenMenu)
        return remember(target, side, anchor) {
            MosaicHistoryIndexRowInteraction(HistoryIndexInteractionRequest(side, target, anchor), hover, menu)
        }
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
        popupMount: @Composable () -> Unit,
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
                popupMount = popupMount,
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
