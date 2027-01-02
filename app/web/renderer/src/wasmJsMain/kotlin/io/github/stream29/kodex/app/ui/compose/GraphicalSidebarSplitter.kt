@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.app.web.renderer.ui.PointerCoordsExt
import kotlinx.browser.window
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.pointerevents.PointerEvent as BrowserPointerEvent
import kotlin.js.unsafeCast
import kotlin.math.roundToInt

internal val GraphicalSidebarHitWidth = 20.dp
private const val ResizeCursorKeyword = "ew-resize"
private val ResizeCursor = PointerIcon.fromKeyword(ResizeCursorKeyword)
private const val CaptureCursorAttribute = "data-kodex-sidebar-resize-capture"

@Composable
internal fun GraphicalSidebarSplitter(
    side: ToolWindowSide,
    widthPixels: Int,
    minimumPixels: Int,
    maximumPixels: Int,
    columnPixels: Float,
    preview: MutableState<Int?>,
    enabled: Boolean,
    canResize: () -> Boolean,
    onCommit: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val adjustable = enabled && maximumPixels > minimumPixels
    val admitted by rememberUpdatedState({ adjustable && canResize() })
    val commit by rememberUpdatedState(onCommit)
    val width by rememberUpdatedState(widthPixels)
    val input = remember(preview) { SplitterInput(preview) }
    val latestInput by rememberUpdatedState(input)
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val direction = if (side == ToolWindowSide.Left) 1 else -1
    var mounted by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        mounted = true
        onDispose { mounted = false }
    }
    DisposableEffect(input) { onDispose { input.cancel() } }

    fun adjust(pixels: Int): Boolean {
        if (!mounted || !admitted() || latestInput.active) return false
        val target = pixels.coerceIn(minimumPixels, maximumPixels)
        if (target == width) return false
        commit(target)
        return true
    }
    val adjustProgress by rememberUpdatedState<(Float) -> Boolean> {
        it.isFinite() && adjust((it * columnPixels).roundToInt())
    }

    val columns = widthPixels / columnPixels
    val atLimit = widthPixels == minimumPixels || widthPixels == maximumPixels
    val showFocus = focused && allowsFocusProjection()
    val highlight = showFocus || (adjustable && hovered) || input.active
    val colors = MaterialTheme.colorScheme
    val line = when {
        !highlight -> colors.outlineVariant
        atLimit && adjustable -> colors.tertiary
        else -> colors.primary
    }
    Box(
        modifier.width(GraphicalSidebarHitWidth).fillMaxHeight()
            .drawBehind {
                // One physical pixel, centered on the same axis as the 8 dp layout gutter.
                val x = (size.width.toInt() / 2).toFloat()
                drawRect(line, Offset(x, 0f), Size(1f, size.height))
                if (highlight) {
                    val gripWidth = (if (showFocus || atLimit) 5.dp else 3.dp).toPx()
                    val gripHeight = minOf(28.dp.toPx(), size.height)
                    drawRoundRect(
                        line, Offset(x + 0.5f - gripWidth / 2, (size.height - gripHeight) / 2),
                        Size(gripWidth, gripHeight), CornerRadius(gripWidth / 2),
                    )
                }
            }
            .onGloballyPositioned { coordinates = it }
            .focusRequester(focus)
            .onFocusChanged {
                if (focused && !it.isFocused) latestInput.cancel()
                focused = it.isFocused
            }
            .semantics {
                contentDescription = "Resize ${side.name.lowercase()} sidebar"
                stateDescription = "${columns.roundToInt()} columns" + when (widthPixels) {
                    minimumPixels -> ", minimum width"
                    maximumPixels -> ", maximum width"
                    else -> ""
                }
                progressBarRangeInfo = ProgressBarRangeInfo(
                    columns, (minimumPixels / columnPixels)..(maximumPixels / columnPixels),
                )
                if (!adjustable) disabled()
                setProgress { adjustProgress(it) }
            }
            .onPreviewKeyEvent {
                if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (it.key) {
                    Key.Escape -> if (latestInput.active && admitted() &&
                        !it.isShiftPressed && !it.isCtrlPressed && !it.isAltPressed && !it.isMetaPressed
                    ) { latestInput.cancel(); true } else false
                    Key.DirectionLeft -> adjust(width - direction * columnPixels.roundToInt())
                    Key.DirectionRight -> adjust(width + direction * columnPixels.roundToInt())
                    else -> false
                }
            }
            .focusable(adjustable)
            .then(if (!adjustable) Modifier else Modifier
                .pointerHoverIcon(ResizeCursor)
                .hoverable(interaction)
                .pointerInput(side, input) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val press = currentEvent
                        if (input.active || !admitted() || (press.button != PointerButton.Primary &&
                                !(press.button == null && down.type != PointerType.Mouse))
                        ) return@awaitEachGesture

                        val native = press.nativeEvent as? BrowserPointerEvent
                        fun rootX(change: PointerInputChange) =
                            coordinates?.takeIf { it.isAttached }?.localToRoot(change.position)?.x
                        val pixelDensity = density
                        val anchor = if (native != null) viewportX(native) * pixelDensity
                        else rootX(down) ?: return@awaitEachGesture
                        val start = width
                        fun pixelsAt(x: Float) = (start + direction * (x - anchor)).roundToInt()
                            .coerceIn(minimumPixels, maximumPixels)
                        fun finish(x: Float) {
                            try {
                                if (input.active && admitted()) {
                                    val pixels = pixelsAt(x)
                                    if (pixels != start) commit(pixels)
                                }
                            } finally {
                                input.cancel()
                            }
                        }
                        down.consume()
                        focus.requestFocus()
                        preview.value = start
                        if (native != null) {
                            // The Web host may filter moves before Compose (and synthesize moves on
                            // relayout). After Compose hits the strip, use its captured canvas's
                            // events directly, so the moving target cannot affect the delta.
                            input.capture = captureSplitterPointer(
                                native,
                                move = {
                                    if (input.active && admitted()) preview.value = pixelsAt(viewportX(it) * pixelDensity)
                                    else input.cancel()
                                },
                                release = { finish(viewportX(it) * pixelDensity) },
                                canCancelWithEscape = admitted,
                                cancel = input::cancel,
                            )
                            return@awaitEachGesture
                        }
                        try {
                            while (input.active && admitted()) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!input.active || !admitted() || change.isConsumed) break
                                val released = change.changedToUp() && event.type == PointerEventType.Release
                                // Compose can classify a moving pointer as Enter/Exit when it crosses
                                // the strip; use position changes instead of the hover type.
                                if (!released && !(change.pressed && change.positionChanged())) continue
                                val x = rootX(change) ?: break
                                change.consume()
                                if (released) {
                                    finish(x)
                                    break
                                }
                                preview.value = pixelsAt(x)
                            }
                        } finally {
                            input.cancel()
                        }
                    }
                }),
    )
}

private class SplitterInput(private val preview: MutableState<Int?>) {
    val active get() = preview.value != null
    var capture: AutoCloseable? = null

    fun cancel() {
        preview.value = null
        val current = capture
        capture = null
        current?.close()
    }
}

// Compose tracks the original hit path, but the Wasm host only captures touch and pen.
// Capture the actual canvas pointer for this gesture only. Cancellation (including capture
// loss over an interop element) must never look like a release to the width owner.
private fun captureSplitterPointer(
    event: BrowserPointerEvent,
    move: (BrowserPointerEvent) -> Unit,
    release: (BrowserPointerEvent) -> Unit,
    canCancelWithEscape: () -> Boolean,
    cancel: () -> Unit,
): AutoCloseable? {
    val target = event.target as? HTMLElement
    val id = event.pointerId
    if (target == null || !tryCapture(target, id)) { cancel(); return null }
    // Hover has exited when a clamped splitter no longer lies under the captured pointer.
    // Override the canvas's hover cursor for the capture's lifetime, without altering hit testing.
    val cursorStyle = target.ownerDocument?.createElement("style")?.also {
        it.textContent = "[$CaptureCursorAttribute] { cursor: $ResizeCursorKeyword !important; }"
        target.setAttribute(CaptureCursorAttribute, "")
        target.parentElement?.appendChild(it)
    }
    fun forPointer(action: (BrowserPointerEvent) -> Unit): (Event) -> Unit = {
        val pointer = it as BrowserPointerEvent
        if (pointer.pointerId == id) action(pointer)
    }
    val moved = forPointer { if (it.buttons.toInt() and 1 != 0) move(it) else cancel() }
    val released = forPointer { if (it.button.toInt() == 0) release(it) else cancel() }
    val lost = forPointer { cancel() }
    val blur: (Event) -> Unit = { cancel() }
    val preventDrag: (Event) -> Unit = { it.preventDefault() }
    val escape: (Event) -> Unit = {
        val key = it as KeyboardEvent
        if (key.key == "Escape" && !key.shiftKey && !key.ctrlKey && !key.altKey && !key.metaKey && canCancelWithEscape()) {
            key.preventDefault()
            key.stopPropagation()
            cancel()
        }
    }
    target.addEventListener("pointermove", moved)
    target.addEventListener("pointerup", released)
    target.addEventListener("pointercancel", lost)
    target.addEventListener("lostpointercapture", lost)
    target.addEventListener("blur", blur)
    target.addEventListener("dragstart", preventDrag)
    window.addEventListener("blur", blur)
    window.addEventListener("keydown", escape, true)
    return AutoCloseable {
        cursorStyle?.parentNode?.removeChild(cursorStyle)
        target.removeAttribute(CaptureCursorAttribute)
        target.removeEventListener("pointermove", moved)
        target.removeEventListener("pointerup", released)
        target.removeEventListener("pointercancel", lost)
        target.removeEventListener("lostpointercapture", lost)
        target.removeEventListener("blur", blur)
        target.removeEventListener("dragstart", preventDrag)
        window.removeEventListener("blur", blur)
        window.removeEventListener("keydown", escape, true)
        releaseCapture(target, id)
    }
}

private fun tryCapture(target: HTMLElement, id: Int): Boolean = try {
    target.setPointerCapture(id)
    target.hasPointerCapture(id)
} catch (_: Throwable) {
    false
}

private fun releaseCapture(target: HTMLElement, id: Int) {
    if (target.hasPointerCapture(id)) target.releasePointerCapture(id)
}

private fun viewportX(event: BrowserPointerEvent): Float =
    event.unsafeCast<PointerCoordsExt>().clientX.toFloat()
