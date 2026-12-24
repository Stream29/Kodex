package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal object MediaViewportConstants {
    const val MinScale: Double = 0.05
    const val MaxScale: Double = 32.0
    const val StepFactor: Double = 1.25
    const val WheelDecay: Double = 500.0
    const val MinUsableViewportCssPx: Double = 16.0
    const val WheelLinePx: Double = 16.0
}

internal data class MediaViewportCssSize(
    val width: Double,
    val height: Double,
) {
    val isUsable: Boolean
        get() = width.isFinite() && height.isFinite() &&
            width > MediaViewportConstants.MinUsableViewportCssPx &&
            height > MediaViewportConstants.MinUsableViewportCssPx
}

internal data class MediaViewportPoint(
    val x: Double,
    val y: Double,
) {
    val isFinite: Boolean
        get() = x.isFinite() && y.isFinite()
}

internal data class MediaViewportTransform(
    val scale: Double,
    val tx: Double,
    val ty: Double,
)

internal enum class MediaWheelDeltaMode {
    Pixel,
    Line,
    Page,
}

/**
 * Pure 2D affine viewport model shared by image and vector viewers.
 * All internal coordinates are maintained in Double (content pixels -> local CSS px)
 * and satisfy `p = s * q + t`.
 */
internal class MediaViewportController(
    val contentWidth: Double,
    val contentHeight: Double,
) {
    init {
        require(
            contentWidth.isFinite() && contentWidth > 0.0 &&
                contentHeight.isFinite() && contentHeight > 0.0,
        ) {
            "Media content dimensions must be finite positive numbers ($contentWidth x $contentHeight)."
        }
    }

    private var freeTransform by mutableStateOf<MediaViewportTransform?>(null)
    var lastValidViewportCssSize by mutableStateOf<MediaViewportCssSize?>(null)
        private set
    var usable by mutableStateOf(false)
        private set

    private val activePointers = linkedMapOf<Long, MediaViewportPoint>()

    fun isTrackingPointer(id: Long): Boolean = id in activePointers

    fun currentTransform(): MediaViewportTransform? {
        val viewport = lastValidViewportCssSize ?: return null
        return transformFor(viewport)
    }

    fun onViewportChanged(widthCssPx: Double, heightCssPx: Double) {
        val next = MediaViewportCssSize(widthCssPx, heightCssPx)
        if (!next.isUsable) {
            usable = false
            clearPointers()
            return
        }
        val previous = lastValidViewportCssSize
        usable = true
        lastValidViewportCssSize = next
        if (previous != null && (previous.width != next.width || previous.height != next.height)) {
            clearPointers()
            val current = freeTransform ?: return
            freeTransform = current.copy(
                tx = current.tx + (next.width - previous.width) / 2.0,
                ty = current.ty + (next.height - previous.height) / 2.0,
            )
        }
    }

    fun onDensityChanged() {
        clearPointers()
    }

    fun clearPointers() {
        activePointers.clear()
    }

    fun fit(): Boolean {
        usableViewport() ?: return false
        freeTransform = null
        return true
    }

    fun actualSize(): Boolean {
        val viewport = usableViewport() ?: return false
        val current = transformFor(viewport)
        val cx = viewport.width / 2.0
        val cy = viewport.height / 2.0
        return applyTransform(current, 1.0, cx, cy)
    }

    fun zoomIn(): Boolean {
        val viewport = usableViewport() ?: return false
        val current = transformFor(viewport)
        val cx = viewport.width / 2.0
        val cy = viewport.height / 2.0
        return applyTransform(current, current.scale * MediaViewportConstants.StepFactor, cx, cy)
    }

    fun zoomOut(): Boolean {
        val viewport = usableViewport() ?: return false
        val current = transformFor(viewport)
        val cx = viewport.width / 2.0
        val cy = viewport.height / 2.0
        return applyTransform(current, current.scale / MediaViewportConstants.StepFactor, cx, cy)
    }

    fun onWheel(
        deltaY: Double,
        deltaMode: MediaWheelDeltaMode,
        anchorX: Double,
        anchorY: Double,
    ): Boolean {
        val viewport = usableViewport() ?: return false
        if (!deltaY.isFinite() || !anchorX.isFinite() || !anchorY.isFinite()) return false
        if (deltaY == 0.0) return false
        val unit = when (deltaMode) {
            MediaWheelDeltaMode.Pixel -> 1.0
            MediaWheelDeltaMode.Line -> MediaViewportConstants.WheelLinePx
            MediaWheelDeltaMode.Page -> viewport.height
        }
        val current = transformFor(viewport)
        val exponent = -deltaY * unit / MediaViewportConstants.WheelDecay
        if (!exponent.isFinite()) return false
        val requestedScale = current.scale * exp(exponent)
        return applyTransform(current, requestedScale, anchorX, anchorY)
    }

    fun pointerDown(id: Long, x: Double, y: Double): Boolean {
        if (!usable || !x.isFinite() || !y.isFinite()) return false
        if (id in activePointers) {
            activePointers[id] = MediaViewportPoint(x, y)
            return true
        }
        if (activePointers.size >= 2) return false
        activePointers[id] = MediaViewportPoint(x, y)
        return true
    }

    fun pointerMove(updates: Map<Long, MediaViewportPoint>): Boolean {
        if (!usable || updates.isEmpty()) return false
        var anyTracked = false
        for ((id, point) in updates) {
            if (id in activePointers) {
                if (!point.isFinite) return false
                anyTracked = true
            }
        }
        if (!anyTracked) return false
        val before = gesture() ?: return false
        for ((id, point) in updates) {
            if (id in activePointers) activePointers[id] = point
        }
        val after = gesture() ?: return false
        return applyGestureStep(before, after)
    }

    fun pointerUp(id: Long): Boolean = activePointers.remove(id) != null

    fun pointerCancel() {
        clearPointers()
    }

    private fun applyTransform(
        current: MediaViewportTransform,
        requestedScale: Double,
        ax: Double,
        ay: Double,
        bx: Double = ax,
        by: Double = ay,
    ): Boolean {
        if (!requestedScale.isFinite() || requestedScale <= 0.0 ||
            !ax.isFinite() || !ay.isFinite() || !bx.isFinite() || !by.isFinite()
        ) {
            return false
        }
        val s = current.scale
        if (!s.isFinite() || s <= 0.0) return false
        val minBound = min(MediaViewportConstants.MinScale, s)
        val maxBound = max(MediaViewportConstants.MaxScale, s)
        val nextScale = requestedScale.coerceIn(minBound, maxBound)
        val nextTx = bx + (current.tx - ax) * nextScale / s
        val nextTy = by + (current.ty - ay) * nextScale / s
        if (!nextScale.isFinite() || !nextTx.isFinite() || !nextTy.isFinite()) return false
        freeTransform = MediaViewportTransform(nextScale, nextTx, nextTy)
        return true
    }

    private fun applyGestureStep(before: GestureFrame, after: GestureFrame): Boolean {
        if (before == after) return false
        val current = currentTransform() ?: return false
        val requestedScale = if (before.distance > 0.0 && after.distance > 0.0) {
            current.scale * after.distance / before.distance
        } else {
            current.scale
        }
        return applyTransform(current, requestedScale, before.centerX, before.centerY, after.centerX, after.centerY)
    }

    private fun usableViewport(): MediaViewportCssSize? =
        if (usable) lastValidViewportCssSize else null

    private fun transformFor(viewport: MediaViewportCssSize): MediaViewportTransform {
        freeTransform?.let { return it }
        val scale = min(viewport.width / contentWidth, viewport.height / contentHeight)
        val tx = (viewport.width - contentWidth * scale) / 2.0
        val ty = (viewport.height - contentHeight * scale) / 2.0
        return MediaViewportTransform(scale, tx, ty)
    }

    private data class GestureFrame(
        val centerX: Double,
        val centerY: Double,
        val distance: Double,
    )

    private fun gesture(): GestureFrame? {
        val iter = activePointers.values.iterator()
        if (!iter.hasNext()) return null
        val first = iter.next()
        val second = if (iter.hasNext()) iter.next() else first
        return GestureFrame(
            centerX = (first.x + second.x) / 2.0,
            centerY = (first.y + second.y) / 2.0,
            distance = hypot(first.x - second.x, first.y - second.y),
        )
    }
}
