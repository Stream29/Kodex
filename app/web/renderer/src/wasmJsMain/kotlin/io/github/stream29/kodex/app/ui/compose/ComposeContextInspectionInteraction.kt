@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.cli.app.ContextAxisViewportState
import io.github.stream29.kodex.cli.app.ContextAxisWheelMode
import io.github.stream29.kodex.cli.app.ContextInspectionAxisPlacement
import io.github.stream29.kodex.cli.app.ContextInspectionHoverBodyState
import io.github.stream29.kodex.cli.app.ContextInspectionHoverInteraction
import io.github.stream29.kodex.cli.app.ContextInspectionHoverPopupActions
import io.github.stream29.kodex.cli.app.ContextInspectionHoverPopupState
import io.github.stream29.kodex.cli.app.ContextInspectionUiSpec
import io.github.stream29.kodex.cli.app.applyContextAxisViewportDragPan
import io.github.stream29.kodex.cli.app.applyContextAxisViewportWebWheel
import io.github.stream29.kodex.cli.app.panContextAxisViewportByFraction
import kotlin.js.js
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import org.w3c.dom.events.Event
import org.w3c.dom.events.MouseEvent
import org.w3c.dom.events.WheelEvent
import org.w3c.dom.pointerevents.PointerEvent as BrowserPointerEvent

private const val AxisKeyboardLineStepFraction: Double = 0.15
private const val AxisKeyboardPageStepFraction: Double = 0.85
private const val PopupMaxWidthDp: Int = 460
private const val PopupMaxHeightDp: Int = 420
private const val PopupViewportMarginDp: Int = 8

internal data class ComposeContextInspectionLayoutToken(
    val panelBounds: Rect,
    val axisBounds: Rect,
    val windowSize: IntSize,
    val density: Float,
)

/**
 * Immutable Web/Wasm axis placement snapshot reported through
 * `ContextInspectionPanelActions.onAxisPlacementChanged` so shared hover orchestration tracks
 * placement validity, relayout invalidation, and strict left-of-axis `>= 240dp x 120dp` space.
 */
internal class ComposeContextInspectionAxisPlacement(
    val panelBounds: Rect,
    val axisBounds: Rect,
    val windowSize: IntSize,
    val density: Float,
    override val hasSufficientHoverSpace: Boolean,
) : ContextInspectionAxisPlacement {
    override val isPlaced: Boolean
        get() = panelBounds.isUsableRect() && axisBounds.isUsableRect()

    override val layoutToken: Any = ComposeContextInspectionLayoutToken(
        panelBounds = panelBounds,
        axisBounds = axisBounds,
        windowSize = windowSize,
        density = density,
    )
}

/**
 * Renderer-owned live window geometry host shared between `Panel` and `HoverPopup`.
 *
 * Tracks the right-sidebar panel bounds, axis bounds, viewport size, and density in window
 * coordinates so the shared renderer instance and overlay popup enforce strict left-only
 * `>= 240dp x 120dp` placement with zero remote body reads when space is insufficient.
 */
@Stable
internal class ComposeContextInspectionHost {
    var panelBounds: Rect? by mutableStateOf(null)
        internal set
    var axisBounds: Rect? by mutableStateOf(null)
        internal set
    var windowSize: IntSize by mutableStateOf(IntSize.Zero)
        internal set
    var density: Float by mutableStateOf(1f)
        internal set

    val isPlaced: Boolean
        get() = panelBounds.isUsableRect() && axisBounds.isUsableRect()

    val currentPlacement: ComposeContextInspectionAxisPlacement?
        get() = placementFor(windowSize, density)

    fun placementFor(
        windowSize: IntSize,
        densityValue: Float,
    ): ComposeContextInspectionAxisPlacement? {
        val panel = panelBounds?.takeIf { it.isUsableRect() } ?: return null
        val axis = axisBounds?.takeIf { it.isUsableRect() } ?: return null
        if (!densityValue.isFinite() || densityValue <= 0f) return null
        val hasSpace = computeHasSufficientLeftHoverSpace(
            panelBounds = panel,
            axisBounds = axis,
            windowSize = windowSize,
            density = densityValue,
        )
        return ComposeContextInspectionAxisPlacement(
            panelBounds = panel,
            axisBounds = axis,
            windowSize = windowSize,
            density = densityValue,
            hasSufficientHoverSpace = hasSpace,
        )
    }

    val hasSufficientHoverSpace: Boolean
        get() = currentPlacement?.hasSufficientHoverSpace == true

    fun hasHoverPopupSpace(windowWidthPx: Int, windowHeightPx: Int, densityValue: Float): Boolean {
        val panel = panelBounds?.takeIf { it.isUsableRect() } ?: return false
        val axis = axisBounds?.takeIf { it.isUsableRect() } ?: return false
        return computeHasSufficientLeftHoverSpace(
            panelBounds = panel,
            axisBounds = axis,
            windowSize = IntSize(windowWidthPx, windowHeightPx),
            density = densityValue,
        )
    }

    fun matchesPlacement(placement: ComposeContextInspectionAxisPlacement): Boolean {
        val live = currentPlacement ?: return false
        return live.isPlaced && live.layoutToken == placement.layoutToken && live.hasSufficientHoverSpace
    }

    internal fun clearAxisBounds() {
        axisBounds = null
    }

    internal fun clearBounds() {
        panelBounds = null
        axisBounds = null
    }
}

@Composable
internal fun rememberComposeContextInspectionHost(): ComposeContextInspectionHost =
    remember { ComposeContextInspectionHost() }

internal fun computeHasSufficientLeftHoverSpace(
    panelBounds: Rect,
    axisBounds: Rect,
    windowSize: IntSize,
    density: Float,
): Boolean {
    if (!panelBounds.isUsableRect() || !axisBounds.isUsableRect() || !density.isFinite() || density <= 0f) {
        return false
    }
    val leftAnchor = minOf(panelBounds.left, axisBounds.left).roundToInt()
    val gapPx = (ContextInspectionUiSpec.WebPopupGapDp * density).roundToInt()
    val minWidthPx = (ContextInspectionUiSpec.WebPopupMinWidthDp * density).roundToInt()
    val minHeightPx = (ContextInspectionUiSpec.WebPopupMinHeightDp * density).roundToInt()
    val availableLeftPx = leftAnchor - gapPx
    if (availableLeftPx < minWidthPx) return false
    if (windowSize.width > 0 && minWidthPx > windowSize.width) return false
    if (windowSize.height > 0 && windowSize.height < minHeightPx) return false
    return true
}

internal class ContextAxisScrollSilenceGate {
    private var lastGestureMark: TimeMark? = null

    fun markGesture() {
        lastGestureMark = TimeSource.Monotonic.markNow()
    }

    fun isSilenced(): Boolean {
        val mark = lastGestureMark ?: return false
        return mark.elapsedNow() < ContextInspectionUiSpec.WebScrollEdgeSilenceMillis.milliseconds
    }

    fun clear() {
        lastGestureMark = null
    }
}

internal fun queryBrowserSupportsHover(): Boolean = js(
    """typeof window !== "undefined" && typeof window.matchMedia === "function" ? window.matchMedia("(any-hover: hover)").matches : true""",
)

internal fun isRealMouseHoverMove(
    event: PointerEvent,
    isDragging: Boolean,
    silenceGate: ContextAxisScrollSilenceGate,
): Boolean {
    if (event.type != PointerEventType.Move || isDragging || silenceGate.isSilenced()) return false
    if (event.changes.size != 1) return false
    val change = event.changes[0]
    if (change.type != PointerType.Mouse || change.pressed) return false
    if (event.buttons.isPrimaryPressed || event.buttons.isSecondaryPressed || event.buttons.isTertiaryPressed) {
        return false
    }
    val nativeEvent = event.nativeEvent as? Event
    if (nativeEvent != null && !nativeEvent.isTrusted) return false
    val nativePointer = event.nativeEvent as? BrowserPointerEvent
    if (nativePointer != null && (nativePointer.pointerType != "mouse" || nativePointer.buttons.toInt() != 0)) {
        return false
    }
    val nativeMouse = event.nativeEvent as? MouseEvent
    if (nativeMouse != null && nativeMouse.buttons.toInt() != 0) return false
    return true
}

/**
 * Handles native canvas [WheelEvent] on [PointerEventPass.Initial] strictly for the context axis
 * container (`pre-cost.md` L157-159).
 *
 * Consumes synchronously only when [applyContextAxisViewportWebWheel] accepts the event so Skiko's
 * `CanvasLayersComposeScene` calls `preventDefault()` without registering a second DOM listener.
 */
@Composable
internal fun Modifier.contextAxisWebWheel(
    viewport: ContextAxisViewportState,
    axisHeightPx: Int,
    density: Float,
    isDragging: Boolean,
    silenceGate: ContextAxisScrollSilenceGate,
    onViewportChanged: (ContextAxisViewportState) -> Unit,
    onDismissHover: () -> Unit,
): Modifier {
    val currentViewport by rememberUpdatedState(viewport)
    val currentHeightPx by rememberUpdatedState(axisHeightPx)
    val currentDensity by rememberUpdatedState(density)
    val currentDragging by rememberUpdatedState(isDragging)
    val currentOnViewport by rememberUpdatedState(onViewportChanged)
    val currentOnDismiss by rememberUpdatedState(onDismissHover)

    return pointerInput(silenceGate) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Scroll) continue
                if (event.changes.any { it.isConsumed }) continue
                val nativeWheel = event.nativeEvent as? WheelEvent ?: continue
                if (!nativeWheel.isTrusted || !nativeWheel.cancelable || nativeWheel.defaultPrevented) continue
                val dx = nativeWheel.deltaX
                val dy = nativeWheel.deltaY
                if (!dx.isFinite() || !dy.isFinite() || dy == 0.0 || abs(dy) <= abs(dx)) continue
                val localYPx = event.changes.firstOrNull()?.position?.y?.toDouble() ?: continue
                val deltaMode = when (nativeWheel.deltaMode) {
                    WheelEvent.DOM_DELTA_LINE -> ContextAxisWheelMode.Line
                    WheelEvent.DOM_DELTA_PAGE -> ContextAxisWheelMode.Page
                    else -> ContextAxisWheelMode.Pixel
                }
                val step = applyContextAxisViewportWebWheel(
                    viewport = currentViewport,
                    deltaY = dy,
                    deltaMode = deltaMode,
                    localYPx = localYPx,
                    layoutHeightPx = currentHeightPx.toDouble(),
                    density = currentDensity.toDouble(),
                    ctrlPressed = nativeWheel.ctrlKey,
                    hasOtherModifiers = nativeWheel.altKey || nativeWheel.shiftKey || nativeWheel.metaKey,
                    isDragging = currentDragging,
                )
                if (step.consumed) {
                    event.changes.forEach { it.consume() }
                    silenceGate.markGesture()
                    currentOnDismiss()
                    if (step.changed) {
                        currentOnViewport(step.viewport)
                    }
                }
            }
        }
    }
}

/**
 * Primary mouse or single-touch drag panning along the zoomed axis without interfering with
 * outer container scrolling when at Fit (`1x`).
 */
@Composable
internal fun Modifier.contextAxisDragPan(
    viewport: ContextAxisViewportState,
    axisHeightPx: Int,
    silenceGate: ContextAxisScrollSilenceGate,
    onDraggingChanged: (Boolean) -> Unit,
    onViewportChanged: (ContextAxisViewportState) -> Unit,
    onDismissHover: () -> Unit,
): Modifier {
    val currentViewport by rememberUpdatedState(viewport)
    val currentHeightPx by rememberUpdatedState(axisHeightPx)
    val currentOnDragging by rememberUpdatedState(onDraggingChanged)
    val currentOnViewport by rememberUpdatedState(onViewportChanged)
    val currentOnDismiss by rememberUpdatedState(onDismissHover)

    return pointerInput(silenceGate) {
        var activePointer: PointerId? = null
        var lastYPx = 0f
        var dragging = false

        fun resetDrag() {
            activePointer = null
            if (dragging) {
                dragging = false
                currentOnDragging(false)
            }
        }

        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val isPointerCancel =
                        (event.nativeEvent as? BrowserPointerEvent)?.type == "pointercancel"
                    if (isPointerCancel) {
                        resetDrag()
                        continue
                    }
                    when (event.type) {
                        PointerEventType.Press -> {
                            currentOnDismiss()
                            if (currentViewport.isFit || currentHeightPx <= 0) {
                                resetDrag()
                                continue
                            }
                            if (activePointer == null && event.changes.count { it.pressed } == 1) {
                                val down = event.changes.firstOrNull { it.changedToDown() }
                                if (down != null && (
                                        (down.type == PointerType.Mouse && event.buttons.isPrimaryPressed &&
                                            !event.buttons.isSecondaryPressed && !event.buttons.isTertiaryPressed) ||
                                            down.type == PointerType.Touch
                                        )
                                ) {
                                    activePointer = down.id
                                    lastYPx = down.position.y
                                }
                            } else {
                                resetDrag()
                            }
                        }
                        PointerEventType.Move -> {
                            val tracked = activePointer ?: continue
                            val change = event.changes.firstOrNull { it.id == tracked }
                            if (change == null ||
                                !change.pressed ||
                                (change.type == PointerType.Mouse && !event.buttons.isPrimaryPressed) ||
                                currentViewport.isFit ||
                                currentHeightPx <= 0
                            ) {
                                resetDrag()
                                continue
                            }
                            val deltaYPx = change.position.y - lastYPx
                            if (!dragging && abs(deltaYPx) < 2f) continue
                            if (!dragging) {
                                dragging = true
                                currentOnDragging(true)
                            }
                            lastYPx = change.position.y
                            change.consume()
                            silenceGate.markGesture()
                            currentOnDismiss()
                            val step = applyContextAxisViewportDragPan(
                                viewport = currentViewport,
                                pointerDeltaY = deltaYPx.toDouble(),
                                axisHeight = currentHeightPx.toDouble(),
                            )
                            if (step.changed) {
                                currentOnViewport(step.viewport)
                            }
                        }
                        PointerEventType.Release -> {
                            val tracked = activePointer
                            if (tracked != null && event.changes.any { it.id == tracked && !it.pressed }) {
                                resetDrag()
                            }
                        }
                        else -> Unit
                    }
                }
            }
        } finally {
            resetDrag()
        }
    }
}

/**
 * Axis-focused unmodified arrow/page panning (`pre-A.md` L141).
 * Never registers global shortcuts, never steals composer/editor focus, and never intercepts
 * Ctrl/Cmd/Alt/Shift combinations.
 */
@Composable
internal fun Modifier.contextAxisKeyboardPan(
    viewport: ContextAxisViewportState,
    silenceGate: ContextAxisScrollSilenceGate,
    onViewportChanged: (ContextAxisViewportState) -> Unit,
    onDismissHover: () -> Unit,
): Modifier {
    val currentViewport by rememberUpdatedState(viewport)
    val currentOnViewport by rememberUpdatedState(onViewportChanged)
    val currentOnDismiss by rememberUpdatedState(onDismissHover)
    var focused by remember { mutableStateOf(false) }

    return onFocusChanged { focused = it.isFocused }
        .kodexFocusRing(RoundedCornerShape(4.dp))
        .focusable()
        .onPreviewKeyEvent { event ->
            if (!focused || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            if (event.isCtrlPressed || event.isMetaPressed || event.isAltPressed || event.isShiftPressed) {
                return@onPreviewKeyEvent false
            }
            val fraction = when (event.key) {
                Key.DirectionUp -> -AxisKeyboardLineStepFraction
                Key.DirectionDown -> AxisKeyboardLineStepFraction
                Key.PageUp -> -AxisKeyboardPageStepFraction
                Key.PageDown -> AxisKeyboardPageStepFraction
                else -> return@onPreviewKeyEvent false
            }
            val step = panContextAxisViewportByFraction(currentViewport, fraction)
            if (!step.changed) return@onPreviewKeyEvent false
            silenceGate.markGesture()
            currentOnDismiss()
            currentOnViewport(step.viewport)
            true
        }
}

/**
 * Non-focusable left-anchored hover popup strictly placed to the left of the right sidebar with
 * a 4dp gap and a hard `>= 240dp x 120dp` space floor. Never flips right or covers the axis.
 *
 * Uses single-path natural body scroll reading (`R10c` L54 / `pre-cost.md` L163): scrolling reads
 * the active block first, arms at top/bottom edge, and steps to the adjacent block or adjacent
 * item in range only on a new same-direction gesture after `>= 180ms` quiet silence.
 */
@Composable
internal fun ComposeContextInspectionHoverPopup(
    host: ComposeContextInspectionHost,
    interaction: ContextInspectionHoverInteraction,
    state: ContextInspectionHoverPopupState,
    actions: ContextInspectionHoverPopupActions,
) {
    if (!interaction.isPlaced || !interaction.hasSufficientSpace) return
    val placed = (interaction.placement as? ComposeContextInspectionAxisPlacement)
        ?.takeIf { it.isPlaced && host.matchesPlacement(it) }
        ?: host.currentPlacement?.takeIf { it.isPlaced }
        ?: return
    val panelBounds = placed.panelBounds
    val axisBounds = placed.axisBounds

    val density = LocalDensity.current
    val windowSize = LocalWindowInfo.current.containerSize
    if (!computeHasSufficientLeftHoverSpace(panelBounds, axisBounds, windowSize, density.density)) {
        return
    }

    val gapPx = with(density) { ContextInspectionUiSpec.WebPopupGapDp.dp.roundToPx() }
    val marginPx = with(density) { PopupViewportMarginDp.dp.roundToPx() }
    val minWidthPx = with(density) { ContextInspectionUiSpec.WebPopupMinWidthDp.dp.roundToPx() }
    val minHeightPx = with(density) { ContextInspectionUiSpec.WebPopupMinHeightDp.dp.roundToPx() }
    val leftAnchorEdgePx = minOf(panelBounds.left, axisBounds.left).roundToInt()
    val availableLeftPx = (leftAnchorEdgePx - gapPx).coerceAtLeast(minWidthPx)
    val popupWidthDp = with(density) { availableLeftPx.toDp() }
        .coerceIn(ContextInspectionUiSpec.WebPopupMinWidthDp.dp, PopupMaxWidthDp.dp)
    val availableHeightPx = if (windowSize.height > 0) {
        (windowSize.height - marginPx * 2).coerceAtLeast(minHeightPx)
    } else {
        with(density) { 360.dp.roundToPx() }
    }
    val popupHeightDp = with(density) { availableHeightPx.toDp() }
        .coerceIn(ContextInspectionUiSpec.WebPopupMinHeightDp.dp, PopupMaxHeightDp.dp)

    val anchorWindowYPx = (axisBounds.top + (state.target.anchorY * density.density).toFloat()).roundToInt()
    val placement = remember(leftAnchorEdgePx, anchorWindowYPx, gapPx, marginPx) {
        LeftOnlyContextPopupPosition(
            leftAnchorEdgePx = leftAnchorEdgePx,
            anchorWindowYPx = anchorWindowYPx,
            gapPx = gapPx,
            verticalMarginPx = marginPx,
        )
    }

    val currentActions by rememberUpdatedState(actions)
    val currentState by rememberUpdatedState(state)
    val bodyScrollKey = remember(state.target.targetKey, state.body) { hoverBodyScrollKey(state) }
    val bodyScroll = key(state.target.targetKey, bodyScrollKey) { rememberScrollState() }
    val edgeTracker = remember(interaction) { HoverPopupEdgeScrollTracker() }
    var armedDirection by remember(interaction) { mutableIntStateOf(0) }
    var bottomAlignedApplied by remember(state.target.targetKey, bodyScrollKey) { mutableStateOf(false) }

    LaunchedEffect(state.target.targetKey, bodyScrollKey) {
        edgeTracker.resetForContentChange()
        armedDirection = 0
    }
    LaunchedEffect(state.target.targetKey, bodyScrollKey, state.alignToBottomOnOpen, bodyScroll.maxValue) {
        if (state.alignToBottomOnOpen) {
            if (!bottomAlignedApplied && bodyScroll.maxValue > 0) {
                bodyScroll.scrollTo(bodyScroll.maxValue)
                bottomAlignedApplied = true
            }
        } else if (bodyScroll.value > bodyScroll.maxValue) {
            bodyScroll.scrollTo(bodyScroll.maxValue)
        }
    }

    Popup(
        popupPositionProvider = placement,
        properties = PopupProperties(focusable = false),
    ) {
        DisposableEffect(interaction) {
            currentActions.onPopupMountChanged(true)
            onDispose {
                currentActions.onPopupMountChanged(false)
            }
        }
        val colors = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier
                .width(popupWidthDp)
                .height(popupHeightDp)
                .onPointerEvent(PointerEventType.Enter) { currentActions.onPopupHoverChanged(true) }
                .onPointerEvent(PointerEventType.Exit) { currentActions.onPopupHoverChanged(false) }
                .pointerInput(interaction) {
                    // Consume any unconsumed scroll inside the popup so wheel never leaks to the axis behind.
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                            if (event.type == PointerEventType.Scroll) {
                                event.changes.forEach { it.consume() }
                            }
                        }
                    }
                },
            shape = RoundedCornerShape(6.dp),
            color = colors.surfaceContainerHigh,
            border = BorderStroke(1.dp, colors.outlineVariant),
            shadowElevation = 8.dp,
        ) {
            Column(Modifier.fillMaxWidth()) {
                HoverPopupHeader(state)
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.7f))
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .contextHoverBodyEdgeWheel(
                            scrollState = bodyScroll,
                            tracker = edgeTracker,
                            readState = { currentState },
                            onArmedChanged = { armedDirection = it },
                            onStepBlock = { forward -> currentActions.onStepBlock(forward) },
                            onStepItemInRange = { forward -> currentActions.onStepItemInRange(forward) },
                        ),
                ) {
                    HoverPopupBodyContent(
                        body = state.body,
                        disclosureNote = state.disclosureNote,
                        scrollState = bodyScroll,
                        onRetryBody = actions.onRetryBody,
                    )
                }
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.7f))
                HoverPopupFooter(
                    state = state,
                    armedDirection = armedDirection,
                )
            }
        }
    }
}

@Composable
private fun HoverPopupHeader(state: ContextInspectionHoverPopupState) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceContainer)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = state.target.title,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = state.ordinalLabel,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = state.metricLabel,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = state.provenanceLabel,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val subtitle = state.subtitle
        if (!subtitle.isNullOrBlank() && !state.provenanceLabel.contains(subtitle)) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun HoverPopupBodyContent(
    body: ContextInspectionHoverBodyState,
    disclosureNote: String?,
    scrollState: ScrollState,
    onRetryBody: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val mono = browserMonospaceFontFamily()
    val effectiveDisclosure = disclosureNote
        ?: (body as? ContextInspectionHoverBodyState.LocalTemplate)?.disclosureNote
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(scrollState)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (!effectiveDisclosure.isNullOrBlank()) {
            Text(
                text = effectiveDisclosure,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
        when (body) {
            ContextInspectionHoverBodyState.Loading -> {
                Text(
                    text = "Loading item content...",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            is ContextInspectionHoverBodyState.TextBlock -> {
                if (body.text.isEmpty() && body.totalUtf16 == 0) {
                    Text(
                        text = "(Empty text)",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    KodexSelectionContainer(Modifier.fillMaxWidth()) {
                        Text(
                            text = body.text,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = mono,
                            color = colors.onSurface,
                        )
                    }
                }
            }
            is ContextInspectionHoverBodyState.LocalTemplate -> {
                if (body.text.isEmpty() && body.totalUtf16 == 0) {
                    Text(
                        text = "(Empty text)",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    KodexSelectionContainer(Modifier.fillMaxWidth()) {
                        Text(
                            text = body.text,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = mono,
                            color = colors.onSurface,
                        )
                    }
                }
            }
            ContextInspectionHoverBodyState.IdentityMarker -> {
                Text(
                    text = "Target agent identity marker (zero measured area; rendered dynamically at request time).",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            is ContextInspectionHoverBodyState.Restricted -> {
                Text(
                    text = body.explanation,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            is ContextInspectionHoverBodyState.Media -> {
                Text(
                    text = body.explanation,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            ContextInspectionHoverBodyState.Unknown -> {
                Text(
                    text = "Unknown item format (content not displayed).",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            ContextInspectionHoverBodyState.InsufficientSpace -> {
                Text(
                    text = ContextInspectionUiSpec.InsufficientHoverSpaceLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            ContextInspectionHoverBodyState.SnapshotUnavailable -> {
                Text(
                    text = "Current workspace snapshot is no longer available. Read current sources again.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            ContextInspectionHoverBodyState.SourceUnavailable -> {
                Text(
                    text = "This workspace source is no longer available.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            ContextInspectionHoverBodyState.LoadFailed -> {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Failed to load item content.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                    )
                    if (onRetryBody != null) {
                        CompactTextButton(onClick = onRetryBody) {
                            Text(ContextInspectionUiSpec.RetryLabel)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HoverPopupFooter(
    state: ContextInspectionHoverPopupState,
    armedDirection: Int,
) {
    val colors = MaterialTheme.colorScheme
    val hintText = remember(state, armedDirection) {
        resolveHoverFooterHint(state, armedDirection)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp)
            .background(colors.surfaceContainer)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = hintText,
            style = MaterialTheme.typography.labelSmall,
            color = if (armedDirection != 0) colors.primary else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun resolveHoverFooterHint(
    state: ContextInspectionHoverPopupState,
    armedDirection: Int,
): String {
    if (armedDirection != 0) {
        val forward = armedDirection > 0
        val action = nextEdgeStepAction(state, forward)
        return when (action) {
            EdgeStepAction.NextBlock -> "At end of block · Scroll again for next block"
            EdgeStepAction.PreviousBlock -> "At start of block · Scroll again for previous block"
            EdgeStepAction.NextItem -> "At end · Scroll again for next item"
            EdgeStepAction.PreviousItem -> "At start · Scroll again for previous item"
            EdgeStepAction.None -> state.footerHintLabel.orEmpty()
        }
    }
    return state.footerHintLabel.orEmpty()
}

private enum class EdgeStepAction {
    None,
    NextBlock,
    PreviousBlock,
    NextItem,
    PreviousItem,
}

private fun nextEdgeStepAction(
    state: ContextInspectionHoverPopupState,
    forward: Boolean,
): EdgeStepAction {
    when (val body = state.body) {
        ContextInspectionHoverBodyState.Loading -> return EdgeStepAction.None
        is ContextInspectionHoverBodyState.TextBlock -> {
            if (forward && body.hasNextBlock) return EdgeStepAction.NextBlock
            if (!forward && body.hasPreviousBlock) return EdgeStepAction.PreviousBlock
        }
        is ContextInspectionHoverBodyState.LocalTemplate -> {
            if (forward && body.hasNextBlock) return EdgeStepAction.NextBlock
            if (!forward && body.hasPreviousBlock) return EdgeStepAction.PreviousBlock
        }
        else -> Unit
    }
    val hasAdjacentItem = if (forward) {
        state.target.currentEntryIndex + 1 < state.target.range.endExclusive
    } else {
        state.target.currentEntryIndex > state.target.range.startInclusive
    }
    if (!hasAdjacentItem) return EdgeStepAction.None
    return if (forward) EdgeStepAction.NextItem else EdgeStepAction.PreviousItem
}

private class HoverPopupEdgeScrollTracker {
    private var lastWheelMark: TimeMark? = null
    private var contentOpenedMark: TimeMark = TimeSource.Monotonic.markNow()
    var armedDirection: Int = 0
        private set

    fun resetForContentChange() {
        contentOpenedMark = TimeSource.Monotonic.markNow()
        armedDirection = 0
    }

    fun clearArm() {
        armedDirection = 0
    }

    /**
     * Evaluates a vertical wheel event occurring while the body is already at the top/bottom edge.
     * Returns `true` iff this event should fire a single discrete block/item step.
     */
    fun onEdgeWheel(direction: Int, bodyHasScrollRange: Boolean): Boolean {
        val now = TimeSource.Monotonic.markNow()
        val silence = ContextInspectionUiSpec.WebScrollEdgeSilenceMillis.milliseconds
        val quietSinceLastWheel = lastWheelMark?.let { it.elapsedNow() >= silence } ?: true
        val quietSinceOpen = contentOpenedMark.elapsedNow() >= silence
        lastWheelMark = now

        if (bodyHasScrollRange) {
            if (armedDirection == direction && quietSinceLastWheel) {
                armedDirection = 0
                return true
            }
            armedDirection = direction
            return false
        }
        // Non-scrollable short item or placeholder: already at both edges; allow a single discrete
        // step only after the 180ms quiet interval so momentum from prior scrolls never skips items.
        if (quietSinceLastWheel && quietSinceOpen) {
            armedDirection = 0
            return true
        }
        armedDirection = direction
        return false
    }

    fun recordNonEdgeWheel() {
        lastWheelMark = TimeSource.Monotonic.markNow()
        armedDirection = 0
    }
}

@Composable
private fun Modifier.contextHoverBodyEdgeWheel(
    scrollState: ScrollState,
    tracker: HoverPopupEdgeScrollTracker,
    readState: () -> ContextInspectionHoverPopupState,
    onArmedChanged: (Int) -> Unit,
    onStepBlock: (Boolean) -> Unit,
    onStepItemInRange: (Boolean) -> Unit,
): Modifier {
    val currentScroll by rememberUpdatedState(scrollState)
    val currentReadState by rememberUpdatedState(readState)
    val currentOnArmed by rememberUpdatedState(onArmedChanged)
    val currentOnStepBlock by rememberUpdatedState(onStepBlock)
    val currentOnStepItem by rememberUpdatedState(onStepItemInRange)

    return pointerInput(tracker) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Scroll) continue
                val nativeWheel = event.nativeEvent as? WheelEvent
                val dy = if (nativeWheel != null) {
                    if (!nativeWheel.isTrusted) continue
                    val dx = nativeWheel.deltaX
                    val y = nativeWheel.deltaY
                    if (!dx.isFinite() || !y.isFinite() || y == 0.0 || abs(y) <= abs(dx)) continue
                    y
                } else {
                    val y = event.changes.fold(0.0) { acc, c -> acc + c.scrollDelta.y.toDouble() }
                    if (!y.isFinite() || y == 0.0) continue
                    y
                }
                val direction = if (dy > 0.0) 1 else -1
                val forward = direction > 0
                val scroll = currentScroll
                val atEdge = if (forward) !scroll.canScrollForward else !scroll.canScrollBackward
                if (!atEdge) {
                    tracker.recordNonEdgeWheel()
                    currentOnArmed(0)
                    continue
                }
                // Consume at edge so the underlying axis or page never scrolls.
                event.changes.forEach { it.consume() }
                val popupState = currentReadState()
                val action = nextEdgeStepAction(popupState, forward)
                if (action == EdgeStepAction.None) {
                    tracker.clearArm()
                    currentOnArmed(0)
                    continue
                }
                val shouldStep = tracker.onEdgeWheel(
                    direction = direction,
                    bodyHasScrollRange = scroll.maxValue > 0,
                )
                currentOnArmed(tracker.armedDirection)
                if (shouldStep) {
                    when (action) {
                        EdgeStepAction.NextBlock -> currentOnStepBlock(true)
                        EdgeStepAction.PreviousBlock -> currentOnStepBlock(false)
                        EdgeStepAction.NextItem -> currentOnStepItem(true)
                        EdgeStepAction.PreviousItem -> currentOnStepItem(false)
                        EdgeStepAction.None -> Unit
                    }
                }
            }
        }
    }
}

private fun hoverBodyScrollKey(state: ContextInspectionHoverPopupState): Any = when (val body = state.body) {
    is ContextInspectionHoverBodyState.TextBlock -> "block:${body.block}:${body.startUtf16}:${body.totalUtf16}"
    is ContextInspectionHoverBodyState.LocalTemplate ->
        "template:${body.template}:${body.clientVersion}:${body.block}:${body.startUtf16}:${body.totalUtf16}"
    else -> body::class
}

/**
 * Strictly left-only popup placement for the right-sidebar Context Inspection axis.
 * Never flips to the right side and never overlaps [leftAnchorEdgePx].
 */
private class LeftOnlyContextPopupPosition(
    private val leftAnchorEdgePx: Int,
    private val anchorWindowYPx: Int,
    private val gapPx: Int,
    private val verticalMarginPx: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = (leftAnchorEdgePx - gapPx - popupContentSize.width).coerceAtLeast(0)
        val maxY = (windowSize.height - popupContentSize.height - verticalMarginPx).coerceAtLeast(0)
        val minY = verticalMarginPx.coerceAtMost(maxY)
        val desiredY = anchorWindowYPx - popupContentSize.height / 2
        val y = desiredY.coerceIn(minY, maxY)
        return IntOffset(x, y)
    }
}

private fun Rect?.isUsableRect(): Boolean =
    this != null && width > 0f && height > 0f && left.isFinite() && top.isFinite()
