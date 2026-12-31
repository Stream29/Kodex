@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.focus.FocusState
import com.jakewharton.mosaic.focus.focusable
import com.jakewharton.mosaic.focus.onFocusChanged
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.drawBehind
import com.jakewharton.mosaic.layout.fillMaxSize
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.onKeyEvent
import com.jakewharton.mosaic.layout.onPlaced
import com.jakewharton.mosaic.layout.onPointerEvent
import com.jakewharton.mosaic.layout.onPointerHover
import com.jakewharton.mosaic.layout.onPreviewPointerEvent
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Spacer
import com.jakewharton.mosaic.ui.SubcomposeLayout
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.unit.Constraints
import com.jakewharton.mosaic.ui.unit.IntOffset
import com.jakewharton.mosaic.ui.unit.IntSize
import io.github.stream29.kodex.app.tui.components.EllipsizedText
import io.github.stream29.kodex.app.tui.components.LazyColumn
import io.github.stream29.kodex.app.tui.components.LazyListState
import io.github.stream29.kodex.app.tui.components.TuiButton
import io.github.stream29.kodex.app.tui.components.TuiColorScheme
import io.github.stream29.kodex.app.tui.components.TuiPopup
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchorBounds
import io.github.stream29.kodex.app.tui.components.TuiPopupPositionProvider
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.buttonWidth
import io.github.stream29.kodex.app.tui.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.app.tui.components.items
import io.github.stream29.kodex.app.tui.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.tuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.wrapToTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlin.math.max
import kotlin.math.min
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@Stable
public actual class TuiPointerMotionCapability actual constructor() {
    private var observedRealMotionState by mutableStateOf(false)

    public actual val hasObservedRealMotion: Boolean
        get() = observedRealMotionState

    public actual fun recordPointerEvent(type: MouseEvent.Type, button: MouseEvent.Button) {
        if (type == MouseEvent.Type.Motion && button == MouseEvent.Button.None && !observedRealMotionState) {
            observedRealMotionState = true
        }
    }

    public actual fun reset() {
        observedRealMotionState = false
    }
}

public actual val LocalTuiPointerMotionCapability: ProvidableCompositionLocal<TuiPointerMotionCapability?> =
    compositionLocalOf { null }

@Composable
public actual fun rememberTuiPointerMotionCapability(): TuiPointerMotionCapability =
    remember { TuiPointerMotionCapability() }

@Stable
public actual class ContextInspectionInteractionRequest actual constructor(
    public actual val side: SessionSidebarSide,
    public actual val target: ContextAxisHoverTargetState,
    public actual val anchor: TuiPopupAnchor,
)

public actual fun resolveContextInspectionTuiPopupMetrics(
    anchorBounds: TuiPopupAnchorBounds,
    surfaceSize: IntSize,
    maxContentColumns: Int,
    maxContentRows: Int,
): ContextInspectionTuiPopupMetrics {
    val availableLeft = minOf(
        minOf(anchorBounds.position.x, surfaceSize.width) - ContextInspectionUiSpec.TuiPopupGapCols,
        maxContentColumns,
    ).coerceAtLeast(0)
    val availableRows = minOf(
        (surfaceSize.height - SidebarHoverPopupTopRow).coerceAtLeast(0),
        maxContentRows,
    ).coerceAtLeast(0)
    val hasSufficientSpace = availableLeft >= ContextInspectionUiSpec.TuiPopupMinWidthCols &&
        availableRows >= ContextInspectionUiSpec.TuiPopupMinHeightRows
    val width = if (hasSufficientSpace) {
        availableLeft.coerceIn(
            ContextInspectionUiSpec.TuiPopupMinWidthCols,
            minOf(availableLeft, MaxTuiHoverPopupCols),
        )
    } else if (availableLeft > 0 && availableRows > 0) {
        minOf(availableLeft, ContextInspectionUiSpec.InsufficientHoverSpaceLabel.terminalCellWidth())
    } else {
        0
    }
    val height = if (hasSufficientSpace) {
        availableRows.coerceIn(
            ContextInspectionUiSpec.TuiPopupMinHeightRows,
            minOf(availableRows, MaxTuiHoverPopupRows),
        )
    } else if (width > 0 && availableRows > 0) {
        1
    } else {
        0
    }
    return ContextInspectionTuiPopupMetrics(
        availableLeftColumns = availableLeft,
        availableRows = availableRows,
        width = width,
        height = height,
        hasSufficientSpace = hasSufficientSpace,
    )
}

public actual fun mosaicContextInspectionHover(
    request: ContextInspectionInteractionRequest,
): ContextInspectionHoverInteraction = MosaicContextInspectionOrigin(
    side = request.side,
    target = request.target,
    anchor = request.anchor,
)

@Composable
public actual fun rememberMosaicContextInspectionRenderer(
    columns: Int,
    rows: Int,
    side: SessionSidebarSide,
    pointerCapability: TuiPointerMotionCapability?,
    axisAnchor: TuiPopupAnchor,
    popupBudgetColumns: Int,
    popupBudgetRows: Int,
): ContextInspectionRenderer {
    val capability = pointerCapability ?: LocalTuiPointerMotionCapability.current ?: rememberTuiPointerMotionCapability()
    return remember(columns, rows, side, capability, axisAnchor, popupBudgetColumns, popupBudgetRows) {
        MosaicContextInspectionRenderer(
            columns = columns,
            rows = rows,
            popupBudgetColumns = popupBudgetColumns,
            popupBudgetRows = popupBudgetRows,
            pointerCapability = capability,
            axisAnchor = axisAnchor,
            popupScope = null,
        )
    }
}

@Composable
public actual fun BoxScope.rememberMosaicContextInspectionOverlayRenderer(
    contentColumns: Int,
    contentRows: Int,
    pointerCapability: TuiPointerMotionCapability?,
    fallbackAxisAnchor: TuiPopupAnchor?,
): ContextInspectionRenderer {
    val capability = pointerCapability ?: LocalTuiPointerMotionCapability.current ?: rememberTuiPointerMotionCapability()
    return remember(this, contentColumns, contentRows, capability, fallbackAxisAnchor) {
        MosaicContextInspectionRenderer(
            columns = contentColumns,
            rows = contentRows,
            popupBudgetColumns = contentColumns,
            popupBudgetRows = contentRows,
            pointerCapability = capability,
            axisAnchor = fallbackAxisAnchor,
            popupScope = this,
        )
    }
}

private data class MosaicContextInspectionLayoutToken(
    val position: IntOffset,
    val size: IntSize,
    val surfaceSize: IntSize,
    val popupBudgetColumns: Int,
    val popupBudgetRows: Int,
)

private object UnplacedContextInspectionAxisPlacement : ContextInspectionAxisPlacement {
    override val isPlaced: Boolean = false
    override val hasSufficientHoverSpace: Boolean = false
    override val layoutToken: Any = this
}

private class MosaicContextInspectionAxisPlacement(
    val anchor: TuiPopupAnchor,
    val anchorBounds: TuiPopupAnchorBounds,
    val surfaceSize: IntSize,
    private val sufficientSpace: Boolean,
    override val layoutToken: Any,
) : ContextInspectionAxisPlacement {
    override val isPlaced: Boolean
        get() = anchor.isPlaced

    override val hasSufficientHoverSpace: Boolean
        get() = anchor.isPlaced && sufficientSpace
}

private class MosaicContextInspectionOrigin(
    override val side: SessionSidebarSide,
    override val target: ContextAxisHoverTargetState,
    val anchor: TuiPopupAnchor,
) : ContextInspectionHoverInteraction {
    override val isPlaced: Boolean
        get() = anchor.isPlaced
}

private class MosaicContextInspectionRenderer(
    private val columns: Int,
    private val rows: Int,
    private val popupBudgetColumns: Int,
    private val popupBudgetRows: Int,
    private val pointerCapability: TuiPointerMotionCapability,
    private val axisAnchor: TuiPopupAnchor?,
    private val popupScope: BoxScope?,
) : ContextInspectionRenderer {
    override val supportsHover: Boolean
        get() = pointerCapability.hasObservedRealMotion

    override fun hasSufficientHoverSpace(interaction: ContextInspectionHoverInteraction): Boolean {
        if (!supportsHover || !interaction.isPlaced || !interaction.hasSufficientSpace) return false
        if (popupBudgetColumns < ContextInspectionUiSpec.TuiPopupMinWidthCols ||
            popupBudgetRows < ContextInspectionUiSpec.TuiPopupMinHeightRows
        ) {
            return false
        }
        val placement = interaction.placement as? MosaicContextInspectionAxisPlacement
        if (placement != null) {
            if (!placement.hasSufficientHoverSpace) return false
            val metrics = resolveContextInspectionTuiPopupMetrics(
                anchorBounds = placement.anchorBounds,
                surfaceSize = placement.surfaceSize,
                maxContentColumns = popupBudgetColumns,
                maxContentRows = popupBudgetRows,
            )
            return metrics.hasSufficientSpace
        }
        val originAnchor = (interaction as? MosaicContextInspectionOrigin)?.anchor ?: axisAnchor
        return originAnchor?.isPlaced == true
    }

    @Composable
    override fun Panel(
        state: ContextInspectionPanelViewState,
        actions: ContextInspectionPanelActions,
    ) {
        if (columns <= 0 || rows <= 0) return
        val colors = TuiTheme.colorScheme
        val terminal = LocalTerminalState.current
        val surfaceSize = IntSize(terminal.size.columns.coerceAtLeast(0), terminal.size.rows.coerceAtLeast(0))
        val latestActions by rememberUpdatedState(actions)
        val effectiveSupportsHover = state.supportsHover && pointerCapability.hasObservedRealMotion

        var lastAxisActionMark by remember { mutableStateOf<TimeMark?>(null) }
        fun dismissHoverAfterAxisAction() {
            lastAxisActionMark = TimeSource.Monotonic.markNow()
            latestActions.onDismissHover()
        }

        // Release hover immediately when the terminal loses focus, layout resizes, or panel leaves composition.
        LaunchedEffect(terminal.focused) {
            if (!terminal.focused) latestActions.onDismissHover()
        }
        LaunchedEffect(columns, rows, popupBudgetColumns, popupBudgetRows) {
            lastAxisActionMark = TimeSource.Monotonic.markNow()
            latestActions.onDismissHover()
        }
        DisposableEffect(Unit) {
            onDispose {
                latestActions.onDismissHover()
                latestActions.onAxisPlacementChanged(null)
            }
        }

        val header = state.header
        val controlsOneLineWidth =
            buttonWidth(ContextInspectionUiSpec.ZoomOutLabel) + 1 +
                buttonWidth(ContextInspectionUiSpec.ZoomInLabel) + 1 +
                buttonWidth(ContextInspectionUiSpec.FitButtonLabel) + 1 +
                header.zoomLabel.terminalCellWidth() +
                if (header.hasNewerHead && actions.onInspectLatest != null) {
                    1 + buttonWidth(ContextInspectionUiSpec.InspectLatestLabel)
                } else {
                    0
                }
        val wrapInspectLatest = header.hasNewerHead && actions.onInspectLatest != null && controlsOneLineWidth > columns
        val metadataLine = listOfNotNull(header.checkpointLabel, header.runnerBadgeLabel)
            .joinToString(" · ")
            .takeIf(String::isNotBlank)
        val sources = header.currentSources
        val sourcesDetailLines = remember(sources.detailMessages, columns) {
            if (sources.detailMessages.isEmpty()) emptyList()
            else sources.detailMessages.joinToString(" · ").wrapToTerminalWidth(columns.coerceAtLeast(1)).take(2)
        }
        val structureNotice = if (!effectiveSupportsHover) {
            state.structureOnlyNotice ?: ContextInspectionUiSpec.StructureOnlyNoticeLabel
        } else {
            null
        }

        // Reserve rows cleanly so controls stay usable and the axis receives all remaining vertical cells.
        var usedHeaderRows = 1 // Zoom controls row
        if (wrapInspectLatest) usedHeaderRows += 1
        val showTotalRow = header.totalSummaryLabel.isNotBlank() && rows - usedHeaderRows >= 2
        if (showTotalRow) usedHeaderRows += 1
        val showMetadataRow = metadataLine != null && rows - usedHeaderRows >= 3
        if (showMetadataRow) usedHeaderRows += 1
        val showSourcesRow = rows - usedHeaderRows >= 2
        if (showSourcesRow) usedHeaderRows += 1
        val visibleSourceDetails = if (showSourcesRow && rows - usedHeaderRows >= 4) {
            sourcesDetailLines.take((rows - usedHeaderRows - 2).coerceAtLeast(0))
        } else {
            emptyList()
        }
        usedHeaderRows += visibleSourceDetails.size
        val showStructureNotice = structureNotice != null && rows - usedHeaderRows >= 2
        if (showStructureNotice) usedHeaderRows += 1

        val bodyRows = (rows - usedHeaderRows).coerceAtLeast(0)

        Column(
            modifier = Modifier
                .width(columns)
                .height(rows)
                .background(colors.surfaceContainer)
                .onPreviewPointerEvent { event ->
                    pointerCapability.recordPointerEvent(event.type, event.button)
                    false
                },
        ) {
            Row(Modifier.fillMaxWidth().height(1)) {
                TuiButton(
                    label = ContextInspectionUiSpec.ZoomOutLabel,
                    enabled = header.canZoomOut,
                    color = colors.onSurface,
                    onClick = {
                        dismissHoverAfterAxisAction()
                        latestActions.onZoomOut()
                    },
                )
                Spacer(Modifier.width(1))
                TuiButton(
                    label = ContextInspectionUiSpec.ZoomInLabel,
                    enabled = header.canZoomIn,
                    color = colors.onSurface,
                    onClick = {
                        dismissHoverAfterAxisAction()
                        latestActions.onZoomIn()
                    },
                )
                Spacer(Modifier.width(1))
                TuiButton(
                    label = ContextInspectionUiSpec.FitButtonLabel,
                    enabled = header.canResetFit,
                    color = colors.onSurface,
                    onClick = {
                        dismissHoverAfterAxisAction()
                        latestActions.onResetFit()
                    },
                )
                Spacer(Modifier.width(1))
                EllipsizedText(
                    value = header.zoomLabel,
                    modifier = Modifier.weight(1f),
                    color = colors.onSurfaceVariant,
                )
                if (!wrapInspectLatest && header.hasNewerHead && actions.onInspectLatest != null) {
                    Spacer(Modifier.width(1))
                    TuiButton(
                        label = ContextInspectionUiSpec.InspectLatestLabel,
                        color = colors.primary,
                        onClick = {
                            dismissHoverAfterAxisAction()
                            latestActions.onInspectLatest?.invoke()
                        },
                    )
                }
            }
            if (wrapInspectLatest && actions.onInspectLatest != null) {
                Row(Modifier.fillMaxWidth().height(1)) {
                    TuiButton(
                        label = ContextInspectionUiSpec.InspectLatestLabel,
                        color = colors.primary,
                        onClick = {
                            dismissHoverAfterAxisAction()
                            latestActions.onInspectLatest?.invoke()
                        },
                    )
                }
            }
            if (showTotalRow) {
                EllipsizedText(
                    value = header.totalSummaryLabel,
                    modifier = Modifier.fillMaxWidth().height(1),
                    color = colors.onSurface,
                    textStyle = TextStyle.Bold,
                )
            }
            if (showMetadataRow) {
                EllipsizedText(
                    value = metadataLine,
                    modifier = Modifier.fillMaxWidth().height(1),
                    color = colors.onSurfaceVariant,
                    textStyle = TextStyle.Dim,
                )
            }
            if (showSourcesRow) {
                Row(Modifier.fillMaxWidth().height(1)) {
                    val canTriggerSources = sources.canTriggerRead && actions.onReadCurrentSources != null
                    TuiButton(
                        label = sources.actionLabel,
                        enabled = canTriggerSources,
                        color = if (sources.isError) colors.error else colors.primary,
                        onClick = {
                            dismissHoverAfterAxisAction()
                            latestActions.onReadCurrentSources?.invoke()
                        },
                    )
                    sources.badgeLabel?.takeIf(String::isNotBlank)?.let { badge ->
                        Spacer(Modifier.width(1))
                        EllipsizedText(
                            value = badge,
                            modifier = Modifier.weight(1f),
                            color = if (sources.isError) colors.error else colors.onSurfaceVariant,
                            textStyle = TextStyle.Dim,
                        )
                    }
                }
                for (detail in visibleSourceDetails) {
                    EllipsizedText(
                        value = detail,
                        modifier = Modifier.fillMaxWidth().height(1),
                        color = if (sources.isError) colors.error else colors.onSurfaceVariant,
                        textStyle = TextStyle.Dim,
                    )
                }
            }
            if (showStructureNotice) {
                EllipsizedText(
                    value = structureNotice,
                    modifier = Modifier.fillMaxWidth().height(1),
                    color = colors.onSurfaceVariant,
                    textStyle = TextStyle.Dim,
                )
            }

            if (bodyRows <= 0) return@Column

            val status = state.status
            val snapshot = state.snapshot
            if (status != null && (snapshot == null || status.clearsAxisState)) {
                ContextInspectionStatusBody(
                    status = status,
                    onRetry = actions.onRetry,
                    columns = columns,
                    rows = bodyRows,
                )
            } else if (snapshot != null) {
                val showInlineStatus = status != null && !status.clearsAxisState && bodyRows >= 2
                if (showInlineStatus) {
                    val statusColor = if (status.isError) colors.error else colors.onSurfaceVariant
                    Row(Modifier.fillMaxWidth().height(1)) {
                        EllipsizedText(
                            value = status.message,
                            modifier = Modifier.weight(1f),
                            color = statusColor,
                            textStyle = TextStyle.Dim,
                        )
                        if (status.canRetry && actions.onRetry != null) {
                            Spacer(Modifier.width(1))
                            TuiButton(
                                label = ContextInspectionUiSpec.RetryLabel,
                                color = statusColor,
                                onClick = { latestActions.onRetry?.invoke() },
                            )
                        }
                    }
                }
                val axisRows = (bodyRows - if (showInlineStatus) 1 else 0).coerceAtLeast(0)
                if (axisRows > 0) {
                    val resolvedAnchor = axisAnchor ?: rememberTuiPopupAnchor()
                    ContextInspectionAxisTrack(
                        snapshot = snapshot,
                        viewport = state.viewport,
                        activeHoveredEntryIndex = state.activeHoveredEntryIndex,
                        supportsHover = effectiveSupportsHover,
                        terminalFocused = terminal.focused,
                        isLightTheme = terminal.theme == Terminal.Theme.Light,
                        columns = columns,
                        rows = axisRows,
                        anchor = resolvedAnchor,
                        surfaceSize = surfaceSize,
                        popupBudgetColumns = popupBudgetColumns,
                        popupBudgetRows = popupBudgetRows,
                        pointerCapability = pointerCapability,
                        lastAxisActionMark = { lastAxisActionMark },
                        onAxisAction = ::dismissHoverAfterAxisAction,
                        actions = latestActions,
                    )
                }
            }
        }
    }

    @Composable
    override fun HoverPopup(
        interaction: ContextInspectionHoverInteraction,
        state: ContextInspectionHoverPopupState,
        actions: ContextInspectionHoverPopupActions,
    ) {
        val scope = popupScope ?: return
        val resolvedAnchor = (interaction as? MosaicContextInspectionOrigin)?.anchor
            ?: (interaction.placement as? MosaicContextInspectionAxisPlacement)?.anchor
            ?: axisAnchor
            ?: return
        if (!supportsHover || !interaction.isPlaced || !resolvedAnchor.isPlaced) return
        if (columns <= 0 || rows <= 0) return
        with(scope) {
            ContextInspectionTuiHoverPopup(
                anchor = resolvedAnchor,
                interaction = interaction,
                state = state,
                actions = actions,
                maxContentColumns = popupBudgetColumns,
                maxContentRows = popupBudgetRows,
            )
        }
    }
}

@Composable
private fun ContextInspectionStatusBody(
    status: ContextInspectionStatusPresentation,
    onRetry: (() -> Unit)?,
    columns: Int,
    rows: Int,
) {
    val colors = TuiTheme.colorScheme
    val color = if (status.isError) colors.error else colors.onSurfaceVariant
    val lines = remember(status.message, columns) {
        status.message.wrapToTerminalWidth(columns.coerceAtLeast(1))
    }
    Column(Modifier.width(columns).height(rows)) {
        if (status.canRetry && onRetry != null) {
            TuiButton(
                label = ContextInspectionUiSpec.RetryLabel,
                color = color,
                onClick = onRetry,
            )
        }
        val textRows = (rows - if (status.canRetry && onRetry != null) 1 else 0).coerceAtLeast(0)
        if (textRows > 0) {
            LazyColumn(Modifier.width(columns).height(textRows)) {
                items(lines) { line ->
                    Text(value = line, color = color)
                }
            }
        }
    }
}

@Composable
private fun ContextInspectionAxisTrack(
    snapshot: ContextAxisViewSnapshot,
    viewport: ContextAxisViewportState,
    activeHoveredEntryIndex: Int?,
    supportsHover: Boolean,
    terminalFocused: Boolean,
    isLightTheme: Boolean,
    columns: Int,
    rows: Int,
    anchor: TuiPopupAnchor,
    surfaceSize: IntSize,
    popupBudgetColumns: Int,
    popupBudgetRows: Int,
    pointerCapability: TuiPointerMotionCapability,
    lastAxisActionMark: () -> TimeMark?,
    onAxisAction: () -> Unit,
    actions: ContextInspectionPanelActions,
) {
    val colors = TuiTheme.colorScheme
    val latestViewport by rememberUpdatedState(viewport)
    val latestSupportsHover by rememberUpdatedState(supportsHover)
    val latestTerminalFocused by rememberUpdatedState(terminalFocused)
    val latestActions by rememberUpdatedState(actions)
    val latestOnAxisAction by rememberUpdatedState(onAxisAction)
    val latestSurfaceSize by rememberUpdatedState(surfaceSize)
    val latestPopupBudgetColumns by rememberUpdatedState(popupBudgetColumns)
    val latestPopupBudgetRows by rememberUpdatedState(popupBudgetRows)

    val trackCols = when {
        columns >= 14 -> 3
        columns >= 4 -> 2
        else -> columns
    }
    val leaderCols = if (columns >= 14) 1 else 0
    val labelCols = (columns - trackCols - leaderCols).coerceAtLeast(0)

    val bandProjection = remember(snapshot, viewport, rows) {
        snapshot.projectAxisBands(
            viewport = viewport,
            axisHeight = rows.toDouble(),
            minStandaloneHeight = 1.0,
            notchHitHalfSpan = 0.5,
        )
    }
    val sideLabelProjection = remember(snapshot, viewport, bandProjection, activeHoveredEntryIndex, labelCols) {
        if (labelCols <= 0) {
            ContextAxisSideLabelProjection(rows.toDouble(), emptyList())
        } else {
            snapshot.layoutAxisSideLabels(
                viewport = viewport,
                bandProjection = bandProjection,
                labelRowHeight = ContextInspectionUiSpec.TuiSideLabelRowHeightRows,
                activeHoveredEntryIndex = activeHoveredEntryIndex,
                preferSubclassesWhenZoomed = !viewport.isFit,
            )
        }
    }

    val latestBandProjection by rememberUpdatedState(bandProjection)
    val latestSideLabelProjection by rememberUpdatedState(sideLabelProjection)

    val axisState = remember { TuiAxisInteractionState() }
    var axisFocused by remember { mutableStateOf(false) }
    var placedBounds by remember(anchor) { mutableStateOf<TuiPopupAnchorBounds?>(null) }

    fun publishPlacement(
        bounds: TuiPopupAnchorBounds?,
        currentSurfaceSize: IntSize,
        budgetCols: Int,
        budgetRows: Int,
    ) {
        if (bounds == null || !anchor.isPlaced) {
            if (axisState.lastReportedLayoutToken !== UnplacedContextInspectionAxisPlacement) {
                axisState.lastReportedLayoutToken = UnplacedContextInspectionAxisPlacement
                latestActions.onAxisPlacementChanged(UnplacedContextInspectionAxisPlacement)
            }
            return
        }
        val token = MosaicContextInspectionLayoutToken(
            position = bounds.position,
            size = bounds.size,
            surfaceSize = currentSurfaceSize,
            popupBudgetColumns = budgetCols,
            popupBudgetRows = budgetRows,
        )
        if (axisState.lastReportedLayoutToken == token) return
        val metrics = resolveContextInspectionTuiPopupMetrics(
            anchorBounds = bounds,
            surfaceSize = currentSurfaceSize,
            maxContentColumns = budgetCols,
            maxContentRows = budgetRows,
        )
        axisState.lastReportedLayoutToken = token
        latestActions.onAxisPlacementChanged(
            MosaicContextInspectionAxisPlacement(
                anchor = anchor,
                anchorBounds = bounds,
                surfaceSize = currentSurfaceSize,
                sufficientSpace = metrics.hasSufficientSpace,
                layoutToken = token,
            ),
        )
    }

    DisposableEffect(anchor) {
        publishPlacement(placedBounds, latestSurfaceSize, latestPopupBudgetColumns, latestPopupBudgetRows)
        onDispose {
            placedBounds = null
            axisState.lastReportedLayoutToken = null
            latestActions.onAxisPlacementChanged(null)
        }
    }
    LaunchedEffect(anchor, placedBounds, surfaceSize, popupBudgetColumns, popupBudgetRows) {
        publishPlacement(placedBounds, surfaceSize, popupBudgetColumns, popupBudgetRows)
    }

    fun clearLocalHoverSurface() {
        when (axisState.hoverSurface) {
            ContextAxisHoverSurface.ColorTrack -> latestActions.onTrackHoverChanged(null, false)
            ContextAxisHoverSurface.SideLabel -> latestActions.onSideLabelHoverChanged(null, false)
            ContextAxisHoverSurface.Popup, null -> Unit
        }
        axisState.hoverSurface = null
    }

    fun applyViewportStep(step: ContextAxisViewportStep): Boolean {
        if (step.changed) {
            axisState.hoverSurface = null
            latestOnAxisAction()
            latestActions.onViewportChanged(step.viewport)
        }
        return step.consumed
    }

    Box(
        modifier = Modifier
            .width(columns)
            .height(rows)
            .tuiPopupAnchor(anchor)
            .onPlaced { coordinates ->
                val bounds = TuiPopupAnchorBounds(coordinates.position, coordinates.size)
                placedBounds = bounds
                publishPlacement(bounds, latestSurfaceSize, latestPopupBudgetColumns, latestPopupBudgetRows)
            }
            .onFocusChanged { state -> axisFocused = state == FocusState.Active }
            .focusable(autoFocus = false)
            .onKeyEvent { event ->
                // Focused-axis-only navigation; no global shortcuts and no keyboard body-reading trigger.
                if (!axisFocused || event.ctrl || event.alt || event.shift) return@onKeyEvent false
                val currentViewport = latestViewport
                if (currentViewport.isFit || rows <= 0) return@onKeyEvent false
                val lineStep = min(3, rows).toDouble() / rows.toDouble()
                val step = when (event.key) {
                    "ArrowUp" -> panContextAxisViewportByFraction(currentViewport, -lineStep)
                    "ArrowDown" -> panContextAxisViewportByFraction(currentViewport, lineStep)
                    "PageUp" -> panContextAxisViewportByFraction(currentViewport, -1.0)
                    "PageDown" -> panContextAxisViewportByFraction(currentViewport, 1.0)
                    else -> return@onKeyEvent false
                }
                applyViewportStep(step)
            }
            .onPointerHover(
                // Layout-replayed Enter must never trigger hover on its own; only exit clears hover.
                onPointerEnter = {},
                onPointerExit = { clearLocalHoverSurface() },
            )
            .onPointerEvent { event ->
                when (event.type) {
                    MouseEvent.Type.Press -> when (event.button) {
                        MouseEvent.Button.WheelUp,
                        MouseEvent.Button.WheelDown,
                        -> {
                            val step = applyContextAxisViewportTuiWheel(
                                viewport = latestViewport,
                                wheelUp = event.button == MouseEvent.Button.WheelUp,
                                localRow = event.position.y,
                                axisHeightRows = rows,
                                ctrlPressed = event.ctrl,
                                hasOtherModifiers = event.shift || event.alt,
                                isDragging = axisState.isDragging,
                            )
                            applyViewportStep(step)
                        }

                        MouseEvent.Button.Left -> {
                            val currentViewport = latestViewport
                            if (event.shift || event.alt || event.ctrl || currentViewport.isFit || !currentViewport.canZoomOrPan) {
                                return@onPointerEvent false
                            }
                            axisState.isDragging = true
                            axisState.dragLastRow = event.position.y
                            axisState.hoverSurface = null
                            latestOnAxisAction()
                            true
                        }

                        else -> false
                    }

                    MouseEvent.Type.Drag -> {
                        if (!axisState.isDragging) return@onPointerEvent false
                        val deltaRows = (event.position.y - axisState.dragLastRow).toDouble()
                        axisState.dragLastRow = event.position.y
                        val step = applyContextAxisViewportDragPan(
                            viewport = latestViewport,
                            pointerDeltaY = deltaRows,
                            axisHeight = rows.toDouble(),
                        )
                        applyViewportStep(step)
                        true
                    }

                    MouseEvent.Type.Release -> {
                        if (!axisState.isDragging) return@onPointerEvent false
                        axisState.isDragging = false
                        latestOnAxisAction()
                        true
                    }

                    MouseEvent.Type.Motion -> {
                        pointerCapability.recordPointerEvent(event.type, event.button)
                        if (event.button != MouseEvent.Button.None) return@onPointerEvent false
                        if (!latestSupportsHover || axisState.isDragging || !latestTerminalFocused) {
                            return@onPointerEvent false
                        }
                        val quietSince = lastAxisActionMark()
                        if (quietSince != null && quietSince.elapsedNow().inWholeMilliseconds < ContextInspectionUiSpec.HoverBridgeGraceMillis) {
                            return@onPointerEvent false
                        }
                        if (event.position.y !in 0 until rows || event.position.x !in 0 until columns) {
                            clearLocalHoverSurface()
                            return@onPointerEvent false
                        }
                        val localY = event.position.y.toDouble() + 0.5
                        when {
                            event.position.x < trackCols -> {
                                val hit = hitTestContextAxisProjection(latestBandProjection, localY)
                                if (axisState.hoverSurface == ContextAxisHoverSurface.SideLabel) {
                                    latestActions.onSideLabelHoverChanged(null, false)
                                }
                                axisState.hoverSurface = if (hit != null) ContextAxisHoverSurface.ColorTrack else null
                                latestActions.onTrackHoverChanged(hit, hit != null)
                            }

                            labelCols > 0 && event.position.x >= trackCols + leaderCols -> {
                                if (latestSideLabelProjection.labels.isNotEmpty()) {
                                    val label = hitTestContextAxisSideLabels(latestSideLabelProjection, localY)
                                    if (axisState.hoverSurface == ContextAxisHoverSurface.ColorTrack) {
                                        latestActions.onTrackHoverChanged(null, false)
                                    }
                                    axisState.hoverSurface = if (label != null) ContextAxisHoverSurface.SideLabel else null
                                    latestActions.onSideLabelHoverChanged(label, label != null)
                                } else if (latestBandProjection.notches.isNotEmpty()) {
                                    val hit = hitTestContextAxisProjection(latestBandProjection, localY)
                                    if (axisState.hoverSurface == ContextAxisHoverSurface.SideLabel) {
                                        latestActions.onSideLabelHoverChanged(null, false)
                                    }
                                    axisState.hoverSurface = if (hit != null) ContextAxisHoverSurface.ColorTrack else null
                                    latestActions.onTrackHoverChanged(hit, hit != null)
                                } else {
                                    clearLocalHoverSurface()
                                }
                            }

                            else -> clearLocalHoverSurface()
                        }
                        false
                    }
                }
            }
            .drawBehind {
                drawRect(char = ' ', background = colors.surfaceContainer, textStyle = TextStyle.Empty)
                val barStartCol = if (trackCols >= 2) 1 else 0
                val barCols = (trackCols - barStartCol).coerceAtLeast(1)
                val barFiller = "█".repeat(barCols)
                val altBarFiller = "▉".repeat(barCols)
                val clusterFiller = "▓".repeat(barCols)
                val mixedClusterFiller = "▒".repeat(barCols)

                // Draw true proportional color bands row-by-row without artificial minimum height.
                var lastSingleEntryIndex: Int? = null
                var lastSinglePalette: ContextAxisPaletteKey? = null
                var alternateSingleTone = false
                for (row in 0 until rows) {
                    val rowTop = row.toDouble()
                    val rowBottom = (row + 1).toDouble()
                    var winner: ContextAxisBandView? = null
                    var winnerOverlap = 0.0
                    for (band in bandProjection.bands) {
                        if (band.bottom <= rowTop) continue
                        if (band.top >= rowBottom) break
                        val overlap = min(band.bottom, rowBottom) - max(band.top, rowTop)
                        if (overlap > winnerOverlap) {
                            winnerOverlap = overlap
                            winner = band
                        }
                    }
                    if (winner != null) {
                        val isHovered = activeHoveredEntryIndex != null && activeHoveredEntryIndex in winner.range
                        when (winner) {
                            is ContextAxisBandView.SingleItem -> {
                                if (winner.entryIndex != lastSingleEntryIndex) {
                                    alternateSingleTone = winner.paletteKey == lastSinglePalette && !alternateSingleTone
                                    lastSingleEntryIndex = winner.entryIndex
                                    lastSinglePalette = winner.paletteKey
                                }
                                val fg = contextAxisPaletteColor(winner.paletteKey, colors, isLightTheme)
                                val glyph = if (alternateSingleTone) altBarFiller else barFiller
                                val style = when {
                                    isHovered -> TextStyle.Bold + TextStyle.Invert
                                    alternateSingleTone -> TextStyle.Dim
                                    else -> TextStyle.Empty
                                }
                                drawText(row = row, column = barStartCol, string = glyph, foreground = fg, background = colors.surfaceContainer, textStyle = style)
                            }

                            is ContextAxisBandView.DenseCluster -> {
                                lastSingleEntryIndex = null
                                lastSinglePalette = null
                                alternateSingleTone = false
                                val fg = contextAxisPaletteColor(winner.dominantPaletteKey, colors, isLightTheme)
                                val glyph = if (winner.isMixedColor) mixedClusterFiller else clusterFiller
                                val style = if (isHovered) TextStyle.Bold + TextStyle.Invert else TextStyle.Empty
                                drawText(row = row, column = barStartCol, string = glyph, foreground = fg, background = colors.surfaceContainer, textStyle = style)
                            }
                        }
                    } else {
                        lastSingleEntryIndex = null
                        lastSinglePalette = null
                        alternateSingleTone = false
                        drawText(
                            row = row,
                            column = barStartCol,
                            string = "│".repeat(barCols),
                            foreground = colors.outline,
                            background = colors.surfaceContainer,
                            textStyle = TextStyle.Dim,
                        )
                    }
                }

                // Draw separate zero-area edge notches without inflating color-band height.
                if (trackCols >= 2 || bandProjection.bands.isEmpty()) {
                    for (notch in bandProjection.notches) {
                        val notchRow = notch.anchorY.toInt().coerceIn(0, rows - 1)
                        val isHovered = activeHoveredEntryIndex != null && activeHoveredEntryIndex in notch.range
                        drawText(
                            row = notchRow,
                            column = 0,
                            string = if (isHovered) "◆" else "·",
                            foreground = if (isHovered) colors.primary else colors.onSurfaceVariant,
                            background = colors.surfaceContainer,
                            textStyle = if (isHovered) TextStyle.Bold else TextStyle.Empty,
                        )
                    }
                }

                // Draw leader connectors and 1-row side callout labels decoupled from color-band height.
                if (labelCols > 0) {
                    val labelStartCol = trackCols + leaderCols
                    if (sideLabelProjection.labels.isNotEmpty()) {
                        for (label in sideLabelProjection.labels) {
                            val labelRow = label.labelTop.toInt().coerceIn(0, rows - 1)
                            val anchorRow = label.anchorY.toInt().coerceIn(0, rows - 1)
                            val isHovered = activeHoveredEntryIndex != null && activeHoveredEntryIndex in label.range
                            if (leaderCols > 0) {
                                val connector = when {
                                    anchorRow == labelRow -> "─"
                                    labelRow < anchorRow -> "┌"
                                    else -> "└"
                                }
                                drawText(
                                    row = labelRow,
                                    column = trackCols,
                                    string = connector,
                                    foreground = if (isHovered) colors.primary else colors.outline,
                                    background = colors.surfaceContainer,
                                    textStyle = if (isHovered) TextStyle.Bold else TextStyle.Dim,
                                )
                            }
                            val combined = if (label.metricsLabel.isNotBlank()) {
                                "${label.title} · ${label.metricsLabel}"
                            } else {
                                label.title
                            }
                            val fitted = combined.ellipsizeToTerminalWidth(labelCols)
                            val bg = if (isHovered) colors.surfaceContainerHover else colors.surfaceContainer
                            val fg = when {
                                isHovered -> colors.primary
                                label.isPinned -> colors.onSurface
                                else -> colors.onSurfaceVariant
                            }
                            val style = when {
                                isHovered -> TextStyle.Bold
                                label.isPinned -> TextStyle.Bold
                                else -> TextStyle.Empty
                            }
                            drawText(
                                row = labelRow,
                                column = labelStartCol,
                                string = fitted,
                                foreground = fg,
                                background = bg,
                                textStyle = style,
                            )
                        }
                    } else if (bandProjection.notches.isNotEmpty()) {
                        val drawnRows = mutableSetOf<Int>()
                        for (notch in bandProjection.notches) {
                            val notchRow = notch.anchorY.toInt().coerceIn(0, rows - 1)
                            if (!drawnRows.add(notchRow)) continue
                            val isHovered = activeHoveredEntryIndex != null && activeHoveredEntryIndex in notch.range
                            if (leaderCols > 0) {
                                drawText(
                                    row = notchRow,
                                    column = trackCols,
                                    string = "─",
                                    foreground = if (isHovered) colors.primary else colors.outline,
                                    background = colors.surfaceContainer,
                                    textStyle = if (isHovered) TextStyle.Bold else TextStyle.Dim,
                                )
                            }
                            val fitted = notch.summaryLabel.ellipsizeToTerminalWidth(labelCols)
                            drawText(
                                row = notchRow,
                                column = labelStartCol,
                                string = fitted,
                                foreground = if (isHovered) colors.primary else colors.onSurfaceVariant,
                                background = if (isHovered) colors.surfaceContainerHover else colors.surfaceContainer,
                                textStyle = if (isHovered) TextStyle.Bold else TextStyle.Dim,
                            )
                        }
                    }
                }
            },
    )
}

@Composable
private fun BoxScope.ContextInspectionTuiHoverPopup(
    anchor: TuiPopupAnchor,
    interaction: ContextInspectionHoverInteraction,
    state: ContextInspectionHoverPopupState,
    actions: ContextInspectionHoverPopupActions,
    maxContentColumns: Int,
    maxContentRows: Int,
) {
    val colors = TuiTheme.colorScheme
    val latestStateState = rememberUpdatedState(state)
    val latestActionsState = rememberUpdatedState(actions)
    val latestColorsState = rememberUpdatedState(colors)
    val latestInteractionState = rememberUpdatedState(interaction)
    val bodyIsInsufficientSpace = state.body is ContextInspectionHoverBodyState.InsufficientSpace

    val positionProvider = remember(maxContentColumns, maxContentRows) {
        ContextInspectionLeftPopupPositionProvider(maxContentColumns, maxContentRows)
    }
    val contentCache = remember {
        HoverPopupContentCache { popupWidth, popupHeight, insufficientSpace ->
            {
                ContextInspectionTuiHoverPopupContent(
                    popupWidth = popupWidth,
                    popupHeight = popupHeight,
                    insufficientSpace = insufficientSpace,
                    interactionState = latestInteractionState,
                    stateState = latestStateState,
                    actionsState = latestActionsState,
                    colorsState = latestColorsState,
                )
            }
        }
    }

    TuiPopup(
        anchor = anchor,
        onDismissRequest = null,
        positionProvider = positionProvider,
        modifier = Modifier
            .drawBehind {
                if (width > 0 && height > 0) {
                    drawRect(char = ' ', background = colors.surfaceContainer, textStyle = TextStyle.Empty)
                }
            }
            .background(colors.surfaceContainer)
            .onPointerHover(
                onPointerEnter = { latestActionsState.value.onPopupHoverChanged(true) },
                onPointerExit = { latestActionsState.value.onPopupHoverChanged(false) },
            ),
    ) {
        SubcomposeLayout { constraints ->
            val maxW = if (constraints.hasBoundedWidth) constraints.maxWidth.coerceAtLeast(0) else 0
            val maxH = if (constraints.hasBoundedHeight) constraints.maxHeight.coerceAtLeast(0) else 0
            if (maxW <= 0 || maxH <= 0) {
                layout(0, 0) {}
            } else {
                val insufficientSpace = maxW < ContextInspectionUiSpec.TuiPopupMinWidthCols ||
                    maxH < ContextInspectionUiSpec.TuiPopupMinHeightRows ||
                    bodyIsInsufficientSpace
                val targetWidth = if (insufficientSpace) {
                    minOf(maxW, ContextInspectionUiSpec.InsufficientHoverSpaceLabel.terminalCellWidth()).coerceAtLeast(1)
                } else {
                    maxW
                }
                val targetHeight = if (insufficientSpace) 1 else maxH
                val placeable = subcompose(
                    slotId = ContextInspectionHoverPopupSlot,
                    content = contentCache.contentFor(targetWidth, targetHeight, insufficientSpace),
                ).single().measure(
                    Constraints(
                        minWidth = targetWidth,
                        maxWidth = targetWidth,
                        minHeight = targetHeight,
                        maxHeight = targetHeight,
                    ),
                )
                layout(placeable.width, placeable.height) {
                    placeable.place(0, 0)
                }
            }
        }
    }
}

@Composable
private fun ContextInspectionTuiHoverPopupContent(
    popupWidth: Int,
    popupHeight: Int,
    insufficientSpace: Boolean,
    interactionState: State<ContextInspectionHoverInteraction>,
    stateState: State<ContextInspectionHoverPopupState>,
    actionsState: State<ContextInspectionHoverPopupActions>,
    colorsState: State<TuiColorScheme>,
) {
    val colors = colorsState.value
    if (insufficientSpace) {
        // Space < 24x4: show compact left-side notice without reporting mounted body readiness.
        Box(
            modifier = Modifier
                .width(popupWidth)
                .height(1)
                .background(colors.surfaceContainerHigh)
                .onPointerEvent { event ->
                    event.type == MouseEvent.Type.Press && isWheelButton(event.button)
                },
        ) {
            EllipsizedText(
                value = ContextInspectionUiSpec.InsufficientHoverSpaceLabel,
                modifier = Modifier.width(popupWidth).height(1),
                color = colors.onSurfaceVariant,
                textStyle = TextStyle.Dim,
            )
        }
        return
    }

    val interaction = interactionState.value
    val state = stateState.value
    val actions = actionsState.value

    // Report exact mount/unmount receipt only when the full >= 24x4 left-anchored popup is mounted.
    DisposableEffect(interaction) {
        actionsState.value.onPopupMountChanged(true)
        onDispose { actionsState.value.onPopupMountChanged(false) }
    }

    val showSubheader = popupHeight >= 4
    val showFooter = popupHeight >= 3
    val bodyRows = (popupHeight - 1 - (if (showSubheader) 1 else 0) - (if (showFooter) 1 else 0)).coerceAtLeast(1)

    val bodyText = when (val body = state.body) {
        ContextInspectionHoverBodyState.Loading -> "Loading content..."
        is ContextInspectionHoverBodyState.TextBlock -> body.text
        is ContextInspectionHoverBodyState.LocalTemplate -> body.text
        ContextInspectionHoverBodyState.IdentityMarker -> {
            val disclosure = state.disclosureNote?.takeIf(String::isNotBlank)
            val subtitle = state.subtitle?.takeIf(String::isNotBlank)
            if (disclosure != null) {
                if (subtitle != null) "Selected target: $subtitle\n$disclosure" else disclosure
            } else {
                "Target identity marker only (0 estimated tokens)."
            }
        }
        is ContextInspectionHoverBodyState.Restricted -> body.explanation
        is ContextInspectionHoverBodyState.Media -> body.explanation
        ContextInspectionHoverBodyState.Unknown -> "Opaque unknown history entry (content unavailable)."
        ContextInspectionHoverBodyState.InsufficientSpace -> ContextInspectionUiSpec.InsufficientHoverSpaceLabel
        ContextInspectionHoverBodyState.SnapshotUnavailable ->
            "Current workspace snapshot expired. Use ${ContextInspectionUiSpec.RefreshCurrentSourcesLabel} to scan again."
        ContextInspectionHoverBodyState.SourceUnavailable ->
            "Authorized workspace source is currently unavailable."
        ContextInspectionHoverBodyState.LoadFailed -> "Failed to load content."
    }
    val bodyLines = remember(bodyText, popupWidth) {
        if (bodyText.isEmpty()) listOf("") else bodyText.wrapToTerminalWidth(popupWidth)
    }
    val activeBlock = when (val body = state.body) {
        is ContextInspectionHoverBodyState.TextBlock -> body.block
        is ContextInspectionHoverBodyState.LocalTemplate -> body.block
        else -> null
    }
    val listState = remember(state.target.targetKey, state.target.currentEntryIndex, activeBlock) {
        LazyListState()
    }
    LaunchedEffect(state.target.targetKey, state.target.currentEntryIndex, activeBlock, state.alignToBottomOnOpen) {
        if (state.alignToBottomOnOpen) {
            listState.requestScrollToEnd()
        } else {
            listState.requestScrollToStart()
        }
    }

    val isErrorBody = state.body is ContextInspectionHoverBodyState.LoadFailed ||
        state.body is ContextInspectionHoverBodyState.SnapshotUnavailable ||
        state.body is ContextInspectionHoverBodyState.SourceUnavailable
    val isDimBody = state.body is ContextInspectionHoverBodyState.Loading ||
        state.body is ContextInspectionHoverBodyState.IdentityMarker ||
        state.body is ContextInspectionHoverBodyState.Restricted ||
        state.body is ContextInspectionHoverBodyState.Media ||
        state.body is ContextInspectionHoverBodyState.Unknown

    // Single natural-scroll path inside popup: scroll body first, step block/item at edge, consume all wheel events.
    Column(
        modifier = Modifier
            .width(popupWidth)
            .height(popupHeight)
            .background(colors.surfaceContainer)
            .onPointerEvent { event ->
                if (event.type != MouseEvent.Type.Press || !isWheelButton(event.button)) {
                    return@onPointerEvent false
                }
                val delta = when (event.button) {
                    MouseEvent.Button.WheelUp -> -3
                    MouseEvent.Button.WheelDown -> 3
                    else -> return@onPointerEvent true
                }
                val current = stateState.value
                if (current.body is ContextInspectionHoverBodyState.Loading) {
                    return@onPointerEvent true
                }
                val consumed = listState.scrollBy(delta)
                if (consumed == 0) {
                    val forward = delta > 0
                    val currentActions = actionsState.value
                    when (val currentBody = current.body) {
                        is ContextInspectionHoverBodyState.TextBlock -> {
                            if (forward && currentBody.hasNextBlock) {
                                currentActions.onStepBlock(true)
                            } else if (!forward && currentBody.hasPreviousBlock) {
                                currentActions.onStepBlock(false)
                            } else if (current.target.rangeCount > 1) {
                                currentActions.onStepItemInRange(forward)
                            }
                        }

                        is ContextInspectionHoverBodyState.LocalTemplate -> {
                            if (forward && currentBody.hasNextBlock) {
                                currentActions.onStepBlock(true)
                            } else if (!forward && currentBody.hasPreviousBlock) {
                                currentActions.onStepBlock(false)
                            } else if (current.target.rangeCount > 1) {
                                currentActions.onStepItemInRange(forward)
                            }
                        }

                        else -> {
                            if (current.target.rangeCount > 1) {
                                currentActions.onStepItemInRange(forward)
                            }
                        }
                    }
                }
                true
            },
    ) {
        // Header row (fixed): title + ordinal.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(1)
                .background(colors.surfaceContainerHigh),
        ) {
            val ordinal = state.ordinalLabel
            val titleMaxCols = (popupWidth - ordinal.terminalCellWidth() - 1).coerceAtLeast(1)
            EllipsizedText(
                value = state.target.title.ellipsizeToTerminalWidth(titleMaxCols),
                modifier = Modifier.weight(1f),
                color = colors.onSurface,
                textStyle = TextStyle.Bold,
            )
            if (ordinal.isNotBlank()) {
                Spacer(Modifier.width(1))
                Text(
                    value = ordinal,
                    color = colors.onSurfaceVariant,
                    textStyle = TextStyle.Dim,
                )
            }
        }

        // Subheader row (fixed): metric + optional subtitle + provenance.
        if (showSubheader) {
            val extraSubtitle = state.subtitle
                ?.takeIf { it.isNotBlank() && !state.provenanceLabel.contains(it) }
            val subheader = listOfNotNull(
                state.metricLabel.takeIf(String::isNotBlank),
                extraSubtitle,
                state.provenanceLabel.takeIf(String::isNotBlank),
            ).joinToString(" · ")
            EllipsizedText(
                value = subheader,
                modifier = Modifier.fillMaxWidth().height(1).background(colors.surfaceContainer),
                color = colors.onSurfaceVariant,
                textStyle = TextStyle.Dim,
            )
        }

        // Body pane (fixed height): wraps original text verbatim without translation.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(bodyRows)
                .background(colors.surfaceContainer),
        ) {
            val bodyColor = when {
                isErrorBody -> colors.error
                isDimBody -> colors.onSurfaceVariant
                else -> colors.onSurface
            }
            val bodyStyle = if (isDimBody) TextStyle.Dim else TextStyle.Empty
            val showRetryButton = state.body is ContextInspectionHoverBodyState.LoadFailed && actions.onRetryBody != null
            Column(Modifier.fillMaxSize()) {
                if (showRetryButton && actions.onRetryBody != null) {
                    TuiButton(
                        label = ContextInspectionUiSpec.RetryLabel,
                        color = colors.error,
                        onClick = { actionsState.value.onRetryBody?.invoke() },
                    )
                }
                val listHeight = (bodyRows - if (showRetryButton) 1 else 0).coerceAtLeast(0)
                if (listHeight > 0) {
                    LazyColumn(
                        modifier = Modifier.width(popupWidth).height(listHeight),
                        state = listState,
                        userScrollEnabled = false,
                    ) {
                        items(bodyLines) { line ->
                            Text(
                                value = line.ifEmpty { " " },
                                color = bodyColor,
                                textStyle = bodyStyle,
                            )
                        }
                    }
                }
            }
        }

        // Footer row (fixed): block/range scroll hint + optional disclosure note.
        if (showFooter) {
            val footerDisclosure = state.disclosureNote
                ?.takeIf { it.isNotBlank() && state.body !is ContextInspectionHoverBodyState.IdentityMarker }
            val footerText = listOfNotNull(
                state.footerHintLabel?.takeIf(String::isNotBlank),
                footerDisclosure,
            ).joinToString(" · ")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1)
                    .background(colors.surfaceContainerHigh),
            ) {
                EllipsizedText(
                    value = footerText,
                    modifier = Modifier.fillMaxWidth(),
                    color = colors.onSurfaceVariant,
                    textStyle = TextStyle.Dim,
                )
            }
        }
    }
}

private class HoverPopupContentCache(
    private val createContent: (popupWidth: Int, popupHeight: Int, insufficientSpace: Boolean) -> (@Composable () -> Unit),
) {
    private var cachedWidth: Int = -1
    private var cachedHeight: Int = -1
    private var cachedInsufficientSpace: Boolean = false
    private var cachedContent: (@Composable () -> Unit)? = null

    fun contentFor(
        popupWidth: Int,
        popupHeight: Int,
        insufficientSpace: Boolean,
    ): @Composable () -> Unit {
        val existing = cachedContent
        if (
            existing != null &&
            cachedWidth == popupWidth &&
            cachedHeight == popupHeight &&
            cachedInsufficientSpace == insufficientSpace
        ) {
            return existing
        }
        return createContent(popupWidth, popupHeight, insufficientSpace).also {
            cachedWidth = popupWidth
            cachedHeight = popupHeight
            cachedInsufficientSpace = insufficientSpace
            cachedContent = it
        }
    }
}

private data object ContextInspectionHoverPopupSlot

/**
 * Strictly left-of-axis popup position provider: preserves a 1-column gap to the left of the axis,
 * enforces bounded width/height, and never flips to the right or overlaps the axis.
 */
private class ContextInspectionLeftPopupPositionProvider(
    private val maxContentColumns: Int,
    private val maxContentRows: Int,
) : TuiPopupPositionProvider {
    override fun calculateMaximumSize(
        anchorBounds: TuiPopupAnchorBounds,
        surfaceSize: IntSize,
    ): IntSize {
        val metrics = resolveContextInspectionTuiPopupMetrics(
            anchorBounds = anchorBounds,
            surfaceSize = surfaceSize,
            maxContentColumns = maxContentColumns,
            maxContentRows = maxContentRows,
        )
        return IntSize(metrics.width, metrics.height)
    }

    override fun calculatePosition(
        anchorBounds: TuiPopupAnchorBounds,
        surfaceSize: IntSize,
        popupContentSize: IntSize,
    ): IntOffset {
        val leftX = (anchorBounds.position.x - ContextInspectionUiSpec.TuiPopupGapCols - popupContentSize.width)
            .coerceAtLeast(0)
        val maxY = (surfaceSize.height - popupContentSize.height).coerceAtLeast(0)
        val minY = SidebarHoverPopupTopRow.coerceAtMost(maxY)
        val y = anchorBounds.position.y.coerceIn(minY, maxY)
        return IntOffset(x = leftX, y = y)
    }
}

@Stable
private class TuiAxisInteractionState {
    var isDragging: Boolean = false
    var dragLastRow: Int = 0
    var hoverSurface: ContextAxisHoverSurface? = null
    var lastReportedLayoutToken: Any? = null
}

private fun isWheelButton(button: MouseEvent.Button): Boolean = when (button) {
    MouseEvent.Button.WheelUp,
    MouseEvent.Button.WheelDown,
    MouseEvent.Button.WheelLeft,
    MouseEvent.Button.WheelRight,
    -> true
    else -> false
}

private fun contextAxisPaletteColor(
    paletteKey: ContextAxisPaletteKey,
    colors: TuiColorScheme,
    isLightTheme: Boolean,
): Color = when (paletteKey) {
    ContextAxisPaletteKey.PrefixSaved -> if (isLightTheme) Color(122, 74, 0) else Color(240, 184, 96)
    ContextAxisPaletteKey.PrefixTemplate -> colors.outline
    ContextAxisPaletteKey.PrefixIdentity -> colors.onSurfaceVariant
    ContextAxisPaletteKey.PrefixCurrentSource -> if (isLightTheme) Color(0, 118, 128) else Color(102, 212, 224)
    ContextAxisPaletteKey.InputEvent -> if (isLightTheme) Color(32, 98, 178) else Color(122, 184, 255)
    ContextAxisPaletteKey.Model -> if (isLightTheme) Color(116, 62, 168) else Color(196, 152, 248)
    ContextAxisPaletteKey.ToolCall -> colors.warning
    ContextAxisPaletteKey.ToolResult -> colors.success
    ContextAxisPaletteKey.OtherTool -> if (isLightTheme) Color(164, 72, 108) else Color(238, 146, 184)
    ContextAxisPaletteKey.CheckpointArtifact -> colors.primary
}

private const val MaxTuiHoverPopupCols: Int = 72
private const val MaxTuiHoverPopupRows: Int = 18
