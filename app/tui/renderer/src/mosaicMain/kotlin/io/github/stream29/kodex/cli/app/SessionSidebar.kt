@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.tui.renderer.historyindex.HistoryIndexSidebarBody
import io.github.stream29.kodex.app.tui.renderer.historyindex.HistoryIndexInteractionRequest
import io.github.stream29.kodex.app.tui.renderer.historyindex.HistoryIndexMenuRequest
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexSide
import io.github.stream29.kodex.app.tui.components.SettingsDialogHomeBackground

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.LayoutCoordinates
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.drawBehind
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.heightIn
import com.jakewharton.mosaic.layout.onPlaced
import com.jakewharton.mosaic.layout.onPointerEvent
import com.jakewharton.mosaic.layout.onPointerHover
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.layout.widthIn
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.UnderlineStyle
import com.jakewharton.mosaic.ui.unit.IntOffset
import com.jakewharton.mosaic.ui.unit.IntSize
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTerminal
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.HistoryIndexViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputState
import io.github.stream29.kodex.app.tui.components.EllipsizedText
import io.github.stream29.kodex.app.tui.components.LazyColumn
import io.github.stream29.kodex.app.tui.components.LazyListState
import io.github.stream29.kodex.app.tui.components.TuiButton
import io.github.stream29.kodex.app.tui.components.TuiContextMenu
import io.github.stream29.kodex.app.tui.components.TuiDropdownMenu
import io.github.stream29.kodex.app.tui.components.TuiDropdownState
import io.github.stream29.kodex.app.tui.components.TuiDropdownTrigger
import io.github.stream29.kodex.app.tui.components.TuiInteractionStyle
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchorBounds
import io.github.stream29.kodex.app.tui.components.TuiPopupMenuItem
import io.github.stream29.kodex.app.tui.components.TuiPopupPositionProvider
import io.github.stream29.kodex.app.tui.components.TuiPressable
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.TuiPopup
import io.github.stream29.kodex.app.tui.components.items
import io.github.stream29.kodex.app.tui.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.tuiInteractionTextStyle
import io.github.stream29.kodex.app.tui.components.tuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.wrapToTerminalWidth
import io.github.stream29.kodex.app.tui.renderer.history.RequestUserInputHistoryRow
import io.github.stream29.kodex.frontend.component.history.view.RequestUserInputHistoryRowModel
import io.github.stream29.kodex.app.tui.renderer.history.formatHistoryFormRowForTerminal
import io.github.stream29.kodex.cli.settings.MinimumSidebarWidthColumns
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.utils.terminaltext.takeFirstFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlinx.coroutines.flow.StateFlow

@Stable
public actual class SessionSidebarResizeHandle public actual constructor() {
    private var cancellation: (() -> Unit)? = null

    public actual fun cancel(): Boolean {
        val active = cancellation ?: return false
        cancellation = null
        active()
        return true
    }

    internal fun begin(gesture: () -> Unit) {
        cancel()
        cancellation = gesture
    }

    internal fun finish(gesture: () -> Unit) {
        if (cancellation === gesture) cancellation = null
    }

    internal fun cancel(gesture: () -> Unit) {
        if (cancellation === gesture) cancel()
    }
}

@Composable
public actual fun SessionSidebar(
    side: SessionSidebarSide,
    content: ToolWindowId?,
    selectedAgent: AgentViewModel?,
    columns: Int,
    rows: Int,
    onHoverChanged: ((Boolean) -> Unit)?,
    onToggleExpanded: () -> Unit,
    onOpenShellSessionMenu: (ShellSessionMenuRequest) -> Unit,
    onOpenShellSessionOutput: (ShellSessionMenuRequest) -> Unit,
    onShellSessionHoverChanged: (ShellSessionInteractionRequest, Boolean) -> Unit,
    onHistoryIndexHoverChanged: (HistoryIndexInteractionRequest, Boolean) -> Unit,
    onOpenHistoryIndexMenu: (HistoryIndexMenuRequest) -> Unit,
    resizable: Boolean,
    onResizeStart: (Int) -> Unit,
    onResize: (Int) -> Unit,
    onResizeEnd: (Int) -> Unit,
    bodyOverride: (@Composable (Int, Int) -> Unit)?,
    resizeHandle: SessionSidebarResizeHandle?,
    canResizeNow: () -> Boolean,
    onResizeCancel: () -> Unit,
    applicationFrame: ApplicationFrame?,
    contextInspectionRenderer: ContextInspectionRenderer?,
    overlays: ApplicationOverlayState?,
) {
    val hoverModifier = if (onHoverChanged == null) Modifier else Modifier.onPointerHover(
        onPointerEnter = { onHoverChanged(true) },
        onPointerExit = { onHoverChanged(false) },
    )
    SessionSidebarFrame(
        side, columns, rows, hoverModifier, resizable, onResizeStart, onResize, onResizeEnd,
        resizeHandle, canResizeNow, onResizeCancel,
    ) { contentColumns ->
        if (bodyOverride != null) {
            bodyOverride(contentColumns, rows)
            return@SessionSidebarFrame
        }
        val sidebarRenderer = MosaicSessionSidebarRenderer(
            contentColumns, rows,
            onOpenShellSessionMenu = onOpenShellSessionMenu,
            onOpenShellSessionOutput = onOpenShellSessionOutput,
            onShellSessionHoverChanged = onShellSessionHoverChanged,
            onHistoryIndexHoverChanged = onHistoryIndexHoverChanged,
            onOpenHistoryIndexMenu = onOpenHistoryIndexMenu,
            contextInspectionRenderer = contextInspectionRenderer,
        )
        if (applicationFrame != null) {
            SessionSidebarContent(
                frame = applicationFrame,
                side = side,
                content = content,
                renderer = sidebarRenderer,
                onToggleExpanded = onToggleExpanded,
                contextInspectionRenderer = contextInspectionRenderer,
                overlays = overlays,
            )
        } else {
            SessionSidebarContent(
                side = side,
                content = content,
                selectedAgent = selectedAgent,
                renderer = sidebarRenderer,
                onToggleExpanded = onToggleExpanded,
                contextInspectionRenderer = contextInspectionRenderer,
                overlays = overlays,
            )
        }
    }
}

@Composable
public actual fun SessionSidebarFrame(
    side: SessionSidebarSide,
    columns: Int,
    rows: Int,
    modifier: Modifier,
    resizable: Boolean,
    onResizeStart: (Int) -> Unit,
    onResize: (Int) -> Unit,
    onResizeEnd: (Int) -> Unit,
    resizeHandle: SessionSidebarResizeHandle?,
    canResizeNow: () -> Boolean,
    onResizeCancel: () -> Unit,
    content: @Composable (Int) -> Unit,
) {
    val contentColumns = (columns - SessionSidebarSplitterColumns).coerceAtLeast(0)
    Row(
        modifier = modifier
            .width(columns)
            .height(rows)
            .background(SettingsDialogNavigationBackground),
    ) {
        if (side == SessionSidebarSide.Right) {
            SessionSidebarSplitter(
                side = side,
                sidebarColumns = columns,
                rows = rows,
                enabled = resizable,
                onResizeStart = onResizeStart,
                onResize = onResize,
                onResizeEnd = onResizeEnd,
                resizeHandle = resizeHandle,
                canResizeNow = canResizeNow,
                onResizeCancel = onResizeCancel,
            )
        }
        if (contentColumns > 0) content(contentColumns)
        if (side == SessionSidebarSide.Left) {
            SessionSidebarSplitter(
                side = side,
                sidebarColumns = columns,
                rows = rows,
                enabled = resizable,
                onResizeStart = onResizeStart,
                onResize = onResize,
                onResizeEnd = onResizeEnd,
                resizeHandle = resizeHandle,
                canResizeNow = canResizeNow,
                onResizeCancel = onResizeCancel,
            )
        }
    }
}

@Composable
private fun SessionSidebarSplitter(
    side: SessionSidebarSide,
    sidebarColumns: Int,
    rows: Int,
    enabled: Boolean,
    onResizeStart: (Int) -> Unit,
    onResize: (Int) -> Unit,
    onResizeEnd: (Int) -> Unit,
    resizeHandle: SessionSidebarResizeHandle?,
    canResizeNow: () -> Boolean,
    onResizeCancel: () -> Unit,
) {
    val handle = resizeHandle ?: remember { SessionSidebarResizeHandle() }
    val interaction = remember(side, handle) { SessionSidebarSplitterInteraction() }
    val notifyCancel = rememberUpdatedState(onResizeCancel)
    val cancelGesture: () -> Unit = remember(interaction) {
        {
            interaction.dragStart = null
            notifyCancel.value()
        }
    }
    if (enabled) {
        DisposableEffect(interaction) {
            onDispose { handle.cancel(cancelGesture) }
        }
    }
    val stateBackground = when {
        interaction.dragStart != null -> TuiTheme.colorScheme.surfaceContainerActive
        enabled && interaction.hovered -> TuiTheme.colorScheme.surfaceContainerHover
        else -> null
    }
    Column(
        modifier = Modifier
            .width(SessionSidebarSplitterColumns)
            .height(rows)
            .onPlaced { coordinates -> interaction.coordinates = coordinates }
            .onPointerHover(
                onPointerEnter = { interaction.hovered = enabled },
                onPointerExit = { interaction.hovered = false },
            )
            .onPointerEvent { event ->
                if (!enabled || !canResizeNow()) {
                    handle.cancel(cancelGesture)
                    return@onPointerEvent false
                }
                when (event.type) {
                    MouseEvent.Type.Press -> {
                        if (event.button != MouseEvent.Button.Left || event.shift) {
                            return@onPointerEvent false
                        }
                        val pointerColumn = interaction.pointerColumn(event.position.x)
                            ?: return@onPointerEvent false
                        handle.begin(cancelGesture)
                        interaction.dragStart = SessionSidebarDragStart(
                            pointerColumn = pointerColumn,
                            sidebarColumns = sidebarColumns,
                        )
                        onResizeStart(sidebarColumns)
                        true
                    }

                    MouseEvent.Type.Drag -> {
                        val requested = interaction.requestedWidth(side, event.position.x)
                            ?: return@onPointerEvent false
                        onResize(requested)
                        true
                    }

                    MouseEvent.Type.Release -> {
                        val requested = interaction.requestedWidth(side, event.position.x)
                            ?: return@onPointerEvent false
                        onResize(requested)
                        if (interaction.dragStart == null) return@onPointerEvent true
                        interaction.dragStart = null
                        handle.finish(cancelGesture)
                        onResizeEnd(requested)
                        true
                    }

                    MouseEvent.Type.Motion -> false
                }
            },
    ) {
        if (stateBackground != null) {
            Box(
                modifier = Modifier
                    .width(SessionSidebarSplitterColumns)
                    .height(rows)
                    .background(stateBackground),
            )
        } else {
            if (rows > 0) {
                Box(
                    modifier = Modifier
                        .width(SessionSidebarSplitterColumns)
                        .height(1)
                        .background(SettingsDialogHeaderBackground),
                )
            }
            if (rows > 1) {
                Box(
                    modifier = Modifier
                        .width(SessionSidebarSplitterColumns)
                        .height(rows - 1)
                        .background(SettingsDialogNavigationBackground),
                )
            }
        }
    }
}

@Stable
private class SessionSidebarSplitterInteraction {
    var hovered: Boolean by mutableStateOf(false)
    var dragStart: SessionSidebarDragStart? by mutableStateOf(null)
    var coordinates: LayoutCoordinates? = null

    fun pointerColumn(localColumn: Int): Int? {
        val current = coordinates?.takeIf(LayoutCoordinates::isAttached) ?: return null
        return current.position.x + localColumn
    }

    fun requestedWidth(side: SessionSidebarSide, localColumn: Int): Int? {
        val start = dragStart ?: return null
        val currentPointerColumn = pointerColumn(localColumn) ?: return null
        val delta = currentPointerColumn.toLong() - start.pointerColumn
        return (
            start.sidebarColumns.toLong() +
                side.resizeDirection.toLong() * delta
            )
            .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
            .toInt()
    }
}

private data class SessionSidebarDragStart(
    val pointerColumn: Int,
    val sidebarColumns: Int,
)

@Composable
internal fun SessionSidebarHeader(
    label: String,
    columns: Int,
    onToggleExpanded: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().height(1).background(SettingsDialogHeaderBackground)) {
        EllipsizedText(label, Modifier.weight(1f), color = SettingsDialogForeground)
        if (columns >= SessionSidebarCollapsedButtonColumns) {
            TuiButton(label = "—", color = SettingsDialogForeground, onClick = onToggleExpanded)
        }
    }
}

public actual fun mosaicShellHover(request: ShellSessionInteractionRequest): SidebarShellInteraction =
    MosaicSidebarShellOrigin(request.session, request.anchor, request.side)

public actual fun mosaicShellMenu(request: ShellSessionMenuRequest): SidebarShellMenuOpening =
    SidebarShellMenuOpening(MosaicSidebarShellOrigin(request.session, request.anchor, clickPosition = request.clickPosition))

public actual fun mosaicShellOutputPlacement(opening: SidebarShellMenuOpening): SidebarShellOutputPlacement? =
    if (opening.interaction.isPlaced) MosaicTerminalOutputPlacement else null

@Composable
public actual fun BoxScope.rememberMosaicSidebarOverlayRenderer(columns: Int, rows: Int): SidebarShellRenderer =
    remember(this, columns, rows) { MosaicSessionSidebarRenderer(columns, rows, popupScope = this) }

@Composable
internal fun BoxScope.SidebarHoverPopupSurface(
    anchor: TuiPopupAnchor,
    side: SessionSidebarSide,
    title: String,
    content: String,
    contentColumns: Int,
    contentRows: Int,
    metadata: List<String>,
    requestUserInputRows: List<RequestUserInputHistoryRowModel>? = null,
    titleColor: Color = SettingsDialogForeground,
    onHoverChanged: (Boolean) -> Unit,
    popupMount: @Composable () -> Unit = {},
) {
    if (contentColumns <= 0 || contentRows <= 0) return
    val popupWidth = maxOf(
        title.terminalCellWidth(),
        metadata.maxOfOrNull(String::terminalCellWidth) ?: 0,
        requestUserInputRows
            ?.flatMap { row -> formatHistoryFormRowForTerminal(row).lineSequence().toList() }
            ?.maxOfOrNull(String::terminalCellWidth)
            ?: content.lineSequence().maxOfOrNull(String::terminalCellWidth)
            ?: 0,
    ).coerceIn(1, contentColumns)
    val titleLines = title.wrapToTerminalWidth(popupWidth)
    val extraTitleLines = titleLines.drop(1)
    val lines = if (requestUserInputRows == null && content.isNotEmpty()) {
        content.wrapToTerminalWidth(popupWidth)
    } else {
        emptyList()
    }
    val metadataLines = metadata.flatMap { it.wrapToTerminalWidth(popupWidth) }
    val bodyHeight = requestUserInputRows?.sumOf { row ->
        formatHistoryFormRowForTerminal(row).wrapToTerminalWidth(popupWidth).size.coerceAtLeast(1)
    } ?: lines.size
    val popupHeight = (bodyHeight + metadataLines.size + titleLines.size).coerceIn(1, contentRows)
    val listState = remember(anchor, content, requestUserInputRows) { LazyListState() }
    TuiPopup(
        anchor = anchor,
        onDismissRequest = null,
        positionProvider = remember(side, contentColumns, contentRows) {
            SidebarHoverPopupPositionProvider(side, contentColumns, contentRows)
        },
        modifier = Modifier
            .widthIn(max = popupWidth)
            .heightIn(max = popupHeight)
            .drawBehind {
                drawRect(char = ' ', textStyle = TextStyle.Empty)
            }
            .background(SettingsDialogHomeBackground)
            .onPointerHover(
                onPointerEnter = { onHoverChanged(true) },
                onPointerExit = { onHoverChanged(false) },
            ),
    ) {
        popupMount()
        Column(
            modifier = Modifier
                .width(popupWidth)
                .height(popupHeight)
                .background(SettingsDialogHomeBackground),
        ) {
            Text(
                value = titleLines.first(),
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SettingsDialogHeaderBackground),
                color = titleColor,
            )
            if (popupHeight > 1) {
                LazyColumn(
                    modifier = Modifier
                        .width(popupWidth)
                        .height(popupHeight - 1)
                        .background(SettingsDialogHomeBackground),
                    state = listState,
                ) {
                    items(extraTitleLines) { line ->
                        Text(
                            value = line,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(SettingsDialogHeaderBackground),
                            color = titleColor,
                        )
                    }
                    items(metadataLines) { line ->
                        Text(line, Modifier.fillMaxWidth(), color = SettingsDialogForeground, textStyle = TextStyle.Dim)
                    }
                    if (requestUserInputRows == null) {
                        items(lines) { line ->
                            Text(
                                value = line,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(SettingsDialogHomeBackground),
                                color = SettingsDialogForeground,
                            )
                        }
                    } else {
                        items(requestUserInputRows) { row ->
                            RequestUserInputHistoryRow(row)
                        }
                    }
                }
            }
        }
    }
}

@Stable
public actual class ShellSessionInteractionRequest actual constructor(
    public actual val side: SessionSidebarSide,
    public actual val session: AgentTerminal,
    public actual val anchor: TuiPopupAnchor,
)

internal class SidebarHoverPopupPositionProvider(
    private val side: SessionSidebarSide,
    private val contentColumns: Int,
    private val contentRows: Int,
) : TuiPopupPositionProvider {
    override fun calculateMaximumSize(
        anchorBounds: TuiPopupAnchorBounds,
        surfaceSize: IntSize,
    ): IntSize = IntSize(
        width = contentColumns.coerceIn(0, surfaceSize.width),
        height = contentRows.coerceIn(0, surfaceSize.height),
    )

    override fun calculatePosition(
        anchorBounds: TuiPopupAnchorBounds,
        surfaceSize: IntSize,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = (surfaceSize.width - popupContentSize.width).coerceAtLeast(0)
        val maxY = (surfaceSize.height - popupContentSize.height).coerceAtLeast(0)
        val after = anchorBounds.position.x + anchorBounds.size.width + SessionSidebarSplitterColumns
        val before = anchorBounds.position.x - popupContentSize.width - SessionSidebarSplitterColumns
        val requestedX = when (side) {
            SessionSidebarSide.Left -> if (after <= maxX) after else before
            SessionSidebarSide.Right -> if (before >= 0) before else after
        }
        return IntOffset(
            x = requestedX.coerceIn(0, maxX),
            y = anchorBounds.position.y.coerceIn(SidebarHoverPopupTopRow.coerceAtMost(maxY), maxY),
        )
    }
}

internal fun shellSessionSidebarSummary(
    command: String,
    columns: Int,
): String {
    if (columns <= 0) return ""
    val prefix = "● "
    val prefixWidth = prefix.terminalCellWidth()
    if (columns <= prefixWidth) return prefix.takeFirstFittingTerminalWidth(columns)

    val contentWidth = columns - prefixWidth
    val content = StringBuilder()
    var remainingWidth = contentWidth
    var truncated = false
    val lines = command.lineSequence().iterator()
    var firstLine = true
    while (lines.hasNext()) {
        val line = lines.next()
        if (!firstLine) {
            if (remainingWidth == 0) {
                truncated = true
                break
            }
            content.append(' ')
            remainingWidth -= 1
        }
        firstLine = false

        val fitting = line.takeFirstFittingTerminalWidth(remainingWidth)
        content.append(fitting)
        remainingWidth -= fitting.terminalCellWidth()
        if (fitting.length < line.length) {
            truncated = true
            break
        }
        if (remainingWidth == 0 && lines.hasNext()) {
            truncated = true
            break
        }
    }

    if (!truncated) return prefix + content
    val ellipsis = "..."
    val visibleContent = if (contentWidth <= ellipsis.terminalCellWidth()) {
        content.toString().takeFirstFittingTerminalWidth(contentWidth)
    } else {
        content.toString().takeFirstFittingTerminalWidth(
            contentWidth - ellipsis.terminalCellWidth(),
        ) + ellipsis
    }
    return prefix + visibleContent
}

public actual fun clampSessionSidebarResize(
    columns: Int,
    oppositeColumns: Int,
    requestedColumns: Int,
): Int? {
    val maximum = (
        columns.toLong() -
            oppositeColumns.coerceAtLeast(0) -
            SessionSidebarMinimumContentColumns
        ).coerceAtMost(Int.MAX_VALUE.toLong())
    if (maximum < MinimumSidebarWidthColumns) return null
    return requestedColumns.coerceIn(
        MinimumSidebarWidthColumns,
        maximum.toInt(),
    )
}

public actual fun resolveSessionSidebarColumns(
    columns: Int,
    leftColumns: Int,
    rightColumns: Int,
): SessionSidebarColumns {
    val total = columns.coerceAtLeast(SessionSidebarMinimumContentColumns)
    val capacity = total - SessionSidebarMinimumContentColumns
    val requestedLeft = leftColumns.coerceAtLeast(0)
    val requestedRight = rightColumns.coerceAtLeast(0)
    val requestedTotal = requestedLeft.toLong() + requestedRight
    val resolvedLeft: Int
    val resolvedRight: Int
    if (requestedTotal <= capacity) {
        resolvedLeft = requestedLeft
        resolvedRight = requestedRight
    } else if (requestedTotal == 0L) {
        resolvedLeft = 0
        resolvedRight = 0
    } else {
        resolvedLeft = (
            capacity.toLong() *
                requestedLeft /
                requestedTotal
            ).toInt()
        resolvedRight = capacity - resolvedLeft
    }
    return SessionSidebarColumns(
        left = resolvedLeft,
        content = total - resolvedLeft - resolvedRight,
        right = resolvedRight,
    )
}

internal const val SessionSidebarMinimumContentColumns: Int = 1
internal const val SidebarHoverPopupTopRow: Int = 1

private val SessionSidebarSide.resizeDirection: Int get() = if (this == SessionSidebarSide.Left) 1 else -1

private open class MosaicSidebarShellOrigin(
    override val session: AgentTerminal, val anchor: TuiPopupAnchor,
    val side: SessionSidebarSide? = null, val clickPosition: IntOffset? = null,
) : SidebarShellInteraction {
    override val isPlaced: Boolean get() = anchor.isPlaced
}

private class MosaicSidebarShellRowInteraction(
    val request: ShellSessionInteractionRequest,
    private val hover: State<(ShellSessionInteractionRequest, Boolean) -> Unit>,
    private val openOutput: State<(ShellSessionMenuRequest) -> Unit>,
    private val menu: State<(ShellSessionMenuRequest) -> Unit>,
) : MosaicSidebarShellOrigin(request.session, request.anchor, request.side), SidebarShellRowInteraction {
    var openingPosition: IntOffset? = null
    override fun emitHover(hovered: Boolean) { hover.value(request, hovered) }
    override fun emitOpenOutput() { openOutput.value(ShellSessionMenuRequest(session, anchor, openingPosition)) }
    override fun emitMenu() { menu.value(ShellSessionMenuRequest(session, anchor, openingPosition)) }
}

private class MosaicSessionSidebarRenderer(
    private val columns: Int, private val rows: Int,
    private val onOpenShellSessionMenu: (ShellSessionMenuRequest) -> Unit = {},
    private val onOpenShellSessionOutput: (ShellSessionMenuRequest) -> Unit = {},
    private val onShellSessionHoverChanged: (ShellSessionInteractionRequest, Boolean) -> Unit = { _, _ -> },
    private val onHistoryIndexHoverChanged: (HistoryIndexInteractionRequest, Boolean) -> Unit = { _, _ -> },
    private val onOpenHistoryIndexMenu: (HistoryIndexMenuRequest) -> Unit = {},
    private val popupScope: BoxScope? = null,
    override val contextInspectionRenderer: ContextInspectionRenderer? = null,
) : SessionSidebarRenderer {
    override val canShowHover: Boolean get() = columns > 0 && rows > 0
    @Composable override fun Frame(side: SessionSidebarSide, header: @Composable () -> Unit, body: @Composable () -> Unit) {
        Column(Modifier.width(columns).height(rows)) {
            header()
            if (rows > 1) Box(Modifier.width(columns).height(rows - 1)) {
                body()
            }
        }
    }
    @Composable override fun Header(side: SessionSidebarSide, label: String, onToggleExpanded: () -> Unit) {
        SessionSidebarHeader(label, columns, onToggleExpanded)
    }
    @Composable override fun NoAgent() {
        EllipsizedText("No Agent selected", color = TuiTheme.colorScheme.onSurfaceVariant)
    }
    @Composable override fun Shells(entries: List<SidebarTerminalEntry>, row: @Composable (SidebarTerminalEntry.Row) -> Unit) {
        LazyColumn(Modifier.width(columns).height((rows - 1).coerceAtLeast(0))) {
            items(entries, key = SidebarTerminalEntry::key) { entry ->
                when (entry) {
                    is SidebarTerminalEntry.Section -> EllipsizedText(
                        entry.title, color = TuiTheme.colorScheme.onSurfaceVariant, textStyle = TextStyle.Bold,
                    )
                    is SidebarTerminalEntry.Row -> row(entry)
                }
            }
        }
    }
    @Composable override fun ShellStatus(message: String, failed: Boolean, onRetry: (() -> Unit)?) {
        val lines = remember(message, columns) { message.wrapToTerminalWidth(columns.coerceAtLeast(1)) }
        val color = if (failed) TuiTheme.colorScheme.error else TuiTheme.colorScheme.onSurfaceVariant
        LazyColumn(Modifier.width(columns).height((rows - 1).coerceAtLeast(0))) {
            if (onRetry != null) item { TuiButton(label = "Retry", color = color, onClick = onRetry) }
            items(lines) { line -> Text(line, color = color) }
        }
    }
    @Composable override fun Index(viewModel: HistoryIndexViewModel, side: HistoryIndexSide) {
        HistoryIndexSidebarBody(
            viewModel, columns, (rows - 1).coerceAtLeast(0), side, onHistoryIndexHoverChanged, onOpenHistoryIndexMenu,
        )
    }
    @Composable override fun rememberShellInteraction(side: SessionSidebarSide, session: AgentTerminal): SidebarShellRowInteraction {
        val anchor = rememberTuiPopupAnchor()
        val request = remember(side, session.id, anchor) { ShellSessionInteractionRequest(side, session, anchor) }
        val hover = rememberUpdatedState(onShellSessionHoverChanged)
        val openOutput = rememberUpdatedState(onOpenShellSessionOutput)
        val menu = rememberUpdatedState(onOpenShellSessionMenu)
        return remember(request) { MosaicSidebarShellRowInteraction(request, hover, openOutput, menu) }
    }
    @Composable override fun ShellRow(
        interaction: SidebarShellRowInteraction, preview: SidebarTerminalPreview,
        onHoverChanged: (Boolean) -> Unit, onOpenOutput: () -> Unit, onOpenMenu: () -> Unit,
    ) {
        val origin = interaction as MosaicSidebarShellRowInteraction
        val running = preview.lifecycle == TerminalLifecycle.Running
        val title = if (running) preview.title else "[${preview.lifecycle.sidebarStatusLabel()}] ${preview.title}"
        val summary = remember(title, columns) { shellSessionSidebarSummary(title, columns) }
        TuiPressable(
            onClick = { origin.openingPosition = null; onOpenOutput() },
            onSecondaryClick = { position -> origin.openingPosition = position; onOpenMenu() },
            modifier = Modifier.fillMaxWidth().tuiPopupAnchor(origin.anchor)
                .onPointerHover(onPointerEnter = { onHoverChanged(true) }, onPointerExit = { onHoverChanged(false) }),
        ) { isFocused, hovered, pressed ->
            Column(Modifier.fillMaxWidth().background(SettingsDialogNavigationBackground)) {
                EllipsizedText(
                    summary, color = if (running) SettingsDialogForeground else TuiTheme.colorScheme.onSurfaceVariant,
                    textStyle = tuiInteractionTextStyle(
                        hovered = hovered, pressed = pressed, idleTextStyle = if (running) TextStyle.Bold else TextStyle.Dim,
                        focused = isFocused, interactionStyle = TuiInteractionStyle.PreserveColors,
                    ),
                    underlineStyle = if (isFocused) UnderlineStyle.Straight else UnderlineStyle.Unspecified,
                )
                EllipsizedText(
                    "${preview.environmentName} (${preview.id.value})",
                    color = TuiTheme.colorScheme.onSurfaceVariant, textStyle = TextStyle.Dim,
                )
            }
        }
    }
    @Composable override fun ShellHover(
        interaction: SidebarShellInteraction, preview: SidebarTerminalPreview,
        output: StateFlow<TerminalOutputState>, onHoverChanged: (Boolean) -> Unit,
    ) {
        val origin = interaction as MosaicSidebarShellOrigin
        with(checkNotNull(popupScope)) {
            MosaicTerminalHover(
                origin.anchor, checkNotNull(origin.side), columns, rows, preview, output, onHoverChanged,
            )
        }
    }
    @Composable override fun ShellMenu(
        opening: SidebarShellMenuOpening, preview: SidebarTerminalPreview, onDismiss: () -> Unit,
        onKill: (() -> Unit)?, onViewOutput: (() -> Unit)?,
    ) {
        val origin = opening.interaction as MosaicSidebarShellOrigin
        with(checkNotNull(popupScope)) {
            TuiContextMenu(
                expanded = true, anchor = origin.anchor, clickPosition = origin.clickPosition,
                onDismissRequest = onDismiss, backgroundColor = SettingsDialogHomeBackground,
            ) {
                TuiPopupMenuItem(key = "shell-information", onClick = {}, enabled = false) {
                    Text(preview.title, textStyle = TextStyle.Bold)
                }
                preview.metadataLines.forEachIndexed { index, line ->
                    TuiPopupMenuItem(key = "terminal-metadata:$index", onClick = {}, enabled = false) {
                        Text(line)
                    }
                }
                if (onViewOutput != null) {
                    TuiPopupMenuItem(key = "view-shell-output", onClick = onViewOutput, dismissOnClick = false) {
                        Text("View output")
                    }
                }
                TuiPopupMenuItem(key = "copy-exited-event-id", onClick = {
                    // OSC 52 is sent only in response to a direct user copy action.
                    print(terminalClipboardControlSequence(preview.exitedEventId))
                }) { Text("Copy exit event ID") }
                if (onKill != null) {
                    TuiPopupMenuItem(key = "kill-terminal", onClick = onKill, dismissOnClick = false) { Text("Kill script run") }
                }
                TuiPopupMenuItem(key = "terminal-command", onClick = {}, enabled = false) {
                    // Keep actions above the command so even a multiline command cannot push them out of view.
                    Text(preview.command.map { ch ->
                        if (ch.isISOControl()) ' ' else ch
                    }.joinToString(""))
                }
            }
        }
    }

    override fun captureShellOutputPlacement(opening: SidebarShellMenuOpening): SidebarShellOutputPlacement? =
        mosaicShellOutputPlacement(opening)

    @Composable override fun ShellOutput(
        opening: ApplicationOverlayMenu.ShellOutput, output: StateFlow<TerminalOutputState>, onBack: () -> Unit,
    ) {
        with(checkNotNull(popupScope)) {
            val session = opening.original.opening.interaction.session
            MosaicTerminalOutput(
                columns, rows, session.terminalIntentTitle(), session.command, output,
                dismissLabel = if (opening.returnToMenu) "Back" else "Dismiss",
                onBack = onBack,
            )
        }
    }
}

private val SettingsDialogForeground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.onSurface

private val SettingsDialogHeaderBackground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.surfaceContainerHigh

private val SettingsDialogNavigationBackground: Color
    @Composable
    @ReadOnlyComposable
    get() = TuiTheme.colorScheme.surfaceContainer
