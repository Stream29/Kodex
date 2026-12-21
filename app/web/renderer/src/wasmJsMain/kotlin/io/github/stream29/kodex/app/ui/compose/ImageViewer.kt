@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import kotlinx.browser.window
import org.w3c.dom.events.Event
import org.w3c.dom.events.WheelEvent
import org.w3c.dom.pointerevents.PointerEvent as BrowserPointerEvent

/**
 * Snapshot of one enlarged raster image, holding a displayable bitmap reference,
 * pure-value actions, origin metadata, and its own 2D viewport controller.
 */
internal class EnlargedImage(
    val bitmap: ImageBitmap,
    val title: String,
    val actions: List<EnlargedImageAction>,
    override val triggerFocus: FocusRequester,
    override val origin: EnlargedPreviewOrigin,
    val viewport: MediaViewportController = MediaViewportController(
        contentWidth = bitmap.width.toDouble(),
        contentHeight = bitmap.height.toDouble(),
    ),
) : EnlargedMedia {
    init {
        bitmap.requireDisplayable()
    }

    override var needsFocus by mutableStateOf(true)

    override fun dismiss() {
        viewport.clearPointers()
    }
}

@Composable
internal fun MediaViewerToolbar(
    viewer: EnlargedMedia,
    enabled: Boolean,
    showViewportActions: Boolean,
    viewportActionsEnabled: Boolean,
    onClose: () -> Unit,
    onFit: () -> Unit,
    onActualSize: () -> Unit,
    onZoomOut: () -> Unit,
    onZoomIn: () -> Unit,
    trailingActions: @Composable RowScope.() -> Unit = {},
) {
    val close = remember { FocusRequester() }
    var placed by remember { mutableStateOf(false) }
    LaunchedEffect(viewer, enabled, placed) {
        if (enabled && placed && viewer.needsFocus && close.requestFocus()) viewer.needsFocus = false
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        CompactTextButton(onClose, Modifier.focusRequester(close).onPlaced { placed = true }, enabled = enabled) {
            Text("Close")
        }
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            if (showViewportActions) {
                val ready = enabled && viewportActionsEnabled
                CompactTextButton(onFit, enabled = ready) { Text("Fit") }
                CompactTextButton(onActualSize, enabled = ready) { Text("100%") }
                CompactTextButton(onZoomOut, enabled = ready) { Text("Zoom out") }
                CompactTextButton(onZoomIn, enabled = ready) { Text("Zoom in") }
            }
            trailingActions()
        }
    }
}

@Composable
internal fun ImageViewer(
    viewer: EnlargedImage,
    enabled: Boolean,
    onClose: () -> Unit,
    canOpenFile: Boolean = false,
    onOpenFile: (EnvironmentFileLocation, String?) -> Unit = { _, _ -> },
) {
    val densityValue = LocalDensity.current.density
    val currentDensity by rememberUpdatedState(densityValue)
    val currentEnabled by rememberUpdatedState(enabled)
    var canvasIntSize by remember(viewer) { mutableStateOf<IntSize?>(null) }
    val uriHandler = LocalUriHandler.current

    LaunchedEffect(viewer, densityValue) {
        viewer.viewport.onDensityChanged()
    }
    LaunchedEffect(viewer, densityValue, canvasIntSize) {
        val size = canvasIntSize ?: return@LaunchedEffect
        val d = densityValue.toDouble()
        if (d > 0.0) {
            viewer.viewport.onViewportChanged(size.width.toDouble() / d, size.height.toDouble() / d)
        }
    }
    LaunchedEffect(viewer, enabled) {
        if (!enabled) viewer.viewport.clearPointers()
    }
    DisposableEffect(viewer) {
        val clear: (Event) -> Unit = { viewer.viewport.clearPointers() }
        window.addEventListener("blur", clear)
        window.addEventListener("pagehide", clear)
        onDispose {
            window.removeEventListener("blur", clear)
            window.removeEventListener("pagehide", clear)
            viewer.viewport.clearPointers()
        }
    }

    Column(Modifier.fillMaxSize()) {
        MediaViewerToolbar(
            viewer = viewer,
            enabled = enabled,
            showViewportActions = true,
            viewportActionsEnabled = viewer.viewport.usable,
            onClose = onClose,
            onFit = { viewer.viewport.fit() },
            onActualSize = { viewer.viewport.actualSize() },
            onZoomOut = { viewer.viewport.zoomOut() },
            onZoomIn = { viewer.viewport.zoomIn() },
        ) {
            for (action in viewer.actions) {
                when (action) {
                    is EnlargedImageAction.OpenFile -> CompactTextButton(
                        onClick = { onOpenFile(action.location, action.htmlBundleRoot) },
                        enabled = enabled && canOpenFile,
                    ) {
                        Text(action.label)
                    }
                    is EnlargedImageAction.OpenExternalUrl -> {
                        val safe = isSafeAssistantMarkdownUrl(action.url)
                        CompactTextButton(
                            onClick = {
                                if (safe) runCatching { uriHandler.openUri(action.url) }
                            },
                            enabled = enabled && safe,
                        ) {
                            Text(action.label)
                        }
                    }
                }
            }
        }
        HorizontalDivider()
        Box(Modifier.fillMaxSize().clipToBounds()) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .semantics { contentDescription = viewer.title }
                    .onSizeChanged { size ->
                        canvasIntSize = size
                        val d = currentDensity.toDouble()
                        if (d > 0.0) {
                            viewer.viewport.onViewportChanged(size.width.toDouble() / d, size.height.toDouble() / d)
                        }
                    }
                    .pointerInput(viewer) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                val d = currentDensity.toDouble()
                                if (!currentEnabled || !viewer.viewport.usable || !d.isFinite() || d <= 0.0) {
                                    viewer.viewport.clearPointers()
                                    continue
                                }
                                if (event.type == PointerEventType.Scroll) {
                                    event.changes.forEach { it.consume() }
                                    val anchor = event.changes.firstOrNull()?.position ?: Offset.Zero
                                    val nativeWheel = event.nativeEvent as? WheelEvent
                                    val deltaY: Double
                                    val deltaMode: MediaWheelDeltaMode
                                    if (nativeWheel != null) {
                                        deltaY = nativeWheel.deltaY
                                        deltaMode = when (nativeWheel.deltaMode) {
                                            WheelEvent.DOM_DELTA_LINE -> MediaWheelDeltaMode.Line
                                            WheelEvent.DOM_DELTA_PAGE -> MediaWheelDeltaMode.Page
                                            else -> MediaWheelDeltaMode.Pixel
                                        }
                                    } else {
                                        deltaY = event.changes.fold(0.0) { acc, change ->
                                            acc + change.scrollDelta.y.toDouble()
                                        }
                                        deltaMode = MediaWheelDeltaMode.Pixel
                                    }
                                    viewer.viewport.onWheel(
                                        deltaY = deltaY,
                                        deltaMode = deltaMode,
                                        anchorX = anchor.x.toDouble() / d,
                                        anchorY = anchor.y.toDouble() / d,
                                    )
                                    continue
                                }
                                val isPointerCancel =
                                    (event.nativeEvent as? BrowserPointerEvent)?.type == "pointercancel"
                                if (isPointerCancel) {
                                    viewer.viewport.pointerCancel()
                                    event.changes.forEach { it.consume() }
                                    continue
                                }

                                // 1. Remove released pointers (or mouse pointer if primary button is no longer held).
                                for (change in event.changes) {
                                    val id = change.id.value
                                    val released = !change.pressed ||
                                        (change.type == PointerType.Mouse && !event.buttons.isPrimaryPressed)
                                    if (released && viewer.viewport.isTrackingPointer(id)) {
                                        viewer.viewport.pointerUp(id)
                                        change.consume()
                                    }
                                }

                                // 2. Apply batched move for pointers that were already tracked and remain pressed.
                                var updates: MutableMap<Long, MediaViewportPoint>? = null
                                for (change in event.changes) {
                                    val id = change.id.value
                                    if (!change.pressed || change.changedToDown()) continue
                                    if (change.type == PointerType.Mouse && !event.buttons.isPrimaryPressed) continue
                                    if (viewer.viewport.isTrackingPointer(id)) {
                                        val map = updates ?: linkedMapOf<Long, MediaViewportPoint>().also { updates = it }
                                        map[id] = MediaViewportPoint(
                                            change.position.x.toDouble() / d,
                                            change.position.y.toDouble() / d,
                                        )
                                        change.consume()
                                    }
                                }
                                updates?.let { viewer.viewport.pointerMove(it) }

                                // 3. Admit newly downed pointers (mouse requires primary button; max 2 pointers).
                                for (change in event.changes) {
                                    if (!change.changedToDown() || !change.pressed) continue
                                    if (change.type == PointerType.Mouse && !event.buttons.isPrimaryPressed) continue
                                    val accepted = viewer.viewport.pointerDown(
                                        id = change.id.value,
                                        x = change.position.x.toDouble() / d,
                                        y = change.position.y.toDouble() / d,
                                    )
                                    if (accepted) change.consume()
                                }
                            }
                        }
                    },
            ) {
                val transform = viewer.viewport.currentTransform() ?: return@Canvas
                val d = density.toDouble()
                if (!d.isFinite() || d <= 0.0) return@Canvas
                withTransform({
                    translate(
                        left = (transform.tx * d).toFloat(),
                        top = (transform.ty * d).toFloat(),
                    )
                    scale(
                        scaleX = (transform.scale * d).toFloat(),
                        scaleY = (transform.scale * d).toFloat(),
                        pivot = Offset.Zero,
                    )
                }) {
                    val imageSize = IntSize(viewer.bitmap.width, viewer.bitmap.height)
                    drawImage(
                        image = viewer.bitmap,
                        srcOffset = IntOffset.Zero,
                        srcSize = imageSize,
                        dstOffset = IntOffset.Zero,
                        dstSize = imageSize,
                        filterQuality = FilterQuality.Medium,
                    )
                }
            }
        }
    }
}
