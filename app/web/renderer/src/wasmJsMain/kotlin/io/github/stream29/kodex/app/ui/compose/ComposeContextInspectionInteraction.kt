@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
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
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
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
import io.github.stream29.kodex.cli.app.ContextAxisKeyCommand
import io.github.stream29.kodex.cli.app.ContextAxisViewportState
import io.github.stream29.kodex.cli.app.ContextAxisWheelMode
import io.github.stream29.kodex.cli.app.ContextBlockContentIdentity
import io.github.stream29.kodex.cli.app.ContextBlockLineHighlight
import io.github.stream29.kodex.cli.app.ContextBlockLineIndex
import io.github.stream29.kodex.cli.app.ContextBlockSelection
import io.github.stream29.kodex.cli.app.ContextInspectionAxisPlacement
import io.github.stream29.kodex.cli.app.ContextInspectionHoverBodyState
import io.github.stream29.kodex.cli.app.ContextInspectionHoverBodyStyle
import io.github.stream29.kodex.cli.app.ContextInspectionHoverInteraction
import io.github.stream29.kodex.cli.app.ContextInspectionHoverPopupActions
import io.github.stream29.kodex.cli.app.ContextInspectionHoverPopupState
import io.github.stream29.kodex.cli.app.ContextInspectionUiSpec
import io.github.stream29.kodex.cli.app.LocalContextInspectionHostEnvironment
import io.github.stream29.kodex.cli.app.applyContextAxisKeyCommand
import io.github.stream29.kodex.cli.app.applyContextAxisViewportDragPan
import io.github.stream29.kodex.cli.app.applyContextAxisViewportWebWheel
import io.github.stream29.kodex.cli.app.resolveContextAxisKeyCommand
import io.github.stream29.kodex.app.web.renderer.ui.BrowserDocumentExt
import io.github.stream29.kodex.app.web.renderer.ui.BrowserGlobal
import io.github.stream29.kodex.app.web.renderer.ui.JsFunctionClass
import io.github.stream29.kodex.app.web.renderer.ui.isBrowserDocumentHidden
import io.github.stream29.kodex.cli.app.zoomContextAxisViewportAtAnchor
import kotlin.js.unsafeCast
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.events.MouseEvent
import org.w3c.dom.events.WheelEvent
import org.w3c.dom.pointerevents.PointerEvent as BrowserPointerEvent

private const val AxisKeyboardLineStepFraction: Double = 0.15
private const val AxisKeyboardPageStepFraction: Double = 0.85
private const val PopupMaxWidthDp: Int = 460
private const val PopupMaxHeightDp: Int = 420
private const val PopupViewportMarginDp: Int = 8
private const val PinchMinDistancePx: Double = 4.0
private const val MultiClickTimeoutMillis: Long = 350L
private const val LongPressTimeoutMillis: Long = 400L
private const val SelectionEdgeAutoScrollZoneDp: Int = 24
private const val SelectionMaxAutoScrollDpPerSec: Float = 440f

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

internal fun queryBrowserSupportsHover(): Boolean =
    if (BrowserGlobal.window != null && BrowserGlobal.matchMediaRef is JsFunctionClass) {
        window.matchMedia("(any-hover: hover)").matches
    } else {
        true
    }

internal fun queryBrowserWindowFocused(): Boolean {
    if (BrowserGlobal.document == null) return true
    if (isBrowserDocumentHidden()) return false
    val hasFocusFn = document.unsafeCast<BrowserDocumentExt>().hasFocusRef is JsFunctionClass
    return !hasFocusFn || document.hasFocus()
}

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
 * container. Consumes synchronously only when [applyContextAxisViewportWebWheel] accepts the event
 * so Skiko calls `preventDefault()` without registering a second DOM listener.
 */
@Composable
internal fun Modifier.contextAxisWebWheel(
    viewport: ContextAxisViewportState,
    axisHeightPx: Int,
    density: Float,
    isDragging: Boolean,
    isInteractionBlocked: Boolean,
    silenceGate: ContextAxisScrollSilenceGate,
    onViewportChanged: (ContextAxisViewportState) -> Unit,
    onDismissHover: () -> Unit,
): Modifier {
    val currentViewport by rememberUpdatedState(viewport)
    val currentHeightPx by rememberUpdatedState(axisHeightPx)
    val currentDensity by rememberUpdatedState(density)
    val currentDragging by rememberUpdatedState(isDragging)
    val currentBlocked by rememberUpdatedState(isInteractionBlocked)
    val currentOnViewport by rememberUpdatedState(onViewportChanged)
    val currentOnDismiss by rememberUpdatedState(onDismissHover)

    return pointerInput(silenceGate) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (currentBlocked) continue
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
 * Unified mouse drag and multi-touch single-drag / two-finger pinch gesture handler modeled on
 * `MediaViewport` (§4):
 * - Focuses the axis on primary press or touch (including at Fit `1x`) without stealing focus on open.
 * - Tracks up to two touch pointers even at Fit (`1x`); single touch at Fit yields to outer scrolling.
 * - Single touch when zoomed pans vertically; two fingers scale by 2D distance ratio and translate by
 *   vertical centroid delta simultaneously; finger-set changes reset the baseline without jumping.
 * - Consumes only after taking over; never simulates hover; reports gesture active state cleanly on
 *   start, end, cancel, blur, occlusion, and unmount.
 */
@Composable
internal fun Modifier.contextAxisPointerGestures(
    viewport: ContextAxisViewportState,
    axisHeightPx: Int,
    isInteractionBlocked: Boolean,
    focusRequester: FocusRequester,
    silenceGate: ContextAxisScrollSilenceGate,
    onGestureActiveChanged: (active: Boolean, userInitiated: Boolean) -> Unit,
    onViewportChanged: (ContextAxisViewportState) -> Unit,
    onDismissHover: () -> Unit,
): Modifier {
    val currentViewport by rememberUpdatedState(viewport)
    val currentHeightPx by rememberUpdatedState(axisHeightPx)
    val currentBlocked by rememberUpdatedState(isInteractionBlocked)
    val currentOnGestureActive by rememberUpdatedState(onGestureActiveChanged)
    val currentOnViewport by rememberUpdatedState(onViewportChanged)
    val currentOnDismiss by rememberUpdatedState(onDismissHover)

    return pointerInput(silenceGate, focusRequester) {
        // Track ALL currently pressed touch pointers (not capped at 2) so lifting one finger while
        // a 3rd+ finger is already down seamlessly rebuilds the 2-finger pinch baseline (#9).
        val allPressedTouches = LinkedHashMap<Long, Offset>()
        var pinchPairIds: Pair<Long, Long>? = null
        var singleTouchAnchorY = 0f
        var touchTakeover = false
        var activeMousePointer: PointerId? = null
        var lastMouseY = 0f
        var mouseDragging = false
        var reportedActive = false

        fun syncActive(userInitiated: Boolean) {
            val next = mouseDragging || touchTakeover
            if (next != reportedActive) {
                reportedActive = next
                currentOnGestureActive(next, userInitiated)
            }
        }

        fun pickPinchPair(): Pair<Long, Long>? {
            if (allPressedTouches.size < 2) return null
            val existing = pinchPairIds
            if (existing != null && existing.first in allPressedTouches && existing.second in allPressedTouches) {
                return existing
            }
            val survivingFirst = existing?.let {
                when {
                    it.first in allPressedTouches -> it.first
                    it.second in allPressedTouches -> it.second
                    else -> null
                }
            }
            val keys = allPressedTouches.keys
            val firstId = survivingFirst ?: keys.first()
            val secondId = keys.firstOrNull { it != firstId } ?: return null
            return Pair(firstId, secondId)
        }

        fun resetMouse(userInitiated: Boolean) {
            activeMousePointer = null
            mouseDragging = false
            syncActive(userInitiated)
        }

        fun resetAll() {
            allPressedTouches.clear()
            pinchPairIds = null
            touchTakeover = false
            activeMousePointer = null
            mouseDragging = false
            syncActive(userInitiated = false)
        }

        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    if (currentBlocked) {
                        resetAll()
                        continue
                    }
                    val isPointerCancel =
                        (event.nativeEvent as? BrowserPointerEvent)?.type == "pointercancel"
                    if (isPointerCancel) {
                        resetAll()
                        continue
                    }

                    // Primary mouse press or touch down focuses the axis (even at Fit) and clears hover.
                    val hasPrimaryMouseDown = event.changes.any {
                        it.changedToDown() && it.pressed && it.type == PointerType.Mouse &&
                            event.buttons.isPrimaryPressed && !event.buttons.isSecondaryPressed && !event.buttons.isTertiaryPressed
                    }
                    val hasTouchDown = event.changes.any {
                        it.changedToDown() && it.pressed && it.type == PointerType.Touch
                    }
                    if (hasPrimaryMouseDown || hasTouchDown) {
                        currentOnDismiss()
                        runCatching { focusRequester.requestFocus() }
                    }

                    val hasTouchChanges = event.changes.any { it.type == PointerType.Touch }
                    if (hasTouchChanges || allPressedTouches.isNotEmpty()) {
                        resetMouse(userInitiated = false)
                        var touchSetChanged = false

                        // 1. Remove released touches and keep track of finger-set transitions.
                        for (change in event.changes) {
                            if (change.type != PointerType.Touch) continue
                            if (!change.pressed && allPressedTouches.remove(change.id.value) != null) {
                                touchSetChanged = true
                                if (touchTakeover) change.consume()
                            }
                        }

                        // Sync any already-pressed touch pointer missing from the map defensively.
                        for (change in event.changes) {
                            if (change.type != PointerType.Touch || !change.pressed || change.changedToDown()) continue
                            val id = change.id.value
                            if (id !in allPressedTouches) {
                                allPressedTouches[id] = change.position
                                touchSetChanged = true
                            }
                        }

                        // 2. If finger set changed on lift/handoff, rebuild baseline cleanly without jumping.
                        if (touchSetChanged) {
                            for (change in event.changes) {
                                if (change.type != PointerType.Touch || !change.pressed || change.changedToDown()) continue
                                val id = change.id.value
                                if (id in allPressedTouches) {
                                    allPressedTouches[id] = change.position
                                    if (touchTakeover) change.consume()
                                }
                            }
                            when {
                                allPressedTouches.size >= 2 -> {
                                    pinchPairIds = pickPinchPair()
                                    touchTakeover = true
                                }
                                allPressedTouches.size == 1 -> {
                                    pinchPairIds = null
                                    singleTouchAnchorY = allPressedTouches.values.first().y
                                    if (currentViewport.isFit) {
                                        touchTakeover = false
                                    }
                                }
                                else -> {
                                    pinchPairIds = null
                                    touchTakeover = false
                                }
                            }
                            syncActive(userInitiated = true)
                        } else {
                            // Apply batched move for already-tracked touches (keep ALL pressed positions fresh).
                            var touchUpdates: MutableMap<Long, Offset>? = null
                            val movedTouchChanges = mutableListOf<androidx.compose.ui.input.pointer.PointerInputChange>()
                            for (change in event.changes) {
                                if (change.type != PointerType.Touch || !change.pressed || change.changedToDown()) continue
                                val id = change.id.value
                                if (id in allPressedTouches) {
                                    val map = touchUpdates ?: LinkedHashMap<Long, Offset>().also { touchUpdates = it }
                                    map[id] = change.position
                                    movedTouchChanges.add(change)
                                }
                            }
                            val updates = touchUpdates
                            if (updates != null && currentHeightPx > 0) {
                                if (allPressedTouches.size >= 2) {
                                    val pair = pickPinchPair()
                                    pinchPairIds = pair
                                    if (pair != null) {
                                        val beforeA = allPressedTouches.getValue(pair.first)
                                        val beforeB = allPressedTouches.getValue(pair.second)
                                        val beforeDist = hypot(
                                            (beforeB.x - beforeA.x).toDouble(),
                                            (beforeB.y - beforeA.y).toDouble(),
                                        )
                                        val beforeCenterY = (beforeA.y.toDouble() + beforeB.y.toDouble()) * 0.5

                                        for ((id, pos) in updates) {
                                            allPressedTouches[id] = pos
                                        }

                                        val afterA = allPressedTouches.getValue(pair.first)
                                        val afterB = allPressedTouches.getValue(pair.second)
                                        val afterDist = hypot(
                                            (afterB.x - afterA.x).toDouble(),
                                            (afterB.y - afterA.y).toDouble(),
                                        )
                                        val afterCenterY = (afterA.y.toDouble() + afterB.y.toDouble()) * 0.5

                                        touchTakeover = true
                                        syncActive(userInitiated = true)
                                        movedTouchChanges.forEach { it.consume() }
                                        silenceGate.markGesture()
                                        currentOnDismiss()

                                        if (pair.first in updates || pair.second in updates) {
                                            var nextViewport = currentViewport
                                            var changed = false
                                            if (beforeDist >= PinchMinDistancePx &&
                                                afterDist >= PinchMinDistancePx &&
                                                nextViewport.canZoomOrPan
                                            ) {
                                                val ratio = afterDist / beforeDist
                                                val anchorRatio = (beforeCenterY / currentHeightPx.toDouble()).coerceIn(0.0, 1.0)
                                                val zoomStep = zoomContextAxisViewportAtAnchor(
                                                    viewport = nextViewport,
                                                    zoomFactor = ratio,
                                                    anchorRatio = anchorRatio,
                                                    consumeAtLimit = true,
                                                )
                                                if (zoomStep.changed) {
                                                    nextViewport = zoomStep.viewport
                                                    changed = true
                                                }
                                            }
                                            val deltaCenterY = afterCenterY - beforeCenterY
                                            if (deltaCenterY.isFinite() && deltaCenterY != 0.0 && !nextViewport.isFit) {
                                                val panStep = applyContextAxisViewportDragPan(
                                                    viewport = nextViewport,
                                                    pointerDeltaY = deltaCenterY,
                                                    axisHeight = currentHeightPx.toDouble(),
                                                )
                                                if (panStep.changed) {
                                                    nextViewport = panStep.viewport
                                                    changed = true
                                                }
                                            }
                                            if (changed) {
                                                currentOnViewport(nextViewport)
                                            }
                                        }
                                    }
                                } else if (allPressedTouches.size == 1) {
                                    val entry = allPressedTouches.entries.first()
                                    val id = entry.key
                                    val beforePos = entry.value
                                    val afterPos = updates[id]
                                    if (afterPos != null) {
                                        allPressedTouches[id] = afterPos
                                        if (currentViewport.isFit) {
                                            // Single finger at Fit: do not take over or consume; allow outer scroll.
                                            singleTouchAnchorY = afterPos.y
                                            if (touchTakeover) {
                                                touchTakeover = false
                                                syncActive(userInitiated = false)
                                            }
                                        } else {
                                            val deltaY = afterPos.y - beforePos.y
                                            if (!touchTakeover && abs(afterPos.y - singleTouchAnchorY) >= 2f) {
                                                touchTakeover = true
                                                syncActive(userInitiated = true)
                                            }
                                            if (touchTakeover) {
                                                movedTouchChanges.forEach { it.consume() }
                                                silenceGate.markGesture()
                                                currentOnDismiss()
                                                val panStep = applyContextAxisViewportDragPan(
                                                    viewport = currentViewport,
                                                    pointerDeltaY = deltaY.toDouble(),
                                                    axisHeight = currentHeightPx.toDouble(),
                                                )
                                                if (panStep.changed) {
                                                    currentOnViewport(panStep.viewport)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 3. Admit ALL newly downed touches (even 3rd+ finger) so finger handoff never drops a live pointer.
                        for (change in event.changes) {
                            if (change.type != PointerType.Touch || !change.changedToDown() || !change.pressed) continue
                            val id = change.id.value
                            allPressedTouches[id] = change.position
                            if (allPressedTouches.size == 1) {
                                pinchPairIds = null
                                singleTouchAnchorY = change.position.y
                            } else {
                                if (pinchPairIds == null) {
                                    pinchPairIds = pickPinchPair()
                                }
                                // 2nd+ finger landed: take over immediately for pinch and consume.
                                touchTakeover = true
                                syncActive(userInitiated = true)
                                silenceGate.markGesture()
                                currentOnDismiss()
                                change.consume()
                            }
                        }
                        continue
                    }

                    // Mouse drag panning when zoomed.
                    when (event.type) {
                        PointerEventType.Press -> {
                            if (currentViewport.isFit || currentHeightPx <= 0) {
                                resetMouse(userInitiated = false)
                                continue
                            }
                            if (activeMousePointer == null && event.changes.count { it.pressed } == 1) {
                                val down = event.changes.firstOrNull { it.changedToDown() }
                                if (down != null &&
                                    down.type == PointerType.Mouse &&
                                    event.buttons.isPrimaryPressed &&
                                    !event.buttons.isSecondaryPressed &&
                                    !event.buttons.isTertiaryPressed
                                ) {
                                    activeMousePointer = down.id
                                    lastMouseY = down.position.y
                                }
                            } else {
                                resetMouse(userInitiated = false)
                            }
                        }
                        PointerEventType.Move -> {
                            val tracked = activeMousePointer ?: continue
                            val change = event.changes.firstOrNull { it.id == tracked }
                            if (change == null ||
                                !change.pressed ||
                                !event.buttons.isPrimaryPressed ||
                                currentViewport.isFit ||
                                currentHeightPx <= 0
                            ) {
                                resetMouse(userInitiated = false)
                                continue
                            }
                            val deltaYPx = change.position.y - lastMouseY
                            if (!mouseDragging && abs(deltaYPx) < 2f) continue
                            if (!mouseDragging) {
                                mouseDragging = true
                                syncActive(userInitiated = true)
                            }
                            lastMouseY = change.position.y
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
                            val tracked = activeMousePointer
                            if (tracked != null && event.changes.any { it.id == tracked && !it.pressed }) {
                                resetMouse(userInitiated = true)
                            }
                        }
                        else -> Unit
                    }
                }
            }
        } finally {
            resetAll()
        }
    }
}

/**
 * Axis-focused keyboard controls (`+`/Shift+=, `-`, `0`, ArrowUp/Down, PageUp/Down; §4).
 * Focusable even at Fit (`1x`), never steals focus on panel open, prioritizes zoom/Fit commands
 * ahead of Shift/Fit filters via [resolveContextAxisKeyCommand], and ignores IME composition and
 * global modifier combinations (`Ctrl`/`Meta`/`Alt`).
 */
@Composable
internal fun Modifier.contextAxisKeyboardControl(
    viewport: ContextAxisViewportState,
    focusRequester: FocusRequester,
    isInteractionBlocked: Boolean,
    silenceGate: ContextAxisScrollSilenceGate,
    onViewportChanged: (ContextAxisViewportState) -> Unit,
    onZoomStep: (Boolean) -> Unit,
    onResetFit: () -> Unit,
    onDismissHover: () -> Unit,
): Modifier {
    val currentViewport by rememberUpdatedState(viewport)
    val currentBlocked by rememberUpdatedState(isInteractionBlocked)
    val currentOnViewport by rememberUpdatedState(onViewportChanged)
    val currentOnZoomStep by rememberUpdatedState(onZoomStep)
    val currentOnResetFit by rememberUpdatedState(onResetFit)
    val currentOnDismiss by rememberUpdatedState(onDismissHover)
    var focused by remember { mutableStateOf(false) }
    val imeState = rememberWindowImeCompositionState(active = focused)

    return focusRequester(focusRequester)
        .onFocusChanged { focused = it.isFocused }
        .kodexFocusRing(RoundedCornerShape(4.dp))
        .focusable()
        .onPreviewKeyEvent { event ->
            if (!focused || currentBlocked || event.type != KeyEventType.KeyDown) {
                return@onPreviewKeyEvent false
            }
            val codePoint = event.utf16CodePoint
            val character = if (codePoint in 1..Char.MAX_VALUE.code) codePoint.toChar() else null
            val command = resolveContextAxisKeyCommand(
                character = character,
                isEqualsKey = event.key == Key.Equals,
                isPlusKey = event.key == Key.Plus || event.key == Key.NumPadAdd,
                isMinusKey = event.key == Key.Minus || event.key == Key.NumPadSubtract,
                isZeroKey = event.key == Key.Zero || event.key == Key.NumPad0,
                isArrowUp = event.key == Key.DirectionUp,
                isArrowDown = event.key == Key.DirectionDown,
                isPageUp = event.key == Key.PageUp,
                isPageDown = event.key == Key.PageDown,
                ctrlPressed = event.isCtrlPressed,
                metaPressed = event.isMetaPressed,
                altPressed = event.isAltPressed,
                shiftPressed = event.isShiftPressed,
                isImeComposing = imeState.isComposing,
            ) ?: return@onPreviewKeyEvent false

            when (command) {
                ContextAxisKeyCommand.ZoomIn -> {
                    val step = applyContextAxisKeyCommand(currentViewport, command)
                    silenceGate.markGesture()
                    currentOnDismiss()
                    if (step.changed) currentOnZoomStep(true)
                    step.consumed
                }
                ContextAxisKeyCommand.ZoomOut -> {
                    val step = applyContextAxisKeyCommand(currentViewport, command)
                    silenceGate.markGesture()
                    currentOnDismiss()
                    if (step.changed) currentOnZoomStep(false)
                    step.consumed
                }
                ContextAxisKeyCommand.ResetFit -> {
                    silenceGate.markGesture()
                    currentOnDismiss()
                    currentOnResetFit()
                    true
                }
                ContextAxisKeyCommand.PanUp,
                ContextAxisKeyCommand.PanDown,
                ContextAxisKeyCommand.PageUp,
                ContextAxisKeyCommand.PageDown,
                -> {
                    val step = applyContextAxisKeyCommand(
                        viewport = currentViewport,
                        command = command,
                        lineStepFraction = AxisKeyboardLineStepFraction,
                        pageStepFraction = AxisKeyboardPageStepFraction,
                    )
                    if (!step.changed) return@onPreviewKeyEvent false
                    silenceGate.markGesture()
                    currentOnDismiss()
                    currentOnViewport(step.viewport)
                    true
                }
            }
        }
}

private class WindowImeCompositionState {
    var composing: Boolean = false
    var keyDownComposing: Boolean = false
    val isComposing: Boolean
        get() = composing || keyDownComposing
}

@Composable
private fun rememberWindowImeCompositionState(active: Boolean): WindowImeCompositionState {
    val state = remember { WindowImeCompositionState() }
    DisposableEffect(active, state) {
        if (!active) {
            state.composing = false
            state.keyDownComposing = false
            return@DisposableEffect onDispose {}
        }
        val onCompositionStart: (Event) -> Unit = { state.composing = true }
        val onCompositionEnd: (Event) -> Unit = {
            state.composing = false
            state.keyDownComposing = false
        }
        val onKeyDown: (Event) -> Unit = { event ->
            if (event is KeyboardEvent) {
                state.keyDownComposing = event.isComposing || event.keyCode == 229
            }
        }
        val onBlur: (Event) -> Unit = {
            state.composing = false
            state.keyDownComposing = false
        }
        window.addEventListener("compositionstart", onCompositionStart, true)
        window.addEventListener("compositionend", onCompositionEnd, true)
        window.addEventListener("keydown", onKeyDown, true)
        window.addEventListener("blur", onBlur)
        onDispose {
            window.removeEventListener("compositionstart", onCompositionStart, true)
            window.removeEventListener("compositionend", onCompositionEnd, true)
            window.removeEventListener("keydown", onKeyDown, true)
            window.removeEventListener("blur", onBlur)
            state.composing = false
            state.keyDownComposing = false
        }
    }
    return state
}

private class MountedLineLayout(
    var layout: TextLayoutResult? = null,
    var coordinates: LayoutCoordinates? = null,
)

private class HoverSelectionFocusArm {
    var armed: Boolean = false
    var focused: Boolean = false
}

private enum class SelectionDragGranularity {
    Character,
    Word,
    Line,
}

private class SelectionDragAnchorState {
    var mode: SelectionDragGranularity = SelectionDragGranularity.Character
    var anchorStart: Int = 0
    var anchorEnd: Int = 0
}

/**
 * Non-focusing left-anchored hover popup strictly placed to the left of the right sidebar with
 * a 4dp gap and a hard `>= 240dp x 120dp` space floor (§6, §6.1, §6.2).
 *
 * - Fixes only the first title line so narrow heights keep partitioned metadata, body, errors, and
 *   Retry reachable inside one virtualized [LazyColumn] keyed by stable [ContextBlockContentIdentity].
 * - Reverse-bottom positioning starts from the final logical line and adjusts directly by
 *   `(lastItem.size - viewportHeight)` if the last line exceeds viewport height.
 * - Selection is anchored to UTF-16 block offsets independent of recycled lazy rows, supports drag,
 *   double-click word selection, long-press, cross-viewport edge auto-scroll within the current block,
 *   in-popup self-managed `Copy` (no `openMenu`, no second Popup, not in title/toolbar), and locally
 *   focused `Ctrl+C`/`Cmd+C` calling `copyWebClipboard` directly inside the user event.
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

    val hostEnv = LocalContextInspectionHostEnvironment.current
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
    val currentHostEnv by rememberUpdatedState(hostEnv)
    val coroutineScope = rememberCoroutineScope()

    val blockIdentity = state.blockIdentity
    val listKey = remember(blockIdentity, state.target.targetKey, state.body) {
        blockIdentity ?: hoverFallbackScrollKey(state)
    }
    val listState = key(listKey) { rememberLazyListState() }
    val edgeTracker = remember(interaction) { HoverPopupEdgeScrollTracker() }
    var armedDirection by remember(interaction) { mutableIntStateOf(0) }

    // Block-anchored selection state (survives prefix shifts & LazyColumn row recycling; §6.1, §6.2).
    val lineLayouts = remember(interaction) { mutableMapOf<Int, MountedLineLayout>() }
    val dragAnchor = remember(interaction) { SelectionDragAnchorState() }
    var bodyContainerCoords by remember(interaction) { mutableStateOf<LayoutCoordinates?>(null) }
    var selectionIdentity by remember(interaction) { mutableStateOf<ContextBlockContentIdentity?>(blockIdentity) }
    var selection by remember(interaction) { mutableStateOf<ContextBlockSelection?>(null) }
    var isDragSelecting by remember(interaction) { mutableStateOf(false) }
    var pointerInsidePopup by remember(interaction) { mutableStateOf(false) }
    var autoScrollVelocityPxPerSec by remember(interaction) { mutableFloatStateOf(0f) }
    var lastDragViewportPos by remember(interaction) { mutableStateOf<Offset?>(null) }
    var copyFeedback by remember(interaction) { mutableStateOf<String?>(null) }
    var isPositioning by remember(listKey) { mutableStateOf(false) }
    var userInteracted by remember(listKey) { mutableStateOf(false) }

    val selectionFocusArm = remember(interaction) { HoverSelectionFocusArm() }
    val selectionFocusRequester = remember(interaction) { FocusRequester() }
    var selectionLocallyFocused by remember(interaction) { mutableStateOf(false) }
    val imeState = rememberWindowImeCompositionState(active = selectionLocallyFocused)

    val latestDragSelecting by rememberUpdatedState(isDragSelecting)
    val latestPointerInside by rememberUpdatedState(pointerInsidePopup)
    val latestAutoScrollVelocity by rememberUpdatedState(autoScrollVelocityPxPerSec)
    val latestSelection by rememberUpdatedState(selection)
    val latestSelectionIdentity by rememberUpdatedState(selectionIdentity)
    val latestLineIndex by rememberUpdatedState(state.lineIndex)
    val latestIsPositioning by rememberUpdatedState(isPositioning)

    fun clearSelectionAndDrag(dismissHoverIfOutside: Boolean) {
        val wasDragging = isDragSelecting
        isDragSelecting = false
        autoScrollVelocityPxPerSec = 0f
        lastDragViewportPos = null
        selection = null
        copyFeedback = null
        if (dismissHoverIfOutside && wasDragging && !latestPointerInside) {
            currentActions.onPopupHoverChanged(false)
        }
    }

    fun performVerifiedCopy(): Boolean {
        val liveState = currentState
        val liveIdentity = liveState.blockIdentity ?: return false
        val liveLineIndex = liveState.lineIndex ?: return false
        val liveSelection = latestSelection ?: return false
        if (latestSelectionIdentity != liveIdentity || liveSelection.isEmpty) return false
        val (start, end) = clampSelectionToCodePointBoundaries(
            lineIndex = liveLineIndex,
            startUtf16 = liveSelection.startUtf16,
            endUtf16 = liveSelection.endUtf16,
        )
        if (start >= end) return false
        val extracted = liveLineIndex.extractText(start, end)
        if (extracted.isEmpty()) return false
        copyWebClipboard(
            value = extracted,
            done = { ok ->
                copyFeedback = if (ok) "Copied" else "Copy failed"
            },
            onUnavailable = { false },
        )
        return true
    }

    // Reset selection/layout map only when stable block identity actually changes (excludes entryIndex).
    LaunchedEffect(blockIdentity) {
        if (blockIdentity != selectionIdentity) {
            selectionIdentity = blockIdentity
            clearSelectionAndDrag(dismissHoverIfOutside = true)
            lineLayouts.clear()
        }
    }

    // Clear copy feedback automatically after a brief confirmation.
    LaunchedEffect(copyFeedback) {
        if (copyFeedback != null) {
            delay(1200L)
            copyFeedback = null
        }
    }

    // Reset edge-scroll arming on block/body changes.
    LaunchedEffect(listKey) {
        edgeTracker.resetForContentChange()
        armedDirection = 0
    }

    // Occlusion or window blur immediately terminates drag-selection and clears selection (§6.2).
    LaunchedEffect(hostEnv.isOccluded, hostEnv.isWindowFocused) {
        if (hostEnv.isOccluded || !hostEnv.isWindowFocused) {
            clearSelectionAndDrag(dismissHoverIfOutside = false)
            currentActions.onPopupHoverChanged(false)
        }
    }

    val popupLineIndex = state.lineIndex
    val isRenderableTextBlock = popupLineIndex != null && when (val b = state.body) {
        is ContextInspectionHoverBodyState.TextBlock -> !(b.text.isEmpty() && b.totalUtf16 == 0)
        is ContextInspectionHoverBodyState.LocalTemplate -> !(b.text.isEmpty() && b.totalUtf16 == 0)
        else -> false
    }
    val lastLazyItemIndex = if (isRenderableTextBlock) {
        1 + popupLineIndex.lastLineIndex
    } else {
        1
    }

    // Initial forward-top or reverse-bottom positioning (§6.1, §6.2).
    // Reverse jumps directly to the final logical line; if that line exceeds viewport height,
    // after first layout measurement it offsets directly by `(lastItem.size - viewportHeight)`
    // without scrolling through the full list. User scroll or drag cancels pending positioning.
    LaunchedEffect(listKey, state.alignToBottomOnOpen, lastLazyItemIndex) {
        if (currentState.body is ContextInspectionHoverBodyState.Loading) return@LaunchedEffect
        if (userInteracted) return@LaunchedEffect
        isPositioning = true
        try {
            if (!state.alignToBottomOnOpen) {
                listState.scrollToItem(0, 0)
                return@LaunchedEffect
            }
            listState.scrollToItem(lastLazyItemIndex, 0)
            var measuredLast: LazyListItemInfo? = null
            var availableHeight = 0
            var frames = 0
            while (frames < 3 && !userInteracted) {
                withFrameNanos { }
                if (userInteracted) return@LaunchedEffect
                val layoutInfo = listState.layoutInfo
                availableHeight = (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset).coerceAtLeast(0)
                measuredLast = layoutInfo.visibleItemsInfo.firstOrNull { it.index == lastLazyItemIndex }
                if (measuredLast != null && availableHeight > 0) break
                frames++
            }
            if (!userInteracted && measuredLast != null && availableHeight > 0 && measuredLast.size > availableHeight) {
                val bottomOffset = (measuredLast.size - availableHeight).coerceAtLeast(0)
                listState.scrollToItem(lastLazyItemIndex, bottomOffset)
            }
        } finally {
            isPositioning = false
        }
    }

    // In-block edge auto-scroll loop while drag-selecting across the viewport (§6.2).
    // Scrolls strictly inside the current block; never steps to another block or item.
    LaunchedEffect(isDragSelecting, autoScrollVelocityPxPerSec != 0f, listState) {
        if (!isDragSelecting || autoScrollVelocityPxPerSec == 0f) return@LaunchedEffect
        var lastFrameNanos = withFrameNanos { it }
        while (isActive && latestDragSelecting) {
            val frameNanos = withFrameNanos { it }
            val velocity = latestAutoScrollVelocity
            if (velocity == 0f) break
            if ((velocity > 0f && !listState.canScrollForward) ||
                (velocity < 0f && !listState.canScrollBackward)
            ) {
                autoScrollVelocityPxPerSec = 0f
                break
            }
            val dtSec = ((frameNanos - lastFrameNanos).coerceIn(0L, 50_000_000L)) / 1_000_000_000f
            lastFrameNanos = frameNanos
            if (dtSec <= 0f) continue
            listState.scrollBy(velocity * dtSec)

            val dragPos = lastDragViewportPos
            val lineIndex = latestLineIndex
            val currentSel = latestSelection
            if (dragPos != null && lineIndex != null && currentSel != null) {
                val nextOffset = resolveBlockOffsetAtViewportPos(
                    posInContainer = dragPos,
                    lineIndex = lineIndex,
                    containerCoords = bodyContainerCoords,
                    lineLayouts = lineLayouts,
                    clampOutside = true,
                )
                if (nextOffset != null) {
                    val updated = extendSelectionWithAnchor(dragAnchor, lineIndex, nextOffset)
                    if (updated != currentSel) {
                        selection = updated
                    }
                }
            }
        }
    }

    val currentSelectionSnapshot = selection
    val hasNonEmptySelection = currentSelectionSnapshot != null &&
        !currentSelectionSnapshot.isEmpty &&
        blockIdentity != null &&
        selectionIdentity == blockIdentity &&
        popupLineIndex != null

    Popup(
        popupPositionProvider = placement,
        properties = PopupProperties(focusable = false),
    ) {
        DisposableEffect(interaction) {
            val abortOnWindowEvent: (Event) -> Unit = {
                clearSelectionAndDrag(dismissHoverIfOutside = false)
                currentActions.onPopupHoverChanged(false)
            }
            window.addEventListener("blur", abortOnWindowEvent)
            window.addEventListener("pagehide", abortOnWindowEvent)
            currentActions.onPopupMountChanged(true)
            onDispose {
                window.removeEventListener("blur", abortOnWindowEvent)
                window.removeEventListener("pagehide", abortOnWindowEvent)
                isDragSelecting = false
                autoScrollVelocityPxPerSec = 0f
                lastDragViewportPos = null
                selection = null
                lineLayouts.clear()
                currentActions.onPopupMountChanged(false)
            }
        }

        val colors = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier
                .width(popupWidthDp)
                .height(popupHeightDp)
                .onPointerEvent(PointerEventType.Enter) {
                    pointerInsidePopup = true
                    currentActions.onPopupHoverChanged(true)
                }
                .onPointerEvent(PointerEventType.Exit) {
                    pointerInsidePopup = false
                    if (!latestDragSelecting) {
                        currentActions.onPopupHoverChanged(false)
                    }
                }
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
            Column(Modifier.fillMaxSize()) {
                // Fixed single-line title bar only (narrow heights keep metadata + body scrollable; §6).
                HoverPopupTitleBar(state)
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.7f))

                // Virtualized scrollable body + block-anchored selection + in-popup local Copy action.
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .pointerInput(selectionFocusArm) {
                            // Align focus arming with KodexSelectionContainer: focus only on user press/touch.
                            try {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        selectionFocusArm.armed = event.changes.any {
                                            it.pressed && (it.type == PointerType.Touch || event.buttons.isPrimaryPressed)
                                        }
                                    }
                                }
                            } finally {
                                selectionFocusArm.armed = false
                            }
                        }
                        .focusRequester(selectionFocusRequester)
                        .focusProperties { canFocus = selectionFocusArm.armed || selectionFocusArm.focused }
                        .onFocusChanged {
                            selectionFocusArm.focused = it.isFocused
                            selectionLocallyFocused = it.isFocused
                        }
                        .focusable()
                        .onPreviewKeyEvent { event ->
                            if (!selectionFocusArm.focused || event.type != KeyEventType.KeyDown) {
                                return@onPreviewKeyEvent false
                            }
                            if (imeState.isComposing) return@onPreviewKeyEvent false
                            val isCopyKey = event.key == Key.C &&
                                (event.isCtrlPressed || event.isMetaPressed) &&
                                !event.isAltPressed &&
                                !event.isShiftPressed
                            if (!isCopyKey) return@onPreviewKeyEvent false
                            performVerifiedCopy()
                        }
                        .contextHoverBodyEdgeWheel(
                            listState = listState,
                            tracker = edgeTracker,
                            readState = { currentState },
                            readIsPositioning = { latestIsPositioning },
                            readIsDragSelecting = { latestDragSelecting },
                            onUserInteracted = { userInteracted = true },
                            onArmedChanged = { armedDirection = it },
                            onStepBlock = { forward -> currentActions.onStepBlock(forward) },
                            onStepItemInRange = { forward -> currentActions.onStepItemInRange(forward) },
                        ),
                ) {
                    val touchSlopPx = with(density) { 8.dp.toPx() }
                    val edgeZonePx = with(density) { SelectionEdgeAutoScrollZoneDp.dp.toPx() }
                    val maxAutoScrollPxPerSec = with(density) { SelectionMaxAutoScrollDpPerSec.dp.toPx() }

                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .onGloballyPositioned { bodyContainerCoords = it }
                            .pointerInput(listKey, isRenderableTextBlock) {
                                if (!isRenderableTextBlock) return@pointerInput
                                var activeMouseId: PointerId? = null
                                var mouseDownPos = Offset.Zero
                                var mouseDragStarted = false

                                var lastClickTime: TimeMark? = null
                                var lastClickPos = Offset.Zero
                                var clickCount = 0

                                var activeTouchId: PointerId? = null
                                var touchDownPos = Offset.Zero
                                var longPressJob: Job? = null
                                var touchSelecting = false

                                fun updateAutoScroll(viewportY: Float) {
                                    val height = bodyContainerCoords?.size?.height?.toFloat() ?: 0f
                                    if (height <= 0f) {
                                        autoScrollVelocityPxPerSec = 0f
                                        return
                                    }
                                    autoScrollVelocityPxPerSec = when {
                                        viewportY < edgeZonePx && listState.canScrollBackward -> {
                                            val factor = ((edgeZonePx - viewportY) / edgeZonePx).coerceIn(0.15f, 1.5f)
                                            -maxAutoScrollPxPerSec * factor
                                        }
                                        viewportY > height - edgeZonePx && listState.canScrollForward -> {
                                            val factor = ((viewportY - (height - edgeZonePx)) / edgeZonePx).coerceIn(0.15f, 1.5f)
                                            maxAutoScrollPxPerSec * factor
                                        }
                                        else -> 0f
                                    }
                                }

                                fun updateSelectionForOffset(lineIndex: ContextBlockLineIndex, hitOffset: Int) {
                                    selection = extendSelectionWithAnchor(dragAnchor, lineIndex, hitOffset)
                                }

                                fun finishDrag() {
                                    longPressJob?.cancel()
                                    longPressJob = null
                                    activeMouseId = null
                                    activeTouchId = null
                                    mouseDragStarted = false
                                    touchSelecting = false
                                    autoScrollVelocityPxPerSec = 0f
                                    lastDragViewportPos = null
                                    if (isDragSelecting) {
                                        isDragSelecting = false
                                        if (!latestPointerInside) {
                                            currentActions.onPopupHoverChanged(false)
                                        }
                                    }
                                }

                                try {
                                    awaitPointerEventScope {
                                        while (true) {
                                            val event = awaitPointerEvent(PointerEventPass.Main)
                                            val env = currentHostEnv
                                            if (env.isOccluded || !env.isWindowFocused) {
                                                finishDrag()
                                                selection = null
                                                continue
                                            }
                                            val isPointerCancel =
                                                (event.nativeEvent as? BrowserPointerEvent)?.type == "pointercancel"
                                            if (isPointerCancel) {
                                                finishDrag()
                                                continue
                                            }
                                            val lineIndex = latestLineIndex ?: continue
                                            val liveIdentity = currentState.blockIdentity ?: continue

                                            when (event.type) {
                                                PointerEventType.Press -> {
                                                    val down = event.changes.firstOrNull { it.changedToDown() && it.pressed }
                                                        ?: continue
                                                    userInteracted = true
                                                    edgeTracker.clearArm()
                                                    armedDirection = 0

                                                    if (down.type == PointerType.Mouse &&
                                                        event.buttons.isPrimaryPressed &&
                                                        !event.buttons.isSecondaryPressed &&
                                                        !event.buttons.isTertiaryPressed
                                                    ) {
                                                        longPressJob?.cancel()
                                                        longPressJob = null
                                                        activeTouchId = null
                                                        touchSelecting = false

                                                        val hitOffset = resolveBlockOffsetAtViewportPos(
                                                            posInContainer = down.position,
                                                            lineIndex = lineIndex,
                                                            containerCoords = bodyContainerCoords,
                                                            lineLayouts = lineLayouts,
                                                            clampOutside = false,
                                                        )
                                                        if (hitOffset == null) {
                                                            selection = null
                                                            finishDrag()
                                                            continue
                                                        }

                                                        runCatching { selectionFocusRequester.requestFocus() }
                                                        val now = TimeSource.Monotonic.markNow()
                                                        val prevMark = lastClickTime
                                                        val isContinuationClick = prevMark != null &&
                                                            prevMark.elapsedNow() <= MultiClickTimeoutMillis.milliseconds &&
                                                            hypot(
                                                                (down.position.x - lastClickPos.x).toDouble(),
                                                                (down.position.y - lastClickPos.y).toDouble(),
                                                            ) <= touchSlopPx.toDouble()
                                                        clickCount = if (isContinuationClick) (clickCount % 3) + 1 else 1
                                                        lastClickTime = now
                                                        lastClickPos = down.position

                                                        selectionIdentity = liveIdentity
                                                        activeMouseId = down.id
                                                        mouseDownPos = down.position
                                                        lastDragViewportPos = down.position

                                                        when (clickCount) {
                                                            2 -> {
                                                                val word = expandWordSelection(lineIndex, hitOffset)
                                                                dragAnchor.mode = SelectionDragGranularity.Word
                                                                dragAnchor.anchorStart = word.startUtf16
                                                                dragAnchor.anchorEnd = word.endUtf16
                                                                selection = word
                                                                mouseDragStarted = true
                                                                isDragSelecting = true
                                                                currentActions.onPopupHoverChanged(true)
                                                                down.consume()
                                                            }
                                                            3 -> {
                                                                val lineIdx = lineIndex.lineIndexAtOffset(hitOffset)
                                                                val lStart = lineIndex.lineStart(lineIdx)
                                                                val lEnd = lineIndex.lineEnd(lineIdx)
                                                                dragAnchor.mode = SelectionDragGranularity.Line
                                                                dragAnchor.anchorStart = lStart
                                                                dragAnchor.anchorEnd = lEnd
                                                                selection = ContextBlockSelection(lStart, lEnd)
                                                                mouseDragStarted = true
                                                                isDragSelecting = true
                                                                currentActions.onPopupHoverChanged(true)
                                                                down.consume()
                                                            }
                                                            else -> {
                                                                dragAnchor.mode = SelectionDragGranularity.Character
                                                                dragAnchor.anchorStart = hitOffset
                                                                dragAnchor.anchorEnd = hitOffset
                                                                selection = ContextBlockSelection(hitOffset, hitOffset)
                                                                mouseDragStarted = false
                                                            }
                                                        }
                                                    } else if (down.type == PointerType.Touch && activeTouchId == null) {
                                                        val hitOffset = resolveBlockOffsetAtViewportPos(
                                                            posInContainer = down.position,
                                                            lineIndex = lineIndex,
                                                            containerCoords = bodyContainerCoords,
                                                            lineLayouts = lineLayouts,
                                                            clampOutside = false,
                                                        )
                                                        if (hitOffset != null) {
                                                            activeTouchId = down.id
                                                            touchDownPos = down.position
                                                            touchSelecting = false
                                                            longPressJob?.cancel()
                                                            longPressJob = coroutineScope.launch {
                                                                delay(LongPressTimeoutMillis)
                                                                val currentIdx = latestLineIndex ?: return@launch
                                                                val currentId = currentState.blockIdentity ?: return@launch
                                                                if (activeTouchId != down.id) return@launch
                                                                val envNow = currentHostEnv
                                                                if (envNow.isOccluded || !envNow.isWindowFocused) return@launch
                                                                val word = expandWordSelection(currentIdx, hitOffset)
                                                                selectionIdentity = currentId
                                                                dragAnchor.mode = SelectionDragGranularity.Word
                                                                dragAnchor.anchorStart = word.startUtf16
                                                                dragAnchor.anchorEnd = word.endUtf16
                                                                selection = word
                                                                touchSelecting = true
                                                                isDragSelecting = true
                                                                lastDragViewportPos = touchDownPos
                                                                currentActions.onPopupHoverChanged(true)
                                                                runCatching { selectionFocusRequester.requestFocus() }
                                                            }
                                                        }
                                                    }
                                                }
                                                PointerEventType.Move -> {
                                                    val mouseId = activeMouseId
                                                    if (mouseId != null) {
                                                        val change = event.changes.firstOrNull { it.id == mouseId }
                                                        if (change == null || !change.pressed || !event.buttons.isPrimaryPressed) {
                                                            finishDrag()
                                                            if (latestSelection?.isEmpty == true) selection = null
                                                            continue
                                                        }
                                                        val dist = hypot(
                                                            (change.position.x - mouseDownPos.x).toDouble(),
                                                            (change.position.y - mouseDownPos.y).toDouble(),
                                                        )
                                                        if (!mouseDragStarted && dist >= 2.0) {
                                                            mouseDragStarted = true
                                                            isDragSelecting = true
                                                            currentActions.onPopupHoverChanged(true)
                                                        }
                                                        if (mouseDragStarted) {
                                                            change.consume()
                                                            lastDragViewportPos = change.position
                                                            val hitOffset = resolveBlockOffsetAtViewportPos(
                                                                posInContainer = change.position,
                                                                lineIndex = lineIndex,
                                                                containerCoords = bodyContainerCoords,
                                                                lineLayouts = lineLayouts,
                                                                clampOutside = true,
                                                            )
                                                            if (hitOffset != null) {
                                                                updateSelectionForOffset(lineIndex, hitOffset)
                                                            }
                                                            updateAutoScroll(change.position.y)
                                                        }
                                                        continue
                                                    }

                                                    val touchId = activeTouchId
                                                    if (touchId != null) {
                                                        val change = event.changes.firstOrNull { it.id == touchId }
                                                        if (change == null || !change.pressed) {
                                                            finishDrag()
                                                            continue
                                                        }
                                                        if (!touchSelecting) {
                                                            val moved = hypot(
                                                                (change.position.x - touchDownPos.x).toDouble(),
                                                                (change.position.y - touchDownPos.y).toDouble(),
                                                            )
                                                            if (moved > touchSlopPx.toDouble()) {
                                                                longPressJob?.cancel()
                                                                longPressJob = null
                                                                activeTouchId = null
                                                            }
                                                        } else {
                                                            change.consume()
                                                            lastDragViewportPos = change.position
                                                            val hitOffset = resolveBlockOffsetAtViewportPos(
                                                                posInContainer = change.position,
                                                                lineIndex = lineIndex,
                                                                containerCoords = bodyContainerCoords,
                                                                lineLayouts = lineLayouts,
                                                                clampOutside = true,
                                                            )
                                                            if (hitOffset != null) {
                                                                updateSelectionForOffset(lineIndex, hitOffset)
                                                            }
                                                            updateAutoScroll(change.position.y)
                                                        }
                                                    }
                                                }
                                                PointerEventType.Release -> {
                                                    val mouseId = activeMouseId
                                                    if (mouseId != null &&
                                                        event.changes.any { it.id == mouseId && !it.pressed }
                                                    ) {
                                                        finishDrag()
                                                        if (latestSelection?.isEmpty == true) selection = null
                                                    }
                                                    val touchId = activeTouchId
                                                    if (touchId != null &&
                                                        event.changes.any { it.id == touchId && !it.pressed }
                                                    ) {
                                                        finishDrag()
                                                    }
                                                }
                                                else -> Unit
                                            }
                                        }
                                    }
                                } finally {
                                    finishDrag()
                                }
                            },
                    ) {
                        item(key = "metadata") {
                            HoverPopupMetadataSection(state)
                        }

                        val lineIndex = state.lineIndex
                        if (isRenderableTextBlock && lineIndex != null) {
                            val activeSel = selection?.takeIf {
                                !it.isEmpty && blockIdentity != null && selectionIdentity == blockIdentity
                            }
                            items(
                                count = lineIndex.lineCount,
                                key = { idx -> "line:$idx" },
                            ) { lineIdx ->
                                HoverPopupLogicalLineRow(
                                    blockIdentity = blockIdentity,
                                    lineIndex = lineIndex,
                                    lineIdx = lineIdx,
                                    isFirstLine = lineIdx == 0,
                                    isLastLine = lineIdx == lineIndex.lastLineIndex,
                                    bodyStyle = state.bodyStyle,
                                    highlight = activeSel?.let { lineIndex.lineHighlight(lineIdx, it) },
                                    lineLayouts = lineLayouts,
                                )
                            }
                        } else {
                            item(key = "body") {
                                HoverPopupNonTextBodySection(
                                    body = state.body,
                                    canRetryBody = state.canRetryBody,
                                    onRetryBody = actions.onRetryBody,
                                )
                            }
                        }
                    }

                    // Local self-managed Copy action shown ONLY for non-empty selection inside the same
                    // popup body (never calls openMenu, never opens a Popup, never occupies title/toolbar; §6.2).
                    if (hasNonEmptySelection) {
                        HoverPopupLocalCopyChip(
                            label = copyFeedback ?: "Copy",
                            onClick = { performVerifiedCopy() },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(8.dp),
                        )
                    }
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
private fun HoverPopupTitleBar(state: ContextInspectionHoverPopupState) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceContainer)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = state.title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        state.ordinalLabel?.takeIf { it.isNotBlank() }?.let { ordinal ->
            Text(
                text = ordinal,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun HoverPopupMetadataSection(state: ContextInspectionHoverPopupState) {
    val colors = MaterialTheme.colorScheme
    val effectiveDisclosure = state.disclosureNote
        ?: (state.body as? ContextInspectionHoverBodyState.LocalTemplate)?.disclosureNote
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        state.groupSummaryLabel?.takeIf { it.isNotBlank() }?.let { groupSummary ->
            Text(
                text = groupSummary,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
        }

        state.hierarchyPath?.takeIf { it.isNotBlank() }?.let { path ->
            Text(
                text = path,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (state.metricLabel.isNotBlank()) {
                Text(
                    text = state.metricLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.primary,
                )
            }
            state.blockPositionLabel?.takeIf { it.isNotBlank() }?.let { blockPos ->
                Text(
                    text = blockPos,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            }
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (state.provenanceLabel.isNotBlank()) {
                Text(
                    text = state.provenanceLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
            state.readAtLabel?.takeIf { it.isNotBlank() }?.let { readAt ->
                Text(
                    text = readAt,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            }
        }

        state.checkpointLabel?.takeIf { it.isNotBlank() }?.let { checkpoint ->
            Text(
                text = checkpoint,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }

        effectiveDisclosure?.takeIf { it.isNotBlank() }?.let { disclosure ->
            Text(
                text = disclosure,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }

        state.bodySectionHeader?.takeIf { it.isNotBlank() }?.let { sectionHeader ->
            val accentColor = bodyStyleAccentColor(state.bodyStyle)
            Text(
                text = sectionHeader,
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = accentColor,
            )
        }
    }
}

@Composable
private fun HoverPopupLogicalLineRow(
    blockIdentity: ContextBlockContentIdentity?,
    lineIndex: ContextBlockLineIndex,
    lineIdx: Int,
    isFirstLine: Boolean,
    isLastLine: Boolean,
    bodyStyle: ContextInspectionHoverBodyStyle,
    highlight: ContextBlockLineHighlight?,
    lineLayouts: MutableMap<Int, MountedLineLayout>,
) {
    val colors = MaterialTheme.colorScheme
    val isAccentedMono = bodyStyle != ContextInspectionHoverBodyStyle.Plain
    val mono = if (isAccentedMono) browserMonospaceFontFamily() else null
    val textStyle: TextStyle = MaterialTheme.typography.bodySmall
    val selectionBg = colors.primary.copy(alpha = 0.28f)
    val text = remember(lineIndex, lineIdx) { lineIndex.lineText(lineIdx) }

    DisposableEffect(blockIdentity, lineIdx) {
        onDispose {
            lineLayouts.remove(lineIdx)
        }
    }

    val styledText = remember(text, highlight, selectionBg) {
        buildAnnotatedString {
            append(text)
            if (highlight != null && highlight.startColumnUtf16 < highlight.endColumnUtf16) {
                val s = highlight.startColumnUtf16.coerceIn(0, text.length)
                val e = highlight.endColumnUtf16.coerceIn(s, text.length)
                if (s < e) {
                    addStyle(SpanStyle(background = selectionBg), s, e)
                }
            }
        }
    }

    val topPad = if (isFirstLine) 4.dp else 0.dp
    val bottomPad = if (isLastLine) 10.dp else 0.dp

    if (isAccentedMono) {
        val accentColor = bodyStyleAccentColor(bodyStyle)
        val surfaceBg = bodyStyleSurfaceColor(bodyStyle)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .background(surfaceBg)
                .drawBehind {
                    drawRect(
                        color = accentColor,
                        topLeft = Offset.Zero,
                        size = Size(3.dp.toPx(), size.height),
                    )
                }
                .padding(start = 11.dp, end = 8.dp, top = topPad, bottom = bottomPad),
        ) {
            HoverLogicalLineText(
                styledText = styledText,
                isEmptyLine = text.isEmpty(),
                includesLineBreakHighlight = highlight?.includesLineBreak == true,
                selectionBg = selectionBg,
                textStyle = textStyle,
                fontFamily = mono,
                textColor = colors.onSurface,
                onCoordinates = { coords ->
                    lineLayouts.getOrPut(lineIdx) { MountedLineLayout() }.coordinates = coords
                },
                onTextLayout = { result ->
                    lineLayouts.getOrPut(lineIdx) { MountedLineLayout() }.layout = result
                },
            )
        }
    } else {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = topPad, bottom = bottomPad),
        ) {
            HoverLogicalLineText(
                styledText = styledText,
                isEmptyLine = text.isEmpty(),
                includesLineBreakHighlight = highlight?.includesLineBreak == true,
                selectionBg = selectionBg,
                textStyle = textStyle,
                fontFamily = null,
                textColor = colors.onSurface,
                onCoordinates = { coords ->
                    lineLayouts.getOrPut(lineIdx) { MountedLineLayout() }.coordinates = coords
                },
                onTextLayout = { result ->
                    lineLayouts.getOrPut(lineIdx) { MountedLineLayout() }.layout = result
                },
            )
        }
    }
}

@Composable
private fun HoverLogicalLineText(
    styledText: androidx.compose.ui.text.AnnotatedString,
    isEmptyLine: Boolean,
    includesLineBreakHighlight: Boolean,
    selectionBg: Color,
    textStyle: TextStyle,
    fontFamily: FontFamily?,
    textColor: Color,
    onCoordinates: (LayoutCoordinates) -> Unit,
    onTextLayout: (TextLayoutResult) -> Unit,
) {
    Text(
        text = styledText,
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned(onCoordinates)
            .drawBehind {
                if (isEmptyLine && includesLineBreakHighlight) {
                    drawRect(
                        color = selectionBg,
                        topLeft = Offset.Zero,
                        size = Size(8.dp.toPx().coerceAtMost(size.width), size.height),
                    )
                }
            },
        style = textStyle,
        fontFamily = fontFamily,
        color = textColor,
        onTextLayout = onTextLayout,
    )
}

@Composable
private fun HoverPopupNonTextBodySection(
    body: ContextInspectionHoverBodyState,
    canRetryBody: Boolean,
    onRetryBody: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when (body) {
            ContextInspectionHoverBodyState.Loading -> {
                Text(
                    text = "Loading item content...",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            is ContextInspectionHoverBodyState.TextBlock,
            is ContextInspectionHoverBodyState.LocalTemplate,
            -> {
                Text(
                    text = "(Empty text)",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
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
                    text = "Current workspace snapshot is no longer available.",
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
                if (canRetryBody && onRetryBody != null) {
                    CompactTextButton(onClick = onRetryBody) {
                        Text(ContextInspectionUiSpec.RetryLabel)
                    }
                }
            }
            ContextInspectionHoverBodyState.LoadFailed -> {
                Text(
                    text = "Failed to load item content.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                )
                if (canRetryBody && onRetryBody != null) {
                    CompactTextButton(onClick = onRetryBody) {
                        Text(ContextInspectionUiSpec.RetryLabel)
                    }
                }
            }
        }
    }
}

@Composable
private fun HoverPopupLocalCopyChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(4.dp)
    Surface(
        modifier = modifier
            .clip(shape)
            .semantics { contentDescription = "Copy selected text" }
            .clickable(role = Role.Button, onClick = onClick),
        shape = shape,
        color = colors.secondaryContainer,
        border = BorderStroke(1.dp, colors.outlineVariant),
        shadowElevation = 2.dp,
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = colors.onSecondaryContainer,
            maxLines = 1,
        )
    }
}

@Composable
private fun bodyStyleAccentColor(style: ContextInspectionHoverBodyStyle): Color {
    val colors = MaterialTheme.colorScheme
    return when (style) {
        ContextInspectionHoverBodyStyle.Script -> colors.primary
        ContextInspectionHoverBodyStyle.Patch -> colors.tertiary
        ContextInspectionHoverBodyStyle.ToolOutput -> colors.secondary
        ContextInspectionHoverBodyStyle.Plain -> colors.onSurfaceVariant
    }
}

@Composable
private fun bodyStyleSurfaceColor(style: ContextInspectionHoverBodyStyle): Color {
    val colors = MaterialTheme.colorScheme
    return when (style) {
        ContextInspectionHoverBodyStyle.Script -> colors.primaryContainer.copy(alpha = 0.16f)
        ContextInspectionHoverBodyStyle.Patch -> colors.tertiaryContainer.copy(alpha = 0.16f)
        ContextInspectionHoverBodyStyle.ToolOutput -> colors.secondaryContainer.copy(alpha = 0.18f)
        ContextInspectionHoverBodyStyle.Plain -> Color.Transparent
    }
}

private fun extendSelectionWithAnchor(
    anchor: SelectionDragAnchorState,
    lineIndex: ContextBlockLineIndex,
    hitOffset: Int,
): ContextBlockSelection = when (anchor.mode) {
    SelectionDragGranularity.Character ->
        ContextBlockSelection(anchor.anchorStart, hitOffset)
    SelectionDragGranularity.Word -> {
        val word = expandWordSelection(lineIndex, hitOffset)
        if (hitOffset < anchor.anchorStart) {
            ContextBlockSelection(anchor.anchorEnd, word.startUtf16)
        } else {
            ContextBlockSelection(anchor.anchorStart, word.endUtf16)
        }
    }
    SelectionDragGranularity.Line -> {
        val lineIdx = lineIndex.lineIndexAtOffset(hitOffset)
        val lineStart = lineIndex.lineStart(lineIdx)
        val lineEnd = lineIndex.lineEnd(lineIdx)
        if (hitOffset < anchor.anchorStart) {
            ContextBlockSelection(anchor.anchorEnd, lineStart)
        } else {
            ContextBlockSelection(anchor.anchorStart, lineEnd)
        }
    }
}

private fun resolveBlockOffsetAtViewportPos(
    posInContainer: Offset,
    lineIndex: ContextBlockLineIndex,
    containerCoords: LayoutCoordinates?,
    lineLayouts: Map<Int, MountedLineLayout>,
    clampOutside: Boolean,
): Int? {
    val container = containerCoords?.takeIf { it.isAttached } ?: return null
    var minLineIdx = Int.MAX_VALUE
    var maxLineIdx = Int.MIN_VALUE
    var minEntryLayout: TextLayoutResult? = null
    var minEntryTopLeft = Offset.Zero
    var maxEntryBottomY = Float.NEGATIVE_INFINITY

    var nearestLineIdx = -1
    var nearestDist = Float.POSITIVE_INFINITY
    var nearestTopLeft = Offset.Zero
    var nearestLayout: TextLayoutResult? = null

    for ((idx, entry) in lineLayouts) {
        val coords = entry.coordinates?.takeIf { it.isAttached } ?: continue
        val layout = entry.layout ?: continue
        val topLeft = container.localPositionOf(coords, Offset.Zero)
        val topY = topLeft.y
        val bottomY = topY + coords.size.height.toFloat()

        if (idx < minLineIdx) {
            minLineIdx = idx
            minEntryLayout = layout
            minEntryTopLeft = topLeft
        }
        if (idx > maxLineIdx) {
            maxLineIdx = idx
            maxEntryBottomY = bottomY
        }

        if (posInContainer.y in topY..bottomY) {
            val lineLen = lineIndex.lineLength(idx)
            if (lineLen == 0) return lineIndex.offsetOf(idx, 0)
            val localPos = Offset(posInContainer.x - topLeft.x, posInContainer.y - topLeft.y)
            val rawCol = layout.getOffsetForPosition(localPos).coerceIn(0, lineLen)
            val col = alignColumnToCodePointBoundary(lineIndex.lineText(idx), rawCol)
            return lineIndex.offsetOf(idx, col)
        }

        val dist = when {
            posInContainer.y < topY -> topY - posInContainer.y
            else -> posInContainer.y - bottomY
        }
        if (dist < nearestDist) {
            nearestDist = dist
            nearestLineIdx = idx
            nearestTopLeft = topLeft
            nearestLayout = layout
        }
    }

    if (minLineIdx == Int.MAX_VALUE) return null
    if (!clampOutside) return null

    if (posInContainer.y < minEntryTopLeft.y) {
        if (posInContainer.y < 0f) {
            return lineIndex.lineStart(minLineIdx)
        }
        val layout = minEntryLayout ?: return lineIndex.lineStart(minLineIdx)
        val lineLen = lineIndex.lineLength(minLineIdx)
        if (lineLen == 0) return lineIndex.offsetOf(minLineIdx, 0)
        val rawCol = layout.getOffsetForPosition(Offset(posInContainer.x - minEntryTopLeft.x, 0f))
            .coerceIn(0, lineLen)
        val col = alignColumnToCodePointBoundary(lineIndex.lineText(minLineIdx), rawCol)
        return lineIndex.offsetOf(minLineIdx, col)
    }

    if (posInContainer.y > maxEntryBottomY) {
        return lineIndex.lineEnd(maxLineIdx)
    }

    if (nearestLineIdx >= 0 && nearestLayout != null) {
        val lineLen = lineIndex.lineLength(nearestLineIdx)
        if (lineLen == 0) return lineIndex.offsetOf(nearestLineIdx, 0)
        val localPos = Offset(posInContainer.x - nearestTopLeft.x, posInContainer.y - nearestTopLeft.y)
        val rawCol = nearestLayout.getOffsetForPosition(localPos).coerceIn(0, lineLen)
        val col = alignColumnToCodePointBoundary(lineIndex.lineText(nearestLineIdx), rawCol)
        return lineIndex.offsetOf(nearestLineIdx, col)
    }
    return null
}

private fun alignColumnToCodePointBoundary(
    line: String,
    column: Int,
    biasRight: Boolean = false,
): Int {
    val clamped = column.coerceIn(0, line.length)
    if (clamped > 0 && clamped < line.length &&
        line[clamped - 1].isHighSurrogate() && line[clamped].isLowSurrogate()
    ) {
        return if (biasRight) clamped + 1 else clamped - 1
    }
    return clamped
}

private fun clampSelectionToCodePointBoundaries(
    lineIndex: ContextBlockLineIndex,
    startUtf16: Int,
    endUtf16: Int,
): Pair<Int, Int> {
    val rawStart = minOf(startUtf16, endUtf16).coerceIn(0, lineIndex.textLength)
    val rawEnd = maxOf(startUtf16, endUtf16).coerceIn(0, lineIndex.textLength)
    if (rawStart >= rawEnd) return rawStart to rawEnd

    val startPos = lineIndex.positionOfOffset(rawStart)
    val alignedStartCol = alignColumnToCodePointBoundary(
        line = lineIndex.lineText(startPos.lineIndex),
        column = startPos.columnUtf16,
        biasRight = false,
    )
    val alignedStart = lineIndex.offsetOf(startPos.lineIndex, alignedStartCol)

    val endPos = lineIndex.positionOfOffset(rawEnd)
    val alignedEndCol = alignColumnToCodePointBoundary(
        line = lineIndex.lineText(endPos.lineIndex),
        column = endPos.columnUtf16,
        biasRight = true,
    )
    val alignedEnd = lineIndex.offsetOf(endPos.lineIndex, alignedEndCol)
    return alignedStart to alignedEnd
}

private fun nextCodePointOffset(text: String, offset: Int): Int {
    if (offset >= text.length) return text.length
    return if (text[offset].isHighSurrogate() && offset + 1 < text.length && text[offset + 1].isLowSurrogate()) {
        offset + 2
    } else {
        offset + 1
    }
}

private fun prevCodePointOffset(text: String, offset: Int): Int {
    if (offset <= 0) return 0
    return if (offset >= 2 && text[offset - 1].isLowSurrogate() && text[offset - 2].isHighSurrogate()) {
        offset - 2
    } else {
        offset - 1
    }
}

private fun isClusterExtensionAt(text: String, offset: Int): Boolean {
    if (offset < 0 || offset >= text.length) return false
    val ch = text[offset]
    if (ch.isHighSurrogate() && offset + 1 < text.length && text[offset + 1].isLowSurrogate()) {
        val low = text[offset + 1]
        // Fitzpatrick emoji skin-tone modifiers (U+1F3FB..U+1F3FF) and variation selector supplements (U+E0100..U+E01EF).
        return (ch == '\uD83C' && low in '\uDFFB'..'\uDFFF') ||
            (ch == '\uDB40' && low in '\uDD00'..'\uDDEF')
    }
    if (ch == '\uFE0E' || ch == '\uFE0F' || ch == '\u20E3') return true
    return when (ch.category) {
        CharCategory.NON_SPACING_MARK,
        CharCategory.COMBINING_SPACING_MARK,
        CharCategory.ENCLOSING_MARK,
        -> true
        else -> false
    }
}

private fun isWordCodePointAt(text: String, offset: Int): Boolean {
    if (offset < 0 || offset >= text.length) return false
    val ch = text[offset]
    if (ch.isHighSurrogate() && offset + 1 < text.length && text[offset + 1].isLowSurrogate()) {
        // Supplementary CJK / alphabetic planes are not emoji; keep emoji/symbols as standalone clusters.
        return ch in '\uD840'..'\uD87F'
    }
    return ch.isLetterOrDigit() || ch == '_'
}

private fun expandWordSelection(
    lineIndex: ContextBlockLineIndex,
    offsetUtf16: Int,
): ContextBlockSelection {
    val clamped = offsetUtf16.coerceIn(0, lineIndex.textLength)
    val pos = lineIndex.positionOfOffset(clamped)
    val line = lineIndex.lineText(pos.lineIndex)
    if (line.isEmpty()) {
        return ContextBlockSelection(
            anchorUtf16 = lineIndex.lineStart(pos.lineIndex),
            activeUtf16 = lineIndex.lineEnd(pos.lineIndex),
        )
    }

    var probe = pos.columnUtf16.coerceIn(0, line.lastIndex)
    if (probe > 0 && line[probe].isLowSurrogate() && line[probe - 1].isHighSurrogate()) {
        probe -= 1
    }
    // Step back to base code point if click/long-press landed on a combining mark, variation selector, or ZWJ.
    while (probe > 0 && (isClusterExtensionAt(line, probe) || line[probe] == '\u200D')) {
        probe = prevCodePointOffset(line, probe)
    }

    var start = probe
    var end = nextCodePointOffset(line, probe)
    when {
        isWordCodePointAt(line, probe) -> {
            while (start > 0) {
                val prev = prevCodePointOffset(line, start)
                if (isWordCodePointAt(line, prev) || isClusterExtensionAt(line, prev)) {
                    start = prev
                } else {
                    break
                }
            }
            while (end < line.length) {
                if (isWordCodePointAt(line, end) || isClusterExtensionAt(line, end)) {
                    end = nextCodePointOffset(line, end)
                } else {
                    break
                }
            }
        }
        line[probe].isWhitespace() -> {
            while (start > 0) {
                val prev = prevCodePointOffset(line, start)
                if (line[prev].isWhitespace()) start = prev else break
            }
            while (end < line.length && line[end].isWhitespace()) {
                end = nextCodePointOffset(line, end)
            }
        }
        else -> {
            // Standalone Unicode code point / emoji cluster: never split surrogate pairs, combining
            // marks, variation selectors, skin-tone modifiers, or ZWJ sequences (#10).
            while (start > 0) {
                val prev = prevCodePointOffset(line, start)
                if (line[prev] == '\u200D' && prev > 0) {
                    var base = prevCodePointOffset(line, prev)
                    while (base > 0 && isClusterExtensionAt(line, base)) {
                        base = prevCodePointOffset(line, base)
                    }
                    start = base
                } else {
                    break
                }
            }
            while (end < line.length) {
                if (isClusterExtensionAt(line, end)) {
                    end = nextCodePointOffset(line, end)
                } else if (line[end] == '\u200D' && end + 1 < line.length) {
                    end = nextCodePointOffset(line, end + 1)
                } else {
                    break
                }
            }
        }
    }
    return ContextBlockSelection(
        anchorUtf16 = lineIndex.offsetOf(pos.lineIndex, start),
        activeUtf16 = lineIndex.offsetOf(pos.lineIndex, end),
    )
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
            .height(26.dp)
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
            EdgeStepAction.NextBlock -> "End of block: scroll again for next block"
            EdgeStepAction.PreviousBlock -> "Start of block: scroll again for previous block"
            EdgeStepAction.NextItem -> "End of item: scroll again for next item"
            EdgeStepAction.PreviousItem -> "Start of item: scroll again for previous item"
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
    listState: LazyListState,
    tracker: HoverPopupEdgeScrollTracker,
    readState: () -> ContextInspectionHoverPopupState,
    readIsPositioning: () -> Boolean,
    readIsDragSelecting: () -> Boolean,
    onUserInteracted: () -> Unit,
    onArmedChanged: (Int) -> Unit,
    onStepBlock: (Boolean) -> Unit,
    onStepItemInRange: (Boolean) -> Unit,
): Modifier {
    val currentList by rememberUpdatedState(listState)
    val currentReadState by rememberUpdatedState(readState)
    val currentReadPositioning by rememberUpdatedState(readIsPositioning)
    val currentReadDragSelecting by rememberUpdatedState(readIsDragSelecting)
    val currentOnUserInteracted by rememberUpdatedState(onUserInteracted)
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

                // User wheel always cancels pending initial positioning and resets edge state (§6.2).
                currentOnUserInteracted()
                val popupState = currentReadState()
                if (popupState.body is ContextInspectionHoverBodyState.Loading || currentReadPositioning()) {
                    event.changes.forEach { it.consume() }
                    tracker.clearArm()
                    currentOnArmed(0)
                    continue
                }

                val layoutInfo = currentList.layoutInfo
                val viewportHeight = layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset
                if (layoutInfo.totalItemsCount <= 0 || viewportHeight <= 0 || layoutInfo.visibleItemsInfo.isEmpty()) {
                    event.changes.forEach { it.consume() }
                    tracker.clearArm()
                    currentOnArmed(0)
                    continue
                }

                val direction = if (dy > 0.0) 1 else -1
                val forward = direction > 0
                val atEdge = if (forward) !currentList.canScrollForward else !currentList.canScrollBackward
                if (!atEdge) {
                    tracker.recordNonEdgeWheel()
                    currentOnArmed(0)
                    continue
                }
                // Consume at edge so the underlying axis or page never scrolls.
                event.changes.forEach { it.consume() }
                // Never step blocks or items while drag-selecting inside the current block (§6.2).
                if (currentReadDragSelecting()) {
                    tracker.clearArm()
                    currentOnArmed(0)
                    continue
                }
                val action = nextEdgeStepAction(popupState, forward)
                if (action == EdgeStepAction.None) {
                    tracker.clearArm()
                    currentOnArmed(0)
                    continue
                }
                val hasScrollRange = currentList.canScrollForward || currentList.canScrollBackward
                val shouldStep = tracker.onEdgeWheel(
                    direction = direction,
                    bodyHasScrollRange = hasScrollRange,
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

private fun hoverFallbackScrollKey(state: ContextInspectionHoverPopupState): Any = when (val body = state.body) {
    is ContextInspectionHoverBodyState.TextBlock -> "block:${body.block}:${body.startUtf16}:${body.totalUtf16}"
    is ContextInspectionHoverBodyState.LocalTemplate ->
        "template:${body.template}:${body.clientVersion}:${body.block}:${body.startUtf16}:${body.totalUtf16}"
    else -> "${state.target.targetKey}:${body::class}"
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
