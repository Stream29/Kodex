package dev.kauri.framework

import kotlin.time.TimeSource

internal data class DisplayWorkArea(val position: WindowPosition, val size: WindowSize) {
    private val right get() = position.x.toLong() + size.width
    private val bottom get() = position.y.toLong() + size.height

    fun intersection(position: WindowPosition, size: WindowSize): Long {
        val width = minOf(right, position.x.toLong() + size.width) - maxOf(this.position.x, position.x)
        val height = minOf(bottom, position.y.toLong() + size.height) - maxOf(this.position.y, position.y)
        return width.coerceAtLeast(0) * height.coerceAtLeast(0)
    }

    fun fit(placement: WindowPlacement, minimum: WindowSize, center: Boolean): WindowPlacement {
        val fittedSize = WindowSize(
            placement.normalSize.width.coerceIn(minOf(minimum.width, size.width), size.width),
            placement.normalSize.height.coerceIn(minOf(minimum.height, size.height), size.height),
        )
        val fittedPosition = placement.normalPosition?.let { (x, y) ->
            val minX = position.x.toLong()
            val minY = position.y.toLong()
            val maxX = (right - fittedSize.width).coerceAtMost(Int.MAX_VALUE.toLong())
            val maxY = (bottom - fittedSize.height).coerceAtMost(Int.MAX_VALUE.toLong())
            if (center) WindowPosition(
                (minX + (size.width - fittedSize.width) / 2).coerceAtMost(maxX).toInt(),
                (minY + (size.height - fittedSize.height) / 2).coerceAtMost(maxY).toInt(),
            ) else WindowPosition(
                x.toLong().coerceIn(minX, maxX).toInt(),
                y.toLong().coerceIn(minY, maxY).toInt(),
            )
        }
        return placement.copy(normalSize = fittedSize, normalPosition = fittedPosition)
    }
}

/** Work areas are in screen coordinates, primary first. Ties prefer the first work area. */
internal fun resolveWindowPlacement(
    placement: WindowPlacement,
    displays: List<DisplayWorkArea>,
    minSize: WindowSize? = null,
): WindowPlacement {
    val minimum = minSize ?: WindowSize(1, 1)
    val primary = displays.firstOrNull() ?: return placement.copy(
        normalSize = WindowSize(
            maxOf(placement.normalSize.width, minimum.width),
            maxOf(placement.normalSize.height, minimum.height),
        ),
        normalPosition = null,
    )
    if (placement.normalPosition == null) return primary.fit(placement, minimum, center = false)
    var current = placement
    while (true) {
        val position = checkNotNull(current.normalPosition)
        var area = 0L
        var best: DisplayWorkArea? = null
        for (display in displays) {
            val intersection = display.intersection(position, current.normalSize)
            if (intersection > area) {
                area = intersection
                best = display
            }
        }
        val fitted = (best ?: primary).fit(current, minimum, center = best == null)
        if (fitted == current) return fitted
        // A fitted frame is fully contained. If work areas overlap, only an earlier area
        // can win on the next pass, and only raising the size to the minimum can move it.
        current = fitted
    }
}

/** AppKit frame Y to desktop frame Y, and vice versa. */
internal fun flipMacWindowY(primaryHeight: Double, y: Double, frameHeight: Double): Double =
    primaryHeight - (y + frameHeight)

internal fun windowsWorkspaceToScreen(position: WindowPosition, workOffset: WindowPosition): WindowPosition =
    WindowPosition(position.x + workOffset.x, position.y + workOffset.y)

internal fun windowsScreenToWorkspace(position: WindowPosition, workOffset: WindowPosition): WindowPosition =
    WindowPosition(position.x - workOffset.x, position.y - workOffset.y)

internal data class WindowGeometryState(
    val maximized: Boolean = false,
    val minimized: Boolean = false,
    val fullscreen: Boolean = false,
    val fullscreenTransitioning: Boolean = false,
    val tiled: Boolean = false,
) {
    val transient get() = minimized || fullscreen || fullscreenTransitioning || tiled
}

/** Main-thread only. Bounds and restore mode are independent; transient frames never become normal bounds. */
internal class WindowGeometryTracker(
    initialPlacement: WindowPlacement,
    private val onPlacementChange: ((WindowPlacement) -> Unit)?,
) {
    private enum class Phase { Initializing, Mapped, Closing }
    private data class Pending(val size: WindowSize, val position: WindowPosition?, val observedAtMs: Long)

    private val clock = TimeSource.Monotonic.markNow()
    private var phase = Phase.Initializing
    private var state = WindowGeometryState()
    private var placement = initialPlacement
    private var pendingNormalBounds: Pending? = null

    val canRecordNormalBounds: Boolean
        get() = phase == Phase.Mapped && !state.maximized && !state.transient

    fun mapped() {
        if (phase == Phase.Initializing) phase = Phase.Mapped
    }

    fun observeState(state: WindowGeometryState) {
        if (phase != Phase.Mapped) return
        this.state = state
        if (!canRecordNormalBounds) pendingNormalBounds = null
        if (!state.transient) {
            update(placement.copy(mode = if (state.maximized) WindowDisplayMode.Maximized else WindowDisplayMode.Normal))
        }
    }

    fun observeNormalBounds(
        size: WindowSize,
        position: WindowPosition?,
        nowMs: Long = clock.elapsedNow().inWholeMilliseconds,
    ) {
        if (!canRecordNormalBounds) return
        val pending = pendingNormalBounds
        if (size == placement.normalSize && position == placement.normalPosition) {
            pendingNormalBounds = null
        } else if (pending == null || pending.size != size || pending.position != position) {
            pendingNormalBounds = Pending(size, position, nowMs)
        }
    }

    fun tick(nowMs: Long = clock.elapsedNow().inWholeMilliseconds) {
        val pending = pendingNormalBounds ?: return
        if (canRecordNormalBounds && nowMs - pending.observedAtMs >= 250) flushBounds()
    }

    fun close() {
        if (phase == Phase.Closing) return
        val flush = canRecordNormalBounds
        phase = Phase.Closing
        if (flush) flushBounds() else pendingNormalBounds = null
    }

    private fun flushBounds() {
        val pending = pendingNormalBounds ?: return
        pendingNormalBounds = null
        update(placement.copy(normalSize = pending.size, normalPosition = pending.position))
    }

    private fun update(value: WindowPlacement) {
        if (value == placement) return
        placement = value
        runCatching { onPlacementChange?.invoke(value) }
    }
}
