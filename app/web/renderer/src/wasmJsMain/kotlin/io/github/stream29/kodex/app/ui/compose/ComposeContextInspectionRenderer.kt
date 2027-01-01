@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.cli.app.ContextAxisBandProjection
import io.github.stream29.kodex.cli.app.ContextAxisBandView
import io.github.stream29.kodex.cli.app.ContextAxisClusterColorShare
import io.github.stream29.kodex.cli.app.ContextAxisPaletteKey
import io.github.stream29.kodex.cli.app.ContextAxisParentGroupKind
import io.github.stream29.kodex.cli.app.ContextAxisSideLabelKind
import io.github.stream29.kodex.cli.app.ContextAxisSideLabelProjection
import io.github.stream29.kodex.cli.app.ContextAxisSideLabelView
import io.github.stream29.kodex.cli.app.ContextAxisSubclassKind
import io.github.stream29.kodex.cli.app.ContextAxisTrackHit
import io.github.stream29.kodex.cli.app.ContextAxisViewSnapshot
import io.github.stream29.kodex.cli.app.ContextAxisViewportState
import io.github.stream29.kodex.cli.app.ContextInspectionHoverInteraction
import io.github.stream29.kodex.cli.app.ContextInspectionHoverPopupActions
import io.github.stream29.kodex.cli.app.ContextInspectionHoverPopupState
import io.github.stream29.kodex.cli.app.ContextInspectionLegendState
import io.github.stream29.kodex.cli.app.ContextInspectionPanelActions
import io.github.stream29.kodex.cli.app.ContextInspectionPanelViewState
import io.github.stream29.kodex.cli.app.ContextInspectionRenderer
import io.github.stream29.kodex.cli.app.ContextInspectionStatusPresentation
import io.github.stream29.kodex.cli.app.ContextInspectionUiSpec
import io.github.stream29.kodex.cli.app.ContextWorkspaceSourcesNotice
import io.github.stream29.kodex.cli.app.LocalContextInspectionHostEnvironment
import io.github.stream29.kodex.cli.app.formatContextAxisSideLabelForWidth
import io.github.stream29.kodex.cli.app.hitTestContextAxisProjection
import io.github.stream29.kodex.cli.app.hitTestContextAxisSideLabels
import io.github.stream29.kodex.cli.app.layoutAxisSideLabels
import io.github.stream29.kodex.cli.app.projectAxisBands
import io.github.stream29.kodex.frontend.component.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import kotlin.math.roundToInt
import kotlinx.browser.window
import org.w3c.dom.events.Event

private const val MinInlineAxisHeightDp: Int = 96
private const val FallbackScrollableAxisHeightDp: Int = 160
private const val TrackColumnWidthDp: Int = 36
private const val NotchGutterWidthDp: Int = 10
private const val LeaderColumnWidthDp: Int = 16

/**
 * Provides the currently selected Open [AgentViewModel] to the Web Context Inspection panel so its
 * top [ComposeContextUsageBar] reflects live five-input session usage independently of graph pause (§4).
 */
internal val LocalContextInspectionUsageAgent: ProvidableCompositionLocal<AgentViewModel?> =
    compositionLocalOf { null }

/**
 * Creates a Web/Wasm [ContextInspectionRenderer] bound to [host] so the right-sidebar panel and
 * the left-anchored overlay popup share live window coordinates.
 */
@Composable
internal fun rememberComposeContextInspectionRenderer(
    host: ComposeContextInspectionHost = rememberComposeContextInspectionHost(),
): ContextInspectionRenderer = remember(host) {
    ComposeContextInspectionRenderer(host)
}

private class ComposeContextInspectionRenderer(
    private val host: ComposeContextInspectionHost,
) : ContextInspectionRenderer {
    override val supportsHover: Boolean
        get() = queryBrowserSupportsHover()

    override fun hasSufficientHoverSpace(interaction: ContextInspectionHoverInteraction): Boolean {
        if (!interaction.isPlaced || !interaction.hasSufficientSpace) return false
        val placed = interaction.placement as? ComposeContextInspectionAxisPlacement
        if (placed != null) {
            return host.matchesPlacement(placed)
        }
        return host.isPlaced && host.hasSufficientHoverSpace
    }

    @Composable
    override fun Panel(
        state: ContextInspectionPanelViewState,
        actions: ContextInspectionPanelActions,
    ) {
        ComposeContextInspectionPanel(
            host = host,
            rendererSupportsHover = supportsHover,
            state = state,
            actions = actions,
        )
    }

    @Composable
    override fun HoverPopup(
        interaction: ContextInspectionHoverInteraction,
        state: ContextInspectionHoverPopupState,
        actions: ContextInspectionHoverPopupActions,
    ) {
        ComposeContextInspectionHoverPopup(
            host = host,
            interaction = interaction,
            state = state,
            actions = actions,
        )
    }
}

@Composable
private fun ComposeContextInspectionPanel(
    host: ComposeContextInspectionHost,
    rendererSupportsHover: Boolean,
    state: ContextInspectionPanelViewState,
    actions: ContextInspectionPanelActions,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val windowSize = LocalWindowInfo.current.containerSize
    val hostEnv = LocalContextInspectionHostEnvironment.current
    val silenceGate = remember(host) { ContextAxisScrollSilenceGate() }
    val currentActions by rememberUpdatedState(actions)
    var lastPanelBounds by remember(host) { mutableStateOf<Rect?>(null) }
    var insufficientSpaceHoverActive by remember(host) { mutableStateOf(false) }

    val interactionBlocked = state.isInteractionBlocked || !hostEnv.isWindowFocused
    val effectiveHoverEnabled = state.supportsHover && rendererSupportsHover && !interactionBlocked
    SideEffect {
        host.windowSize = windowSize
        host.density = density.density
    }
    val axisPlacement = host.placementFor(windowSize, density.density)
    val hasLeftHoverSpace = axisPlacement?.hasSufficientHoverSpace == true

    LaunchedEffect(axisPlacement?.layoutToken, axisPlacement?.hasSufficientHoverSpace, actions) {
        actions.onAxisPlacementChanged(axisPlacement)
    }

    LaunchedEffect(hasLeftHoverSpace, effectiveHoverEnabled, interactionBlocked) {
        if (hasLeftHoverSpace || !effectiveHoverEnabled || interactionBlocked) {
            insufficientSpaceHoverActive = false
        }
        if (interactionBlocked) {
            silenceGate.markGesture()
            currentActions.onGestureActiveChanged(false, false)
            currentActions.onDismissHover()
        } else if (!hasLeftHoverSpace && effectiveHoverEnabled) {
            currentActions.onDismissHover()
        }
    }

    DisposableEffect(host) {
        val dismissOnWindowEvent: (Event) -> Unit = {
            insufficientSpaceHoverActive = false
            silenceGate.markGesture()
            currentActions.onGestureActiveChanged(false, false)
            currentActions.onDismissHover()
        }
        window.addEventListener("blur", dismissOnWindowEvent)
        window.addEventListener("pagehide", dismissOnWindowEvent)
        onDispose {
            window.removeEventListener("blur", dismissOnWindowEvent)
            window.removeEventListener("pagehide", dismissOnWindowEvent)
            insufficientSpaceHoverActive = false
            host.clearBounds()
            silenceGate.clear()
            currentActions.onGestureActiveChanged(false, false)
            currentActions.onAxisPlacementChanged(null)
            currentActions.onDismissHover()
        }
    }

    val usageAgent = LocalContextInspectionUsageAgent.current
    val usageLifecycle = usageAgent?.let { agent ->
        key(GraphicalRootOwnerKey(agent)) { agent.lifecycle.collectAsState().value }
    }
    val openUsageAgent = usageAgent?.takeIf { usageLifecycle == AgentLifecycleState.Open }
    val usageMetrics = if (openUsageAgent != null) {
        key(GraphicalRootOwnerKey(openUsageAgent)) { rememberAgentStatusMetrics(openUsageAgent) }
    } else {
        null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                val bounds = coords.boundsInWindow()
                val previous = lastPanelBounds
                if (previous != null && previous != bounds) {
                    silenceGate.markGesture()
                    currentActions.onDismissHover()
                }
                lastPanelBounds = bounds
                host.panelBounds = bounds
            },
    ) {
        // Shared top context-usage bar reused from Session Config (live, never paused with graph;
        // renders nothing and reserves zero empty row when only output speed has a value; §4).
        if (openUsageAgent != null && usageMetrics.showsContextUsageBar()) {
            ComposeContextUsageBar(
                metrics = usageMetrics,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.65f))
        }

        val status = state.status
        val snapshot = state.snapshot
        val showAxisContent = snapshot != null && status?.clearsAxisState != true

        if (showAxisContent) {
            ContextInspectionLegendBar(
                legend = state.legend,
                rendererSupportsHover = state.supportsHover && rendererSupportsHover,
                isInteractionBlocked = interactionBlocked,
                onRetryCurrentSources = actions.onRetryCurrentSources,
                silenceGate = silenceGate,
                onDismissHover = actions.onDismissHover,
            )
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
        }

        if (insufficientSpaceHoverActive && effectiveHoverEnabled && !hasLeftHoverSpace) {
            ContextInspectionNoticeBanner(text = ContextInspectionUiSpec.InsufficientHoverSpaceLabel)
        }

        val retryAxisAction = actions.onRetryAxis.takeIf { !interactionBlocked }
        when {
            status != null && (snapshot == null || status.clearsAxisState) -> {
                ContextInspectionStatusView(
                    status = status,
                    onRetry = retryAxisAction,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
            snapshot == null -> {
                if (status != null) {
                    ContextInspectionInlineStatusBanner(
                        status = status,
                        onRetry = retryAxisAction,
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth())
            }
            else -> {
                if (status != null) {
                    ContextInspectionInlineStatusBanner(
                        status = status,
                        onRetry = retryAxisAction,
                    )
                }
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    val useOuterScrollFallback = maxHeight < MinInlineAxisHeightDp.dp
                    if (useOuterScrollFallback) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState()),
                        ) {
                            ContextInspectionUnifiedAxis(
                                host = host,
                                snapshot = snapshot,
                                viewport = state.viewport,
                                activeHoveredEntryIndex = state.activeHoveredEntryIndex,
                                hoverEnabled = effectiveHoverEnabled,
                                hasLeftHoverSpace = hasLeftHoverSpace,
                                isInteractionBlocked = interactionBlocked,
                                silenceGate = silenceGate,
                                actions = actions,
                                onInsufficientSpaceHoverChanged = { insufficientSpaceHoverActive = it },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(FallbackScrollableAxisHeightDp.dp),
                            )
                        }
                    } else {
                        ContextInspectionUnifiedAxis(
                            host = host,
                            snapshot = snapshot,
                            viewport = state.viewport,
                            activeHoveredEntryIndex = state.activeHoveredEntryIndex,
                            hoverEnabled = effectiveHoverEnabled,
                            hasLeftHoverSpace = hasLeftHoverSpace,
                            isInteractionBlocked = interactionBlocked,
                            silenceGate = silenceGate,
                            actions = actions,
                            onInsufficientSpaceHoverChanged = { insufficientSpaceHoverActive = it },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextInspectionLegendBar(
    legend: ContextInspectionLegendState,
    rendererSupportsHover: Boolean,
    isInteractionBlocked: Boolean,
    onRetryCurrentSources: (() -> Unit)?,
    silenceGate: ContextAxisScrollSilenceGate,
    onDismissHover: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val structureOnlyLabel = legend.structureOnlyLabel
        ?: ContextInspectionUiSpec.StructureOnlyNoticeLabel.takeIf { !rendererSupportsHover }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = legend.meterUnitLabel,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!structureOnlyLabel.isNullOrBlank()) {
                Text(
                    text = structureOnlyLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            legend.partialHistoryLabel?.takeIf { it.isNotBlank() }?.let { partial ->
                ContextInspectionQuietTag(text = partial)
            }
            legend.runnerNoticeLabel?.takeIf { it.isNotBlank() }?.let { runnerNotice ->
                ContextInspectionQuietTag(text = runnerNotice)
            }
        }

        legend.sourcesNotice?.let { notice ->
            ContextInspectionSourcesNoticeRow(
                notice = notice,
                onRetry = if (!isInteractionBlocked && notice.canRetry) {
                    onRetryCurrentSources?.let { retry ->
                        {
                            silenceGate.markGesture()
                            onDismissHover()
                            retry()
                        }
                    }
                } else {
                    null
                },
            )
        }
    }
}

@Composable
private fun ContextInspectionQuietTag(text: String) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = colors.surfaceContainerHigh,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ContextInspectionSourcesNoticeRow(
    notice: ContextWorkspaceSourcesNotice,
    onRetry: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val textColor = if (notice.isError) colors.error else colors.onSurfaceVariant
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = notice.label,
                style = MaterialTheme.typography.labelSmall,
                color = textColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            for (detail in notice.detailMessages) {
                if (detail.isNotBlank()) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = textColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (onRetry != null) {
            CompactTextButton(
                onClick = onRetry,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(ContextInspectionUiSpec.RetryLabel)
            }
        }
    }
}

@Composable
private fun ContextInspectionNoticeBanner(text: String) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceContainer)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ContextInspectionStatusView(
    status: ContextInspectionStatusPresentation,
    onRetry: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = status.message,
            style = MaterialTheme.typography.bodySmall,
            color = if (status.isError) colors.error else colors.onSurfaceVariant,
        )
        if (status.canRetry && onRetry != null) {
            CompactTextButton(onClick = onRetry) {
                Text(ContextInspectionUiSpec.RetryLabel)
            }
        }
    }
}

@Composable
private fun ContextInspectionInlineStatusBanner(
    status: ContextInspectionStatusPresentation,
    onRetry: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (status.isError) colors.errorContainer.copy(alpha = 0.35f) else colors.surfaceContainer)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = status.message,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelSmall,
            color = if (status.isError) colors.error else colors.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (status.canRetry && onRetry != null) {
            CompactTextButton(onClick = onRetry) {
                Text(ContextInspectionUiSpec.RetryLabel)
            }
        }
    }
}

@Composable
private fun ContextInspectionUnifiedAxis(
    host: ComposeContextInspectionHost,
    snapshot: ContextAxisViewSnapshot,
    viewport: ContextAxisViewportState,
    activeHoveredEntryIndex: Int?,
    hoverEnabled: Boolean,
    hasLeftHoverSpace: Boolean,
    isInteractionBlocked: Boolean,
    silenceGate: ContextAxisScrollSilenceGate,
    actions: ContextInspectionPanelActions,
    onInsufficientSpaceHoverChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current.density
    val colors = MaterialTheme.colorScheme
    val darkTheme = colors.surface.luminance() < 0.5f
    val axisFocusRequester = remember(host) { FocusRequester() }
    var axisIntSize by remember { mutableStateOf(IntSize.Zero) }
    var lastAxisBounds by remember(host) { mutableStateOf<Rect?>(null) }
    var isGestureActive by remember { mutableStateOf(false) }
    val currentActions by rememberUpdatedState(actions)

    LaunchedEffect(isInteractionBlocked) {
        if (isInteractionBlocked && isGestureActive) {
            isGestureActive = false
            currentActions.onGestureActiveChanged(false, false)
        }
    }

    DisposableEffect(host) {
        onDispose {
            lastAxisBounds = null
            host.clearAxisBounds()
            if (isGestureActive) {
                isGestureActive = false
                currentActions.onGestureActiveChanged(false, false)
            }
            currentActions.onAxisPlacementChanged(null)
        }
    }

    val axisHeightDp = remember(axisIntSize, density) {
        if (axisIntSize.height > 0 && density.isFinite() && density > 0f) {
            axisIntSize.height.toDouble() / density.toDouble()
        } else {
            0.0
        }
    }
    val bandProjection = remember(snapshot, viewport, axisHeightDp) {
        snapshot.projectAxisBands(
            viewport = viewport,
            axisHeight = axisHeightDp,
            minStandaloneHeight = 1.0,
            notchHitHalfSpan = 3.0,
        )
    }
    val sideLabelProjection = remember(snapshot, viewport, bandProjection, activeHoveredEntryIndex) {
        snapshot.layoutAxisSideLabels(
            viewport = viewport,
            bandProjection = bandProjection,
            labelRowHeight = ContextInspectionUiSpec.WebSideLabelRowHeightDp,
            activeHoveredEntryIndex = activeHoveredEntryIndex,
            preferSubclassesWhenZoomed = !viewport.isFit,
        )
    }

    Row(
        modifier = modifier
            .clipToBounds()
            .semantics { contentDescription = ContextInspectionUiSpec.PanelTitle }
            .onSizeChanged { nextSize ->
                if (axisIntSize.width > 0 && axisIntSize.height > 0 && nextSize != axisIntSize) {
                    silenceGate.markGesture()
                    currentActions.onDismissHover()
                }
                axisIntSize = nextSize
            }
            .onGloballyPositioned { coords ->
                val bounds = coords.boundsInWindow()
                val previous = lastAxisBounds
                if (previous != null && previous != bounds) {
                    silenceGate.markGesture()
                    currentActions.onDismissHover()
                }
                lastAxisBounds = bounds
                host.axisBounds = bounds
            }
            .contextAxisKeyboardControl(
                viewport = viewport,
                focusRequester = axisFocusRequester,
                isInteractionBlocked = isInteractionBlocked,
                silenceGate = silenceGate,
                onViewportChanged = actions.onViewportChanged,
                onZoomStep = actions.onZoomStep,
                onResetFit = actions.onResetFit,
                onDismissHover = actions.onDismissHover,
            )
            .contextAxisWebWheel(
                viewport = viewport,
                axisHeightPx = axisIntSize.height,
                density = density,
                isDragging = isGestureActive,
                isInteractionBlocked = isInteractionBlocked,
                silenceGate = silenceGate,
                onViewportChanged = actions.onViewportChanged,
                onDismissHover = actions.onDismissHover,
            )
            .contextAxisPointerGestures(
                viewport = viewport,
                axisHeightPx = axisIntSize.height,
                isInteractionBlocked = isInteractionBlocked,
                focusRequester = axisFocusRequester,
                silenceGate = silenceGate,
                onGestureActiveChanged = { active, userInitiated ->
                    isGestureActive = active
                    currentActions.onGestureActiveChanged(active, userInitiated)
                },
                onViewportChanged = actions.onViewportChanged,
                onDismissHover = actions.onDismissHover,
            ),
    ) {
        ContextAxisColorTrack(
            bandProjection = bandProjection,
            hasMeasuredTokens = snapshot.hasMeasuredTokens,
            activeHoveredEntryIndex = activeHoveredEntryIndex,
            darkTheme = darkTheme,
            densityValue = density,
            hoverEnabled = hoverEnabled,
            hasLeftHoverSpace = hasLeftHoverSpace,
            isDragging = isGestureActive,
            silenceGate = silenceGate,
            onTrackHoverChanged = actions.onTrackHoverChanged,
            onDismissHover = actions.onDismissHover,
            onInsufficientSpaceHoverChanged = onInsufficientSpaceHoverChanged,
        )
        ContextAxisLeaderLines(
            sideLabelProjection = sideLabelProjection,
            activeHoveredEntryIndex = activeHoveredEntryIndex,
        )
        ContextAxisSideLabelColumn(
            snapshot = snapshot,
            sideLabelProjection = sideLabelProjection,
            activeHoveredEntryIndex = activeHoveredEntryIndex,
            darkTheme = darkTheme,
            densityValue = density,
            hoverEnabled = hoverEnabled,
            hasLeftHoverSpace = hasLeftHoverSpace,
            isDragging = isGestureActive,
            silenceGate = silenceGate,
            onSideLabelHoverChanged = actions.onSideLabelHoverChanged,
            onDismissHover = actions.onDismissHover,
            onInsufficientSpaceHoverChanged = onInsufficientSpaceHoverChanged,
            modifier = Modifier.weight(1f).fillMaxHeight(),
        )
    }
}

@Composable
private fun ContextAxisColorTrack(
    bandProjection: ContextAxisBandProjection,
    hasMeasuredTokens: Boolean,
    activeHoveredEntryIndex: Int?,
    darkTheme: Boolean,
    densityValue: Float,
    hoverEnabled: Boolean,
    hasLeftHoverSpace: Boolean,
    isDragging: Boolean,
    silenceGate: ContextAxisScrollSilenceGate,
    onTrackHoverChanged: (ContextAxisTrackHit?, Boolean) -> Unit,
    onDismissHover: () -> Unit,
    onInsufficientSpaceHoverChanged: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val currentProjection by rememberUpdatedState(bandProjection)
    val currentDensity by rememberUpdatedState(densityValue)
    val currentHoverEnabled by rememberUpdatedState(hoverEnabled)
    val currentHasLeftSpace by rememberUpdatedState(hasLeftHoverSpace)
    val currentDragging by rememberUpdatedState(isDragging)
    val currentOnTrackHover by rememberUpdatedState(onTrackHoverChanged)
    val currentOnDismiss by rememberUpdatedState(onDismissHover)
    val currentOnInsufficient by rememberUpdatedState(onInsufficientSpaceHoverChanged)

    Canvas(
        modifier = Modifier
            .width(TrackColumnWidthDp.dp)
            .fillMaxHeight()
            .pointerInput(silenceGate) {
                var lastObservedPos: Offset? = null
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        when (event.type) {
                            PointerEventType.Press -> {
                                lastObservedPos = null
                                currentOnInsufficient(false)
                                currentOnDismiss()
                            }
                            PointerEventType.Exit -> {
                                lastObservedPos = null
                                currentOnInsufficient(false)
                                currentOnTrackHover(null, false)
                            }
                            PointerEventType.Move -> {
                                if (!currentHoverEnabled) continue
                                val pos = event.changes.firstOrNull()?.position
                                if (!isRealMouseHoverMove(event, currentDragging, silenceGate)) {
                                    if (pos != null) lastObservedPos = pos
                                    continue
                                }
                                val movePos = event.changes[0].position
                                if (movePos == lastObservedPos) continue
                                lastObservedPos = movePos
                                val d = currentDensity.toDouble()
                                if (!d.isFinite() || d <= 0.0) continue
                                val hit = hitTestContextAxisProjection(currentProjection, movePos.y.toDouble() / d)
                                if (!currentHasLeftSpace) {
                                    currentOnInsufficient(hit != null)
                                    currentOnDismiss()
                                } else {
                                    currentOnInsufficient(false)
                                    currentOnTrackHover(hit, true)
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            },
    ) {
        val gutterPx = NotchGutterWidthDp.dp.toPx()
        val barLeft = gutterPx
        val barWidth = (size.width - gutterPx).coerceAtLeast(1f)
        val railColor = colors.surfaceContainerHighest
        val borderColor = colors.outlineVariant.copy(alpha = 0.7f)
        val highlightColor = colors.primary
        val strokePx = 1.5.dp.toPx()

        // Background proportional rail spanning the full axis height.
        drawRect(
            color = railColor,
            topLeft = Offset(barLeft, 0f),
            size = Size(barWidth, size.height),
        )

        if (hasMeasuredTokens) {
            var previousSinglePalette: ContextAxisPaletteKey? = null
            var alternateShade = false
            for (band in bandProjection.bands) {
                val topPx = (band.top * density).toFloat().coerceIn(0f, size.height)
                val bottomPx = (band.bottom * density).toFloat().coerceIn(topPx, size.height)
                val bandHeightPx = bottomPx - topPx
                if (bandHeightPx <= 0f) continue

                when (band) {
                    is ContextAxisBandView.SingleItem -> {
                        if (band.paletteKey == previousSinglePalette) {
                            alternateShade = !alternateShade
                        } else {
                            previousSinglePalette = band.paletteKey
                            alternateShade = false
                        }
                        val fill = adjustBandShade(
                            base = paletteColor(band.paletteKey, darkTheme),
                            alternate = alternateShade,
                            darkTheme = darkTheme,
                        )
                        drawRect(
                            color = fill,
                            topLeft = Offset(barLeft, topPx),
                            size = Size(barWidth, bandHeightPx),
                        )
                    }
                    is ContextAxisBandView.DenseCluster -> {
                        previousSinglePalette = null
                        alternateShade = false
                        val blended = blendClusterColors(
                            shares = band.colorShares,
                            fallback = band.dominantPaletteKey,
                            darkTheme = darkTheme,
                        )
                        drawRect(
                            color = blended,
                            topLeft = Offset(barLeft, topPx),
                            size = Size(barWidth, bandHeightPx),
                        )
                        if (band.isMixedColor && bandHeightPx >= 2f) {
                            val hatchStep = 3.dp.toPx().coerceAtLeast(2f)
                            val hatchColor = if (darkTheme) {
                                Color.White.copy(alpha = 0.22f)
                            } else {
                                Color.Black.copy(alpha = 0.16f)
                            }
                            var y = topPx + hatchStep * 0.5f
                            while (y < bottomPx) {
                                drawLine(
                                    color = hatchColor,
                                    start = Offset(barLeft + 1f, y),
                                    end = Offset(barLeft + barWidth - 1f, y),
                                    strokeWidth = 1f,
                                )
                                y += hatchStep
                            }
                        }
                    }
                }

                if (activeHoveredEntryIndex != null && activeHoveredEntryIndex in band.range) {
                    drawRect(
                        color = highlightColor,
                        topLeft = Offset(barLeft + strokePx * 0.5f, topPx),
                        size = Size(
                            (barWidth - strokePx).coerceAtLeast(1f),
                            bandHeightPx.coerceAtLeast(strokePx),
                        ),
                        style = Stroke(width = strokePx),
                    )
                }
            }
        }

        // Hairline rail frame.
        drawRect(
            color = borderColor,
            topLeft = Offset(barLeft, 0f),
            size = Size(barWidth, size.height),
            style = Stroke(width = 1f),
        )

        // Separate zero-area edge notches rendered strictly in the left gutter (never inflating area).
        val notchStroke = 1.5.dp.toPx()
        val dotRadius = 2.dp.toPx()
        for (notch in bandProjection.notches) {
            val y = (notch.anchorY * density).toFloat().coerceIn(dotRadius, (size.height - dotRadius).coerceAtLeast(dotRadius))
            val isHovered = activeHoveredEntryIndex != null && activeHoveredEntryIndex in notch.range
            val notchColor = when {
                isHovered -> highlightColor
                notch.zeroMarkerCount > 0 && notch.unmeasuredCount == 0 -> paletteColor(ContextAxisPaletteKey.PrefixIdentity, darkTheme)
                notch.unmeasuredCount > 0 -> colors.outline
                else -> colors.onSurfaceVariant.copy(alpha = 0.75f)
            }
            drawLine(
                color = notchColor,
                start = Offset(dotRadius * 1.5f, y),
                end = Offset(barLeft, y),
                strokeWidth = notchStroke,
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = notchColor,
                radius = dotRadius,
                center = Offset(dotRadius, y),
            )
        }
    }
}

@Composable
private fun ContextAxisLeaderLines(
    sideLabelProjection: ContextAxisSideLabelProjection,
    activeHoveredEntryIndex: Int?,
) {
    val colors = MaterialTheme.colorScheme
    Canvas(
        modifier = Modifier
            .width(LeaderColumnWidthDp.dp)
            .fillMaxHeight(),
    ) {
        val defaultColor = colors.outlineVariant
        val activeColor = colors.primary
        val strokeWidth = 1.dp.toPx()
        val activeStroke = 1.5.dp.toPx()
        val midX = size.width * 0.45f

        for (label in sideLabelProjection.labels) {
            val anchorY = (label.anchorY * density).toFloat().coerceIn(0f, size.height)
            val labelCenterY = (((label.labelTop + label.labelBottom) * 0.5) * density)
                .toFloat()
                .coerceIn(0f, size.height)
            val isActive = activeHoveredEntryIndex != null && activeHoveredEntryIndex in label.range
            val lineColor = if (isActive) activeColor else defaultColor
            val width = if (isActive) activeStroke else strokeWidth
            drawLine(lineColor, Offset(0f, anchorY), Offset(midX, anchorY), strokeWidth = width)
            drawLine(lineColor, Offset(midX, anchorY), Offset(midX, labelCenterY), strokeWidth = width)
            drawLine(lineColor, Offset(midX, labelCenterY), Offset(size.width, labelCenterY), strokeWidth = width)
        }
    }
}

@Composable
private fun ContextAxisSideLabelColumn(
    snapshot: ContextAxisViewSnapshot,
    sideLabelProjection: ContextAxisSideLabelProjection,
    activeHoveredEntryIndex: Int?,
    darkTheme: Boolean,
    densityValue: Float,
    hoverEnabled: Boolean,
    hasLeftHoverSpace: Boolean,
    isDragging: Boolean,
    silenceGate: ContextAxisScrollSilenceGate,
    onSideLabelHoverChanged: (ContextAxisSideLabelView?, Boolean) -> Unit,
    onDismissHover: () -> Unit,
    onInsufficientSpaceHoverChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall
    val metricStyle = remember(labelStyle) { labelStyle.copy(fontFeatureSettings = "tnum") }
    val charWidthPx = remember(measurer, metricStyle) {
        val sample = measurer.measure(AnnotatedString("0"), style = metricStyle)
        (sample.getLineRight(0) - sample.getLineLeft(0)).coerceAtLeast(1f)
    }

    val currentProjection by rememberUpdatedState(sideLabelProjection)
    val currentDensity by rememberUpdatedState(densityValue)
    val currentHoverEnabled by rememberUpdatedState(hoverEnabled)
    val currentHasLeftSpace by rememberUpdatedState(hasLeftHoverSpace)
    val currentDragging by rememberUpdatedState(isDragging)
    val currentOnSideHover by rememberUpdatedState(onSideLabelHoverChanged)
    val currentOnDismiss by rememberUpdatedState(onDismissHover)
    val currentOnInsufficient by rememberUpdatedState(onInsufficientSpaceHoverChanged)

    BoxWithConstraints(
        modifier = modifier
            .pointerInput(silenceGate) {
                var lastObservedPos: Offset? = null
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        when (event.type) {
                            PointerEventType.Press -> {
                                lastObservedPos = null
                                currentOnInsufficient(false)
                                currentOnDismiss()
                            }
                            PointerEventType.Exit -> {
                                lastObservedPos = null
                                currentOnInsufficient(false)
                                currentOnSideHover(null, false)
                            }
                            PointerEventType.Move -> {
                                if (!currentHoverEnabled) continue
                                val pos = event.changes.firstOrNull()?.position
                                if (!isRealMouseHoverMove(event, currentDragging, silenceGate)) {
                                    if (pos != null) lastObservedPos = pos
                                    continue
                                }
                                val movePos = event.changes[0].position
                                if (movePos == lastObservedPos) continue
                                lastObservedPos = movePos
                                val d = currentDensity.toDouble()
                                if (!d.isFinite() || d <= 0.0) continue
                                val hit = hitTestContextAxisSideLabels(currentProjection, movePos.y.toDouble() / d)
                                if (!currentHasLeftSpace) {
                                    currentOnInsufficient(hit != null)
                                    currentOnDismiss()
                                } else {
                                    currentOnInsufficient(false)
                                    currentOnSideHover(hit, true)
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            },
    ) {
        if (!snapshot.hasMeasuredTokens && sideLabelProjection.labels.isEmpty()) {
            Text(
                text = ContextInspectionUiSpec.NoMeasuredTokensLabel,
                style = labelStyle,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        val chromePx = with(density) { (12.dp + 6.dp + 10.dp).toPx() }
        val textBudgetPx = (with(density) { maxWidth.toPx() } - chromePx).coerceAtLeast(charWidthPx * 6f)
        val availableColumns = (textBudgetPx / charWidthPx).toInt().coerceAtLeast(6)

        val formattedRows = remember(sideLabelProjection.labels, availableColumns) {
            sideLabelProjection.labels.map { label ->
                label to formatContextAxisSideLabelForWidth(label, availableColumns)
            }
        }
        val maxTokenChars = remember(formattedRows) {
            formattedRows.maxOfOrNull { (_, cols) -> cols.tokenText?.length ?: 0 } ?: 0
        }
        val maxShareChars = remember(formattedRows) {
            formattedRows.maxOfOrNull { (_, cols) -> cols.shareText?.length ?: 0 } ?: 0
        }
        val tokenColumnMinWidthDp = with(density) { (maxTokenChars * charWidthPx).toDp() }
        val shareColumnMinWidthDp = with(density) { (maxShareChars * charWidthPx).toDp() }

        for ((label, formatted) in formattedRows) {
            val topPx = (label.labelTop * densityValue).roundToInt()
            val rowHeightDp = (label.labelBottom - label.labelTop)
                .coerceAtLeast(1.0)
                .dp
            val isActive = activeHoveredEntryIndex != null && activeHoveredEntryIndex in label.range
            val swatchColor = sideLabelSwatchColor(snapshot, label.kind, darkTheme)
            val rowShape = RoundedCornerShape(4.dp)
            val startPad = if (label.isIndented) 14.dp else 6.dp
            val primaryDisplayText = if (label.isIndented) formatted.primaryText.trimStart() else formatted.primaryText

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .offset { IntOffset(0, topPx) }
                    .height(rowHeightDp)
                    .clip(rowShape)
                    .background(if (isActive) colors.secondaryContainer.copy(alpha = 0.7f) else Color.Transparent)
                    .then(
                        if (isActive) {
                            Modifier.border(1.dp, colors.primary.copy(alpha = 0.55f), rowShape)
                        } else {
                            Modifier
                        },
                    )
                    .semantics { contentDescription = label.accessibilityLabel }
                    .padding(start = startPad, end = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(if (label.isEmphasized) 7.dp else 6.dp)
                        .background(swatchColor, CircleShape),
                )
                Text(
                    text = primaryDisplayText,
                    modifier = Modifier.weight(1f),
                    style = labelStyle,
                    fontWeight = when {
                        label.isEmphasized || isActive -> FontWeight.SemiBold
                        label.isPinned -> FontWeight.Medium
                        else -> FontWeight.Normal
                    },
                    color = when {
                        isActive -> colors.onSecondaryContainer
                        label.isIndented -> colors.onSurface.copy(alpha = 0.9f)
                        else -> colors.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val tokenText = formatted.tokenText
                if (tokenText != null) {
                    Text(
                        text = tokenText,
                        modifier = Modifier.widthIn(min = tokenColumnMinWidthDp),
                        style = metricStyle,
                        fontWeight = if (label.isEmphasized) FontWeight.Medium else FontWeight.Normal,
                        color = if (isActive) colors.onSecondaryContainer.copy(alpha = 0.9f) else colors.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                val shareText = formatted.shareText
                if (shareText != null) {
                    Text(
                        text = shareText,
                        modifier = Modifier.widthIn(min = shareColumnMinWidthDp),
                        style = metricStyle,
                        color = if (isActive) {
                            colors.onSecondaryContainer.copy(alpha = 0.8f)
                        } else {
                            colors.onSurfaceVariant.copy(alpha = 0.82f)
                        },
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

private fun sideLabelSwatchColor(
    snapshot: ContextAxisViewSnapshot,
    kind: ContextAxisSideLabelKind,
    darkTheme: Boolean,
): Color {
    val paletteKey = when (kind) {
        is ContextAxisSideLabelKind.ParentGroup -> when (kind.summary.kind) {
            ContextAxisParentGroupKind.ContextInjectionPrefix -> ContextAxisPaletteKey.PrefixSaved
            ContextAxisParentGroupKind.CompactionPrefix -> ContextAxisPaletteKey.CheckpointArtifact
        }
        is ContextAxisSideLabelKind.Subclass -> when (kind.summary.kind) {
            ContextAxisSubclassKind.SavedInstructions,
            ContextAxisSubclassKind.WorkingDirectory -> ContextAxisPaletteKey.PrefixSaved
            ContextAxisSubclassKind.KodexCli,
            ContextAxisSubclassKind.Runtime -> ContextAxisPaletteKey.PrefixTemplate
            ContextAxisSubclassKind.AgentIdentity -> ContextAxisPaletteKey.PrefixIdentity
            ContextAxisSubclassKind.Skills,
            ContextAxisSubclassKind.AgentsMd -> ContextAxisPaletteKey.PrefixCurrentSource
            ContextAxisSubclassKind.RetainedHistory ->
                snapshot.entryOrNull(kind.summary.range.startInclusive)?.paletteKey
                    ?: ContextAxisPaletteKey.Model
            ContextAxisSubclassKind.Handoff,
            ContextAxisSubclassKind.Summary,
            ContextAxisSubclassKind.NativeArtifact -> ContextAxisPaletteKey.CheckpointArtifact
        }
        is ContextAxisSideLabelKind.SingleItem ->
            snapshot.entryOrNull(kind.entryIndex)?.paletteKey ?: ContextAxisPaletteKey.Model
    }
    return paletteColor(paletteKey, darkTheme)
}

private fun paletteColor(key: ContextAxisPaletteKey, darkTheme: Boolean): Color = if (darkTheme) {
    when (key) {
        ContextAxisPaletteKey.PrefixSaved -> Color(0xFF7B9CFF)
        ContextAxisPaletteKey.PrefixTemplate -> Color(0xFF56B6C2)
        ContextAxisPaletteKey.PrefixIdentity -> Color(0xFFC678DD)
        ContextAxisPaletteKey.PrefixCurrentSource -> Color(0xFF6BCB77)
        ContextAxisPaletteKey.InputEvent -> Color(0xFF5EA8FF)
        ContextAxisPaletteKey.Model -> Color(0xFFE5B567)
        ContextAxisPaletteKey.ToolCall -> Color(0xFFE07A5F)
        ContextAxisPaletteKey.ToolResult -> Color(0xFF4ECDC4)
        ContextAxisPaletteKey.OtherTool -> Color(0xFF8E9AAF)
        ContextAxisPaletteKey.CheckpointArtifact -> Color(0xFFE06C75)
    }
} else {
    when (key) {
        ContextAxisPaletteKey.PrefixSaved -> Color(0xFF3F51B5)
        ContextAxisPaletteKey.PrefixTemplate -> Color(0xFF00838F)
        ContextAxisPaletteKey.PrefixIdentity -> Color(0xFF7B1FA2)
        ContextAxisPaletteKey.PrefixCurrentSource -> Color(0xFF2E7D32)
        ContextAxisPaletteKey.InputEvent -> Color(0xFF1976D2)
        ContextAxisPaletteKey.Model -> Color(0xFFC67C00)
        ContextAxisPaletteKey.ToolCall -> Color(0xFFD84315)
        ContextAxisPaletteKey.ToolResult -> Color(0xFF00796B)
        ContextAxisPaletteKey.OtherTool -> Color(0xFF546E7A)
        ContextAxisPaletteKey.CheckpointArtifact -> Color(0xFFC2185B)
    }
}

private fun adjustBandShade(base: Color, alternate: Boolean, darkTheme: Boolean): Color {
    if (!alternate) return base
    val delta = if (darkTheme) -0.10f else 0.12f
    return Color(
        red = (base.red + delta).coerceIn(0f, 1f),
        green = (base.green + delta).coerceIn(0f, 1f),
        blue = (base.blue + delta).coerceIn(0f, 1f),
        alpha = base.alpha,
    )
}

private fun blendClusterColors(
    shares: List<ContextAxisClusterColorShare>,
    fallback: ContextAxisPaletteKey,
    darkTheme: Boolean,
): Color {
    if (shares.isEmpty()) return paletteColor(fallback, darkTheme)
    var r = 0.0
    var g = 0.0
    var b = 0.0
    var totalWeight = 0.0
    for (share in shares) {
        val w = share.shareOfCluster
        if (!w.isFinite() || w <= 0.0) continue
        val c = paletteColor(share.paletteKey, darkTheme)
        r += c.red.toDouble() * w
        g += c.green.toDouble() * w
        b += c.blue.toDouble() * w
        totalWeight += w
    }
    if (totalWeight <= 0.0) return paletteColor(fallback, darkTheme)
    return Color(
        red = (r / totalWeight).toFloat().coerceIn(0f, 1f),
        green = (g / totalWeight).toFloat().coerceIn(0f, 1f),
        blue = (b / totalWeight).toFloat().coerceIn(0f, 1f),
        alpha = 1f,
    )
}
