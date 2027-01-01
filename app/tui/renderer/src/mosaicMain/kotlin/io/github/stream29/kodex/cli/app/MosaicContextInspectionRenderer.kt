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
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.focus.FocusState
import com.jakewharton.mosaic.focus.focusRequester
import com.jakewharton.mosaic.focus.focusable
import com.jakewharton.mosaic.focus.onFocusChanged
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.drawBehind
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
import io.github.stream29.kodex.app.tui.components.TuiButton
import io.github.stream29.kodex.app.tui.components.TuiColorScheme
import io.github.stream29.kodex.app.tui.components.TuiPopup
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchorBounds
import io.github.stream29.kodex.app.tui.components.TuiPopupPositionProvider
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.ellipsizeToTerminalWidth
import io.github.stream29.kodex.app.tui.components.items
import io.github.stream29.kodex.app.tui.components.rememberTuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.tuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.wrapToTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.takeFirstFittingTerminalWidth
import io.github.stream29.kodex.utils.terminaltext.terminalCellSegments
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlin.math.abs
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
        val isBlocked = state.isInteractionBlocked
        val effectiveSupportsHover = state.supportsHover && pointerCapability.hasObservedRealMotion && !isBlocked

        var lastAxisActionMark by remember { mutableStateOf<TimeMark?>(null) }
        fun dismissHoverAfterUserAxisAction() {
            lastAxisActionMark = TimeSource.Monotonic.markNow()
            latestActions.onDismissHover()
        }

        // Layout resize resets the quiet window without marking a system hover dismissal as user resume (§1, §3).
        LaunchedEffect(columns, rows, popupBudgetColumns, popupBudgetRows) {
            lastAxisActionMark = TimeSource.Monotonic.markNow()
        }
        DisposableEffect(Unit) {
            onDispose {
                latestActions.onAxisPlacementChanged(null)
            }
        }

        val status = state.status
        val snapshot = state.snapshot
        val legend = state.legend
        val sourcesNotice = legend.sourcesNotice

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
            if (status != null && (snapshot == null || status.clearsAxisState)) {
                ContextInspectionStatusBody(
                    status = status,
                    onRetry = if (isBlocked) null else actions.onRetryAxis,
                    columns = columns,
                    rows = rows,
                )
                return@Column
            }

            if (snapshot == null) {
                return@Column
            }

            // When only 1 row is available in TUI, give it directly to the axis track (§6).
            val showLegendRow = rows >= 2
            var remainingRows = rows - if (showLegendRow) 1 else 0

            val inlineAxisStatus = status?.takeIf { !it.clearsAxisState }
            val visibleInlineStatus = if (inlineAxisStatus != null && remainingRows >= 2) {
                remainingRows -= 1
                inlineAxisStatus
            } else {
                null
            }
            val visibleSourcesNotice = if (sourcesNotice != null && remainingRows >= 2) {
                remainingRows -= 1
                sourcesNotice
            } else {
                null
            }

            if (showLegendRow) {
                val effectiveStructureOnly = legend.structureOnlyLabel
                    ?: if (!pointerCapability.hasObservedRealMotion) ContextInspectionUiSpec.StructureOnlyNoticeLabel else null
                val pendingTag = when {
                    legend.isReadingPaused && legend.hasPendingUpdate -> "Update paused"
                    legend.hasPendingUpdate && inlineAxisStatus == null -> "Update pending"
                    else -> null
                }
                val foldedInlineStatus = if (visibleInlineStatus == null) inlineAxisStatus?.message else null
                val foldedSourcesTag = if (visibleSourcesNotice == null) sourcesNotice?.label else null
                val legendLine = listOfNotNull(
                    legend.meterUnitLabel.takeIf(String::isNotBlank),
                    legend.partialHistoryLabel?.takeIf(String::isNotBlank),
                    legend.runnerNoticeLabel?.takeIf(String::isNotBlank),
                    effectiveStructureOnly?.takeIf(String::isNotBlank),
                    pendingTag,
                    foldedInlineStatus?.takeIf(String::isNotBlank),
                    foldedSourcesTag?.takeIf(String::isNotBlank),
                ).joinToString("  ")

                val tightRetryAction: (() -> Unit)? = when {
                    isBlocked -> null
                    visibleInlineStatus == null && inlineAxisStatus?.canRetry == true && actions.onRetryAxis != null ->
                        actions.onRetryAxis
                    visibleSourcesNotice == null && sourcesNotice?.canRetry == true && actions.onRetryCurrentSources != null ->
                        actions.onRetryCurrentSources
                    else -> null
                }
                Row(Modifier.fillMaxWidth().height(1)) {
                    EllipsizedText(
                        value = legendLine,
                        modifier = Modifier.weight(1f),
                        color = colors.onSurfaceVariant,
                        textStyle = TextStyle.Dim,
                    )
                    if (tightRetryAction != null) {
                        Spacer(Modifier.width(1))
                        TuiButton(
                            label = ContextInspectionUiSpec.RetryLabel,
                            color = colors.error,
                            onClick = {
                                dismissHoverAfterUserAxisAction()
                                tightRetryAction()
                            },
                        )
                    }
                }
            }

            if (visibleInlineStatus != null) {
                val statusColor = if (visibleInlineStatus.isError) colors.error else colors.onSurfaceVariant
                Row(Modifier.fillMaxWidth().height(1)) {
                    EllipsizedText(
                        value = visibleInlineStatus.message,
                        modifier = Modifier.weight(1f),
                        color = statusColor,
                        textStyle = TextStyle.Dim,
                    )
                    if (visibleInlineStatus.canRetry && actions.onRetryAxis != null && !isBlocked) {
                        Spacer(Modifier.width(1))
                        TuiButton(
                            label = ContextInspectionUiSpec.RetryLabel,
                            color = statusColor,
                            onClick = {
                                dismissHoverAfterUserAxisAction()
                                latestActions.onRetryAxis?.invoke()
                            },
                        )
                    }
                }
            }

            if (visibleSourcesNotice != null) {
                val noticeColor = if (visibleSourcesNotice.isError) colors.error else colors.onSurfaceVariant
                val noticeText = buildList {
                    if (visibleSourcesNotice.label.isNotBlank()) add(visibleSourcesNotice.label)
                    visibleSourcesNotice.detailMessages.firstOrNull { it.isNotBlank() }?.let(::add)
                }.joinToString("  ")
                Row(Modifier.fillMaxWidth().height(1)) {
                    EllipsizedText(
                        value = noticeText,
                        modifier = Modifier.weight(1f),
                        color = noticeColor,
                        textStyle = TextStyle.Dim,
                    )
                    if (visibleSourcesNotice.canRetry && actions.onRetryCurrentSources != null && !isBlocked) {
                        Spacer(Modifier.width(1))
                        TuiButton(
                            label = ContextInspectionUiSpec.RetryLabel,
                            color = noticeColor,
                            onClick = {
                                dismissHoverAfterUserAxisAction()
                                latestActions.onRetryCurrentSources?.invoke()
                            },
                        )
                    }
                }
            }

            val axisRows = remainingRows.coerceAtLeast(0)
            if (axisRows > 0) {
                val resolvedAnchor = axisAnchor ?: rememberTuiPopupAnchor()
                ContextInspectionAxisTrack(
                    snapshot = snapshot,
                    viewport = state.viewport,
                    activeHoveredEntryIndex = state.activeHoveredEntryIndex,
                    supportsHover = effectiveSupportsHover,
                    isInteractionBlocked = isBlocked,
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
                    onUserAxisAction = ::dismissHoverAfterUserAxisAction,
                    actions = latestActions,
                )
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
    isInteractionBlocked: Boolean,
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
    onUserAxisAction: () -> Unit,
    actions: ContextInspectionPanelActions,
) {
    val colors = TuiTheme.colorScheme
    val latestViewport by rememberUpdatedState(viewport)
    val latestSupportsHover by rememberUpdatedState(supportsHover)
    val latestInteractionBlocked by rememberUpdatedState(isInteractionBlocked)
    val latestTerminalFocused by rememberUpdatedState(terminalFocused)
    val latestActions by rememberUpdatedState(actions)
    val latestOnUserAxisAction by rememberUpdatedState(onUserAxisAction)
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
    val formattedSideLabels = remember(sideLabelProjection.labels, labelCols) {
        if (labelCols <= 0 || sideLabelProjection.labels.isEmpty()) {
            emptyList()
        } else {
            sideLabelProjection.labels.map { label ->
                formatContextAxisSideLabelForWidth(label, labelCols)
            }
        }
    }
    val alignedShareColWidth = remember(formattedSideLabels) {
        formattedSideLabels.maxOfOrNull { it.shareText?.terminalCellWidth() ?: 0 } ?: 0
    }

    val latestBandProjection by rememberUpdatedState(bandProjection)
    val latestSideLabelProjection by rememberUpdatedState(sideLabelProjection)

    val axisState = remember { TuiAxisInteractionState() }
    val axisFocusRequester = remember { FocusRequester() }
    var axisFocused by remember { mutableStateOf(false) }
    var placedBounds by remember(anchor) { mutableStateOf<TuiPopupAnchorBounds?>(null) }

    fun endActiveDragGesture(userInitiated: Boolean) {
        if (axisState.isDragging) {
            axisState.isDragging = false
            latestActions.onGestureActiveChanged(false, userInitiated)
        }
    }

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

    // Clear active drag and local hover surface on occlusion or window blur without triggering active resume (§1).
    LaunchedEffect(isInteractionBlocked, terminalFocused) {
        if (isInteractionBlocked || !terminalFocused) {
            endActiveDragGesture(userInitiated = false)
            axisState.hoverSurface = null
        }
    }
    DisposableEffect(anchor) {
        publishPlacement(placedBounds, latestSurfaceSize, latestPopupBudgetColumns, latestPopupBudgetRows)
        onDispose {
            endActiveDragGesture(userInitiated = false)
            axisState.hoverSurface = null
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
            latestOnUserAxisAction()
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
            .focusRequester(axisFocusRequester)
            .onFocusChanged { state ->
                val focused = state == FocusState.Active
                axisFocused = focused
                if (!focused) {
                    endActiveDragGesture(userInitiated = false)
                }
            }
            .focusable(autoFocus = false)
            .onKeyEvent { event ->
                // Focused-axis-only zoom/Fit/pan (§4); no global shortcuts and no keyboard body-reading trigger.
                if (!axisFocused || latestInteractionBlocked) return@onKeyEvent false
                val command = resolveContextAxisKeyCommand(
                    character = event.key.singleOrNull(),
                    isEqualsKey = event.key == "=",
                    isPlusKey = event.key == "+",
                    isMinusKey = event.key == "-",
                    isZeroKey = event.key == "0",
                    isArrowUp = event.key == "ArrowUp",
                    isArrowDown = event.key == "ArrowDown",
                    isPageUp = event.key == "PageUp",
                    isPageDown = event.key == "PageDown",
                    ctrlPressed = event.ctrl,
                    metaPressed = false,
                    altPressed = event.alt,
                    shiftPressed = event.shift,
                    isImeComposing = false,
                ) ?: return@onKeyEvent false

                val currentViewport = latestViewport
                when (command) {
                    ContextAxisKeyCommand.ZoomIn -> {
                        val step = applyContextAxisKeyCommand(currentViewport, command)
                        if (step.changed) {
                            axisState.hoverSurface = null
                            latestOnUserAxisAction()
                            latestActions.onZoomStep(true)
                        }
                        step.consumed
                    }

                    ContextAxisKeyCommand.ZoomOut -> {
                        val step = applyContextAxisKeyCommand(currentViewport, command)
                        if (step.changed) {
                            axisState.hoverSurface = null
                            latestOnUserAxisAction()
                            latestActions.onZoomStep(false)
                        }
                        step.consumed
                    }

                    ContextAxisKeyCommand.ResetFit -> {
                        axisState.hoverSurface = null
                        latestOnUserAxisAction()
                        latestActions.onResetFit()
                        true
                    }

                    ContextAxisKeyCommand.PanUp,
                    ContextAxisKeyCommand.PanDown,
                    ContextAxisKeyCommand.PageUp,
                    ContextAxisKeyCommand.PageDown,
                    -> {
                        if (currentViewport.isFit || rows <= 0) return@onKeyEvent false
                        val lineStep = min(3, rows).toDouble() / rows.toDouble()
                        val step = applyContextAxisKeyCommand(
                            viewport = currentViewport,
                            command = command,
                            lineStepFraction = lineStep,
                            pageStepFraction = 1.0,
                        )
                        applyViewportStep(step)
                    }
                }
            }
            .onPointerHover(
                // Layout-replayed Enter must never trigger hover on its own; only exit clears hover.
                onPointerEnter = {},
                onPointerExit = {
                    if (!latestInteractionBlocked) {
                        clearLocalHoverSurface()
                    } else {
                        axisState.hoverSurface = null
                    }
                },
            )
            .onPointerEvent { event ->
                if (latestInteractionBlocked) {
                    endActiveDragGesture(userInitiated = false)
                    return@onPointerEvent false
                }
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
                            if (event.shift || event.alt || event.ctrl) {
                                return@onPointerEvent false
                            }
                            // Primary click focuses the axis even in Fit without stealing focus on open (§4).
                            axisFocusRequester.requestFocus()
                            val currentViewport = latestViewport
                            if (!currentViewport.isFit && currentViewport.canZoomOrPan) {
                                axisState.isDragging = true
                                axisState.dragLastRow = event.position.y
                                axisState.hoverSurface = null
                                latestActions.onGestureActiveChanged(true, true)
                                latestOnUserAxisAction()
                            }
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
                        endActiveDragGesture(userInitiated = true)
                        latestOnUserAxisAction()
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
                            string = if (isHovered) "◆" else "▪",
                            foreground = if (isHovered) colors.primary else colors.onSurfaceVariant,
                            background = colors.surfaceContainer,
                            textStyle = if (isHovered) TextStyle.Bold else TextStyle.Empty,
                        )
                    }
                }

                // Draw leader connectors and 1-row hierarchical side labels with right-aligned token/share columns (§6).
                if (labelCols > 0) {
                    val labelStartCol = trackCols + leaderCols
                    if (sideLabelProjection.labels.isNotEmpty()) {
                        for (index in sideLabelProjection.labels.indices) {
                            val label = sideLabelProjection.labels[index]
                            val formatted = formattedSideLabels[index]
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

                            val rowBg = if (isHovered) colors.surfaceContainerHover else colors.surfaceContainer
                            if (isHovered) {
                                drawText(
                                    row = labelRow,
                                    column = labelStartCol,
                                    string = " ".repeat(labelCols),
                                    foreground = colors.primary,
                                    background = rowBg,
                                    textStyle = TextStyle.Empty,
                                )
                            }

                            val primaryFg = when {
                                isHovered -> colors.primary
                                label.isEmphasized -> colors.onSurface
                                label.isIndented -> colors.onSurfaceVariant
                                label.isPinned -> colors.onSurface
                                else -> colors.onSurfaceVariant
                            }
                            val primaryStyle = when {
                                isHovered || label.isEmphasized || label.isPinned -> TextStyle.Bold
                                else -> TextStyle.Empty
                            }
                            val tokenFg = when {
                                isHovered -> colors.primary
                                label.isEmphasized -> colors.onSurface
                                else -> colors.onSurfaceVariant
                            }
                            val tokenStyle = if (isHovered || label.isEmphasized) TextStyle.Bold else TextStyle.Empty
                            val shareFg = if (isHovered) colors.primary else colors.onSurfaceVariant
                            val shareStyle = if (isHovered) TextStyle.Bold else TextStyle.Dim

                            val shareText = formatted.shareText
                            val tokenText = formatted.tokenText
                            val shareWidth = shareText?.terminalCellWidth() ?: 0
                            val tokenWidth = tokenText?.terminalCellWidth() ?: 0
                            val primaryWidth = formatted.primaryText.terminalCellWidth()

                            var rightCursor = labelCols
                            var shareStartOffset = -1
                            var tokenStartOffset = -1

                            if (shareText != null && shareWidth > 0 && shareWidth + 3 <= rightCursor) {
                                val alignedSlot = if (
                                    alignedShareColWidth > shareWidth &&
                                    primaryWidth + (if (tokenWidth > 0) 2 + tokenWidth else 0) + 2 + alignedShareColWidth <= labelCols
                                ) {
                                    alignedShareColWidth
                                } else {
                                    shareWidth
                                }
                                shareStartOffset = labelCols - shareWidth
                                rightCursor = (labelCols - alignedSlot - 2).coerceAtLeast(1)
                            } else if (
                                shareText == null &&
                                label.shareText == null &&
                                alignedShareColWidth > 0 &&
                                tokenWidth > 0 &&
                                primaryWidth + 2 + tokenWidth + 2 + alignedShareColWidth <= labelCols
                            ) {
                                rightCursor = labelCols - alignedShareColWidth - 2
                            }

                            if (tokenText != null && tokenWidth > 0 && tokenWidth + 3 <= rightCursor) {
                                tokenStartOffset = rightCursor - tokenWidth
                                rightCursor = tokenStartOffset - 2
                            }

                            val primaryBudget = rightCursor.coerceAtLeast(1)
                            val primaryText = if (primaryWidth <= primaryBudget) {
                                formatted.primaryText
                            } else {
                                formatted.primaryText.ellipsizeToTerminalWidth(primaryBudget)
                            }

                            drawText(
                                row = labelRow,
                                column = labelStartCol,
                                string = primaryText,
                                foreground = primaryFg,
                                background = rowBg,
                                textStyle = primaryStyle,
                            )
                            if (tokenText != null && tokenStartOffset >= 0) {
                                drawText(
                                    row = labelRow,
                                    column = labelStartCol + tokenStartOffset,
                                    string = tokenText,
                                    foreground = tokenFg,
                                    background = rowBg,
                                    textStyle = tokenStyle,
                                )
                            }
                            if (shareText != null && shareStartOffset >= 0) {
                                drawText(
                                    row = labelRow,
                                    column = labelStartCol + shareStartOffset,
                                    string = shareText,
                                    foreground = shareFg,
                                    background = rowBg,
                                    textStyle = shareStyle,
                                )
                            }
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

    val showFooter = popupHeight >= 6 && !state.footerHintLabel.isNullOrBlank()
    val contentRows = (popupHeight - 1 - if (showFooter) 1 else 0).coerceAtLeast(1)

    // Key virtual scroll and wrap-start caches by stable blockIdentity (excluding entryIndex; §6.1).
    val contentIdentity: Any = state.blockIdentity ?: Pair(state.target.targetKey, state.body::class)
    val resolvedLineIndex = state.lineIndex ?: remember(contentIdentity, state.body) {
        buildContextBlockLineIndexOrNull(state.body)
    }

    val hasAccentBar = resolvedLineIndex != null &&
        state.bodyStyle != ContextInspectionHoverBodyStyle.Plain &&
        popupWidth >= 12
    val bodyTextWidth = (popupWidth - if (hasAccentBar) 2 else 0).coerceAtLeast(1)

    val metadataRows = remember(
        state.hierarchyPath,
        state.groupSummaryLabel,
        state.metricLabel,
        state.blockPositionLabel,
        state.provenanceLabel,
        state.readAtLabel,
        state.checkpointLabel,
        state.disclosureNote,
        state.bodyStyle,
        state.bodySectionHeader,
        popupWidth,
        contentRows,
    ) {
        buildTuiHoverMetadataRows(
            state = state,
            popupWidth = popupWidth,
            compactSpacing = contentRows < 6,
        )
    }

    val showRetryButton = state.canRetryBody && actions.onRetryBody != null
    val shortBodyRows = remember(
        resolvedLineIndex,
        state.body,
        state.disclosureNote,
        metadataRows,
        showRetryButton,
        popupWidth,
    ) {
        if (resolvedLineIndex != null) {
            emptyList()
        } else {
            buildTuiHoverShortFallbackRows(
                state = state,
                metadataRows = metadataRows,
                prioritizeBodyFirst = showRetryButton,
                popupWidth = popupWidth,
            )
        }
    }

    // Virtual visible-row cursor for arrived text blocks (§6.3): zero full-block pre-wrapping.
    var blockScrollAnchor by remember(contentIdentity, state.alignToBottomOnOpen) {
        mutableStateOf<TuiHoverScrollAnchor?>(null)
    }
    var shortScrollOffset by remember(contentIdentity, state.alignToBottomOnOpen) {
        mutableStateOf<Int?>(null)
    }
    val wrapCache = remember(contentIdentity, bodyTextWidth) {
        TuiBlockWrapStartsCache()
    }
    val virtualLayout = remember(metadataRows, resolvedLineIndex, bodyTextWidth, wrapCache) {
        resolvedLineIndex?.let { lineIndex ->
            TuiHoverBlockVirtualLayout(
                prefixRows = metadataRows,
                lineIndex = lineIndex,
                bodyWidth = bodyTextWidth,
                wrapCache = wrapCache,
            )
        }
    }
    val activeBlockStart = virtualLayout?.resolveAnchor(
        anchor = blockScrollAnchor,
        alignToBottom = state.alignToBottomOnOpen,
        viewportRows = contentRows,
    )

    val shortViewportRows = (contentRows - if (showRetryButton) 1 else 0).coerceAtLeast(1)
    val maxShortOffset = (shortBodyRows.size - shortViewportRows).coerceAtLeast(0)
    val clampedShortOffset = (
        shortScrollOffset ?: if (state.alignToBottomOnOpen && !showRetryButton) maxShortOffset else 0
        ).coerceIn(0, maxShortOffset)

    val latestVirtualLayout by rememberUpdatedState(virtualLayout)
    val latestActiveBlockStart by rememberUpdatedState(activeBlockStart)
    val latestContentRows by rememberUpdatedState(contentRows)
    val latestShortViewportRows by rememberUpdatedState(shortViewportRows)
    val latestShortRowCount by rememberUpdatedState(shortBodyRows.size)
    val latestClampedShortOffset by rememberUpdatedState(clampedShortOffset)

    fun stepBlockOrItemAtEdge(current: ContextInspectionHoverPopupState, forward: Boolean) {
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

    // Single natural-scroll path inside popup: scroll local cursor first, step block/item ONLY at edge (§6.3).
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
                val layout = latestVirtualLayout
                val currentStart = latestActiveBlockStart
                if (layout != null && currentStart != null) {
                    val next = layout.scroll(currentStart, delta, latestContentRows)
                    if (next != currentStart) {
                        blockScrollAnchor = layout.toAnchor(next)
                    } else {
                        stepBlockOrItemAtEdge(current, forward = delta > 0)
                    }
                } else {
                    val maxOffset = (latestShortRowCount - latestShortViewportRows).coerceAtLeast(0)
                    val cur = latestClampedShortOffset
                    val next = (cur + delta).coerceIn(0, maxOffset)
                    if (next != cur) {
                        shortScrollOffset = next
                    } else {
                        stepBlockOrItemAtEdge(current, forward = delta > 0)
                    }
                }
                true
            },
    ) {
        // Fixed first row only (§6): fixed current item name + #N ordinal, never renamed by toolCallFormat.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(1)
                .background(colors.surfaceContainerHigh),
        ) {
            val ordinal = state.ordinalLabel.orEmpty()
            val ordinalGap = if (ordinal.isNotBlank()) ordinal.terminalCellWidth() + 1 else 0
            val titleMaxCols = (popupWidth - ordinalGap).coerceAtLeast(1)
            EllipsizedText(
                value = state.title.ellipsizeToTerminalWidth(titleMaxCols),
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

        // Scrollable detail + body pane: metadata, section headers, and virtual visible rows share this area.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(contentRows)
                .background(colors.surfaceContainer),
        ) {
            if (virtualLayout != null && activeBlockStart != null) {
                val accentColor = hoverBodyAccentColor(state.bodyStyle, colors)
                val visible = virtualLayout.visibleRows(activeBlockStart, contentRows)
                for (row in visible) {
                    RenderTuiHoverRow(
                        row = row,
                        popupWidth = popupWidth,
                        hasAccentBar = hasAccentBar,
                        accentColor = accentColor,
                        colors = colors,
                    )
                }
            } else {
                if (showRetryButton && actions.onRetryBody != null) {
                    Row(Modifier.fillMaxWidth().height(1)) {
                        TuiButton(
                            label = ContextInspectionUiSpec.RetryLabel,
                            color = colors.error,
                            onClick = { actionsState.value.onRetryBody?.invoke() },
                        )
                    }
                }
                val visibleShortRows = shortBodyRows.drop(clampedShortOffset).take(shortViewportRows)
                for (row in visibleShortRows) {
                    RenderTuiHoverRow(
                        row = row,
                        popupWidth = popupWidth,
                        hasAccentBar = false,
                        accentColor = colors.onSurface,
                        colors = colors,
                    )
                }
            }
        }

        if (showFooter) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1)
                    .background(colors.surfaceContainerHigh),
            ) {
                EllipsizedText(
                    value = state.footerHintLabel.orEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                    color = colors.onSurfaceVariant,
                    textStyle = TextStyle.Dim,
                )
            }
        }
    }
}

@Composable
private fun RenderTuiHoverRow(
    row: TuiHoverRenderedRow,
    popupWidth: Int,
    hasAccentBar: Boolean,
    accentColor: Color,
    colors: TuiColorScheme,
) {
    when (row) {
        TuiHoverRenderedRow.Blank -> Text(
            value = " ",
            color = colors.onSurface,
        )

        is TuiHoverRenderedRow.MetaDim -> Text(
            value = row.text.ifEmpty { " " },
            color = colors.onSurfaceVariant,
            textStyle = TextStyle.Dim,
        )

        is TuiHoverRenderedRow.MetaPrimary -> Text(
            value = row.text.ifEmpty { " " },
            color = colors.onSurface,
            textStyle = TextStyle.Bold,
        )

        is TuiHoverRenderedRow.SectionHeader -> Text(
            value = row.label.ellipsizeToTerminalWidth(popupWidth),
            color = hoverBodyAccentColor(row.style, colors),
            textStyle = TextStyle.Bold,
        )

        is TuiHoverRenderedRow.BodyLine -> {
            if (hasAccentBar) {
                Row(Modifier.width(popupWidth).height(1)) {
                    Text(
                        value = "│ ",
                        color = accentColor,
                        textStyle = TextStyle.Bold,
                    )
                    Text(
                        value = row.text.ifEmpty { " " },
                        color = colors.onSurface,
                    )
                }
            } else {
                Text(
                    value = row.text.ifEmpty { " " },
                    color = colors.onSurface,
                )
            }
        }

        is TuiHoverRenderedRow.ErrorLine -> Text(
            value = row.text.ifEmpty { " " },
            color = colors.error,
        )
    }
}

private sealed interface TuiHoverRenderedRow {
    data object Blank : TuiHoverRenderedRow
    data class MetaDim(val text: String) : TuiHoverRenderedRow
    data class MetaPrimary(val text: String) : TuiHoverRenderedRow
    data class SectionHeader(val label: String, val style: ContextInspectionHoverBodyStyle) : TuiHoverRenderedRow
    data class BodyLine(val text: String) : TuiHoverRenderedRow
    data class ErrorLine(val text: String) : TuiHoverRenderedRow
}

private fun buildTuiHoverMetadataRows(
    state: ContextInspectionHoverPopupState,
    popupWidth: Int,
    compactSpacing: Boolean,
): List<TuiHoverRenderedRow> {
    val safeWidth = popupWidth.coerceAtLeast(1)
    return buildList {
        state.hierarchyPath?.takeIf(String::isNotBlank)?.let { path ->
            path.wrapToTerminalWidth(safeWidth).forEach { add(TuiHoverRenderedRow.MetaDim(it)) }
        }
        state.groupSummaryLabel?.takeIf(String::isNotBlank)?.let { summary ->
            summary.wrapToTerminalWidth(safeWidth).forEach { add(TuiHoverRenderedRow.MetaPrimary(it)) }
        }
        val metricAndBlock = listOfNotNull(
            state.metricLabel.takeIf(String::isNotBlank),
            state.blockPositionLabel?.takeIf(String::isNotBlank),
        ).joinToString("   ")
        if (metricAndBlock.isNotBlank()) {
            metricAndBlock.wrapToTerminalWidth(safeWidth).forEach { add(TuiHoverRenderedRow.MetaDim(it)) }
        }
        val provenanceAndReadAt = listOfNotNull(
            state.provenanceLabel.takeIf(String::isNotBlank),
            state.readAtLabel?.takeIf(String::isNotBlank),
        ).joinToString("   ")
        if (provenanceAndReadAt.isNotBlank()) {
            provenanceAndReadAt.wrapToTerminalWidth(safeWidth).forEach { add(TuiHoverRenderedRow.MetaDim(it)) }
        }
        state.checkpointLabel?.takeIf(String::isNotBlank)?.let { checkpoint ->
            checkpoint.wrapToTerminalWidth(safeWidth).forEach { add(TuiHoverRenderedRow.MetaDim(it)) }
        }
        val extraDisclosure = state.disclosureNote
            ?.takeIf { it.isNotBlank() && state.body !is ContextInspectionHoverBodyState.IdentityMarker }
        if (extraDisclosure != null) {
            extraDisclosure.wrapToTerminalWidth(safeWidth).forEach { add(TuiHoverRenderedRow.MetaDim(it)) }
        }
        val sectionHeader = state.bodySectionHeader?.takeIf(String::isNotBlank)
        if (sectionHeader != null) {
            if (isNotEmpty() && !compactSpacing) {
                add(TuiHoverRenderedRow.Blank)
            }
            add(TuiHoverRenderedRow.SectionHeader(sectionHeader, state.bodyStyle))
        } else if (isNotEmpty() && !compactSpacing) {
            add(TuiHoverRenderedRow.Blank)
        }
    }
}

private fun buildTuiHoverShortFallbackRows(
    state: ContextInspectionHoverPopupState,
    metadataRows: List<TuiHoverRenderedRow>,
    prioritizeBodyFirst: Boolean,
    popupWidth: Int,
): List<TuiHoverRenderedRow> {
    val safeWidth = popupWidth.coerceAtLeast(1)
    val isError = state.body is ContextInspectionHoverBodyState.LoadFailed ||
        state.body is ContextInspectionHoverBodyState.SnapshotUnavailable ||
        state.body is ContextInspectionHoverBodyState.SourceUnavailable
    val message = when (val body = state.body) {
        ContextInspectionHoverBodyState.Loading -> "Loading content..."
        ContextInspectionHoverBodyState.IdentityMarker ->
            state.disclosureNote?.takeIf(String::isNotBlank)
                ?: "Target identity marker only (0 estimated tokens)."
        is ContextInspectionHoverBodyState.Restricted -> body.explanation
        is ContextInspectionHoverBodyState.Media -> body.explanation
        ContextInspectionHoverBodyState.Unknown -> "Opaque unknown history entry (content unavailable)."
        ContextInspectionHoverBodyState.InsufficientSpace -> ContextInspectionUiSpec.InsufficientHoverSpaceLabel
        ContextInspectionHoverBodyState.SnapshotUnavailable -> "Current workspace snapshot expired."
        ContextInspectionHoverBodyState.SourceUnavailable -> "Authorized workspace source is currently unavailable."
        ContextInspectionHoverBodyState.LoadFailed -> "Failed to load content."
        is ContextInspectionHoverBodyState.TextBlock,
        is ContextInspectionHoverBodyState.LocalTemplate,
        -> ""
    }
    val wrappedMessage = if (message.isEmpty()) {
        emptyList()
    } else {
        message.wrapToTerminalWidth(safeWidth).map { line ->
            if (isError) TuiHoverRenderedRow.ErrorLine(line) else TuiHoverRenderedRow.MetaDim(line)
        }
    }
    return if (prioritizeBodyFirst) {
        wrappedMessage + metadataRows
    } else {
        metadataRows + wrappedMessage
    }
}

private sealed interface TuiHoverVirtualRowPos : Comparable<TuiHoverVirtualRowPos> {
    data class Prefix(val rowIndex: Int) : TuiHoverVirtualRowPos
    data class Body(val logicalLine: Int, val wrapIndex: Int) : TuiHoverVirtualRowPos

    override fun compareTo(other: TuiHoverVirtualRowPos): Int = when (this) {
        is Prefix -> when (other) {
            is Prefix -> rowIndex.compareTo(other.rowIndex)
            is Body -> -1
        }

        is Body -> when (other) {
            is Prefix -> 1
            is Body -> {
                logicalLine.compareTo(other.logicalLine).let { cmp ->
                    if (cmp != 0) cmp else wrapIndex.compareTo(other.wrapIndex)
                }
            }
        }
    }
}

private sealed interface TuiHoverScrollAnchor {
    data class Prefix(val rowIndex: Int) : TuiHoverScrollAnchor
    data class Body(val logicalLine: Int, val charOffsetInLine: Int) : TuiHoverScrollAnchor
}

/**
 * Bounded per-window LRU cache of UTF-16 soft-wrap start offsets keyed by logical line index (§6.3).
 * Cleared automatically whenever block identity or available popup width changes.
 */
private class TuiBlockWrapStartsCache(
    private val maxEntries: Int = MaxCachedWrappedLogicalLines,
) {
    private val cache = LinkedHashMap<Int, IntArray>()

    fun get(logicalLine: Int): IntArray? {
        val existing = cache.remove(logicalLine) ?: return null
        cache[logicalLine] = existing
        return existing
    }

    fun put(logicalLine: Int, starts: IntArray) {
        cache.remove(logicalLine)
        if (cache.size >= maxEntries) {
            cache.remove(cache.keys.first())
        }
        cache[logicalLine] = starts
    }
}

/**
 * On-demand visible-row cursor over [ContextBlockLineIndex] adapted from `MosaicTerminalOutput`'s
 * bounded viewport algorithm without importing terminal output business models (§6.3).
 *
 * Computes soft-wrap start offsets via [terminalCellSegments] strictly for logical lines intersecting
 * the current viewport or crossed during a scroll step, never pre-wrapping the full text block.
 */
private class TuiHoverBlockVirtualLayout(
    private val prefixRows: List<TuiHoverRenderedRow>,
    private val lineIndex: ContextBlockLineIndex,
    bodyWidth: Int,
    private val wrapCache: TuiBlockWrapStartsCache,
) {
    private val safeWidth: Int = bodyWidth.coerceAtLeast(1)

    private fun wrapStarts(logicalLine: Int, knownLineText: String? = null): IntArray {
        wrapCache.get(logicalLine)?.let { return it }
        val text = knownLineText ?: lineIndex.lineText(logicalLine)
        val computed = computeLogicalLineWrapStarts(text, safeWidth)
        wrapCache.put(logicalLine, computed)
        return computed
    }

    private fun firstPosition(): TuiHoverVirtualRowPos =
        if (prefixRows.isNotEmpty()) TuiHoverVirtualRowPos.Prefix(0) else TuiHoverVirtualRowPos.Body(0, 0)

    private fun lastPosition(): TuiHoverVirtualRowPos {
        val lastLine = lineIndex.lastLineIndex
        val lastWraps = wrapStarts(lastLine)
        return TuiHoverVirtualRowPos.Body(lastLine, lastWraps.lastIndex)
    }

    private fun advance(position: TuiHoverVirtualRowPos, forward: Boolean): TuiHoverVirtualRowPos? = when (position) {
        is TuiHoverVirtualRowPos.Prefix -> {
            if (forward) {
                if (position.rowIndex + 1 < prefixRows.size) {
                    TuiHoverVirtualRowPos.Prefix(position.rowIndex + 1)
                } else {
                    TuiHoverVirtualRowPos.Body(0, 0)
                }
            } else {
                if (position.rowIndex > 0) TuiHoverVirtualRowPos.Prefix(position.rowIndex - 1) else null
            }
        }

        is TuiHoverVirtualRowPos.Body -> {
            if (forward) {
                val wraps = wrapStarts(position.logicalLine)
                if (position.wrapIndex + 1 < wraps.size) {
                    TuiHoverVirtualRowPos.Body(position.logicalLine, position.wrapIndex + 1)
                } else if (position.logicalLine + 1 < lineIndex.lineCount) {
                    TuiHoverVirtualRowPos.Body(position.logicalLine + 1, 0)
                } else {
                    null
                }
            } else {
                if (position.wrapIndex > 0) {
                    TuiHoverVirtualRowPos.Body(position.logicalLine, position.wrapIndex - 1)
                } else if (position.logicalLine > 0) {
                    val previousLine = position.logicalLine - 1
                    val previousWraps = wrapStarts(previousLine)
                    TuiHoverVirtualRowPos.Body(previousLine, previousWraps.lastIndex)
                } else if (prefixRows.isNotEmpty()) {
                    TuiHoverVirtualRowPos.Prefix(prefixRows.lastIndex)
                } else {
                    null
                }
            }
        }
    }

    /**
     * Checks in O([viewportRows]) whether [start] has enough following rows to fill the viewport
     * without ever inspecting or wrapping the far tail of the block (#11).
     */
    private fun hasFullViewportFrom(
        start: TuiHoverVirtualRowPos,
        viewportRows: Int,
    ): Boolean {
        var cursor = start
        repeat((viewportRows - 1).coerceAtLeast(0)) {
            cursor = advance(cursor, forward = true) ?: return false
        }
        return true
    }

    /**
     * Walks backward from the tail of the final logical line to fill [viewportRows];
     * shorter content automatically stops at [firstPosition] and stays top-aligned (§6.3).
     * Called ONLY when reverse bottom-alignment is requested or the local viewport reaches EOF.
     */
    private fun bottomAlignedStart(viewportRows: Int): TuiHoverVirtualRowPos {
        var edge = lastPosition()
        repeat((viewportRows - 1).coerceAtLeast(0)) {
            edge = advance(edge, forward = false) ?: return firstPosition()
        }
        return edge
    }

    fun resolveAnchor(
        anchor: TuiHoverScrollAnchor?,
        alignToBottom: Boolean,
        viewportRows: Int,
    ): TuiHoverVirtualRowPos {
        if (anchor == null) {
            return if (alignToBottom) bottomAlignedStart(viewportRows) else firstPosition()
        }
        val candidate = when (anchor) {
            is TuiHoverScrollAnchor.Prefix -> {
                if (prefixRows.isEmpty()) {
                    TuiHoverVirtualRowPos.Body(0, 0)
                } else {
                    TuiHoverVirtualRowPos.Prefix(anchor.rowIndex.coerceIn(0, prefixRows.lastIndex))
                }
            }

            is TuiHoverScrollAnchor.Body -> {
                val clampedLine = anchor.logicalLine.coerceIn(0, lineIndex.lastLineIndex)
                val wraps = wrapStarts(clampedLine)
                val wrapIdx = findWrapIndexAtOrBefore(wraps, anchor.charOffsetInLine)
                TuiHoverVirtualRowPos.Body(clampedLine, wrapIdx)
            }
        }
        // Only touch bottomAlignedStart when candidate is actually within viewportRows of EOF (#11).
        return if (hasFullViewportFrom(candidate, viewportRows)) candidate else bottomAlignedStart(viewportRows)
    }

    fun scroll(
        from: TuiHoverVirtualRowPos,
        delta: Int,
        viewportRows: Int,
    ): TuiHoverVirtualRowPos {
        if (delta == 0) return from
        if (delta < 0) {
            var target = from
            repeat(abs(delta)) {
                target = advance(target, forward = false) ?: return target
            }
            return target
        }
        val safeViewportRows = viewportRows.coerceAtLeast(1)
        // Advance viewport top and viewport bottom in lockstep so forward scrolling stays strictly
        // O(viewportRows + delta) and never pre-wraps the far end of a long block (#11).
        var tail = from
        var filled = 1
        while (filled < safeViewportRows) {
            val nextTail = advance(tail, forward = true) ?: break
            tail = nextTail
            filled++
        }
        if (filled < safeViewportRows) {
            return bottomAlignedStart(safeViewportRows)
        }
        var target = from
        repeat(delta) {
            val nextTail = advance(tail, forward = true) ?: return target
            val nextTarget = advance(target, forward = true) ?: return target
            tail = nextTail
            target = nextTarget
        }
        return target
    }

    fun toAnchor(position: TuiHoverVirtualRowPos): TuiHoverScrollAnchor = when (position) {
        is TuiHoverVirtualRowPos.Prefix -> TuiHoverScrollAnchor.Prefix(position.rowIndex)
        is TuiHoverVirtualRowPos.Body -> {
            val wraps = wrapStarts(position.logicalLine)
            val offset = wraps[position.wrapIndex.coerceIn(0, wraps.lastIndex)]
            TuiHoverScrollAnchor.Body(position.logicalLine, offset)
        }
    }

    fun visibleRows(
        from: TuiHoverVirtualRowPos,
        viewportRows: Int,
    ): List<TuiHoverRenderedRow> = buildList(viewportRows.coerceAtLeast(0)) {
        var position: TuiHoverVirtualRowPos? = from
        // Cache the current logical line's extracted string and wrap starts across consecutive
        // physical wrapped rows so a long logical line is never re-sliced per row (#11).
        var cachedLogicalLine = -1
        var cachedLineText = ""
        var cachedWraps: IntArray = SingleZeroWrapStart
        repeat(viewportRows.coerceAtLeast(0)) {
            val current = position ?: return@buildList
            when (current) {
                is TuiHoverVirtualRowPos.Prefix -> add(prefixRows[current.rowIndex])
                is TuiHoverVirtualRowPos.Body -> {
                    if (current.logicalLine != cachedLogicalLine) {
                        cachedLogicalLine = current.logicalLine
                        cachedLineText = lineIndex.lineText(current.logicalLine)
                        cachedWraps = wrapStarts(current.logicalLine, cachedLineText)
                    }
                    val startOffset = cachedWraps[current.wrapIndex]
                    val endOffset = if (current.wrapIndex + 1 < cachedWraps.size) {
                        cachedWraps[current.wrapIndex + 1]
                    } else {
                        cachedLineText.length
                    }
                    val rawSlice = if (startOffset == 0 && endOffset == cachedLineText.length) {
                        cachedLineText
                    } else {
                        cachedLineText.substring(startOffset, endOffset)
                    }
                    add(TuiHoverRenderedRow.BodyLine(rawSlice.takeFirstFittingTerminalWidth(safeWidth)))
                }
            }
            position = advance(current, forward = true)
        }
    }
}

private val SingleZeroWrapStart = intArrayOf(0)

private fun String.isPrintableAsciiLine(): Boolean = all { it in ' '..'~' }

private fun computeLogicalLineWrapStarts(
    lineText: String,
    safeWidth: Int,
): IntArray {
    if (lineText.isEmpty()) return SingleZeroWrapStart
    if (lineText.isPrintableAsciiLine()) {
        if (lineText.length <= safeWidth) return SingleZeroWrapStart
        val count = (lineText.length + safeWidth - 1) / safeWidth
        return IntArray(count) { it * safeWidth }
    }
    val offsets = ArrayList<Int>(4)
    offsets.add(0)
    var lineWidth = 0L
    val limit = safeWidth.toLong()
    for (segment in lineText.terminalCellSegments()) {
        val segmentWidth = segment.cellWidth
        if (segmentWidth > 0 && lineWidth > 0L && lineWidth + segmentWidth > limit) {
            offsets.add(segment.sourceStart)
            lineWidth = 0L
        }
        lineWidth += segmentWidth
    }
    return if (offsets.size == 1) SingleZeroWrapStart else offsets.toIntArray()
}

private fun findWrapIndexAtOrBefore(
    starts: IntArray,
    targetOffset: Int,
): Int {
    var low = 0
    var high = starts.lastIndex
    var best = 0
    while (low <= high) {
        val mid = (low + high) ushr 1
        if (starts[mid] <= targetOffset) {
            best = mid
            low = mid + 1
        } else {
            high = mid - 1
        }
    }
    return best
}

private fun hoverBodyAccentColor(
    style: ContextInspectionHoverBodyStyle,
    colors: TuiColorScheme,
): Color = when (style) {
    ContextInspectionHoverBodyStyle.Plain -> colors.onSurface
    ContextInspectionHoverBodyStyle.Script -> colors.warning
    ContextInspectionHoverBodyStyle.Patch -> colors.primary
    ContextInspectionHoverBodyStyle.ToolOutput -> colors.success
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
private const val MaxCachedWrappedLogicalLines: Int = 96
