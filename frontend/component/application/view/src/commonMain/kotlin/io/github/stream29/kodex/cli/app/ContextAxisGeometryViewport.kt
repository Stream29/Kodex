package io.github.stream29.kodex.cli.app

import kotlin.math.exp
import kotlin.math.floor

internal object ContextAxisGestureConstants {
    /** CSS pixels per DOM_DELTA_LINE step, aligned with MediaViewport. */
    const val WebWheelLinePx: Double = 16.0

    /** Clamp ceiling for a single Web Ctrl+wheel normalized delta (CSS px). */
    const val WebCtrlWheelMaxDeltaPx: Double = 500.0

    /** Exponential denominator for Web Ctrl+wheel zoom (`exp(-clamp(d, -500, 500) / 500)`). */
    const val WebCtrlWheelDecayPx: Double = 500.0

    /** Multiplicative factor per TUI Ctrl+wheel notch. */
    const val TuiCtrlWheelZoomFactor: Double = 1.25

    /** Maximum TUI row shift per plain wheel notch (`min(3, Hrows) / Hrows`). */
    const val TuiPlainWheelMaxRows: Int = 3

    /** Multiplicative factor for center-anchored `±` zoom buttons. */
    const val ButtonZoomFactor: Double = 2.0

    /** Directional boundary snap tolerance in mass units (applies only when moving toward that edge). */
    const val BoundarySnapEpsilon: Double = 1e-6
}

/** Normalized DOM WheelEvent `deltaMode` without depending on browser DOM types. */
internal enum class ContextAxisWheelDeltaMode {
    Pixel,
    Line,
    Page,
}

/**
 * High-precision non-negative position along the measured-token mass axis: `whole + fraction`,
 * where `whole >= 0L` and `fraction in [0.0, 1.0)`.
 *
 * Keeps large offsets exact in `Long` and computes differences integer-first before combining
 * local fractional parts so deep zoom never suffers floating-point cancellation.
 */
internal data class AxisMassPosition(
    val whole: Long,
    val fraction: Double = 0.0,
) : Comparable<AxisMassPosition> {
    init {
        require(whole >= 0L) { "AxisMassPosition.whole must be non-negative: $whole." }
        require(fraction.isFinite() && fraction >= 0.0 && fraction < 1.0) {
            "AxisMassPosition.fraction must be finite and in [0.0, 1.0): $fraction."
        }
    }

    /** Exact signed difference `(this - other)` computed integer-first to avoid cancellation. */
    fun minusToDouble(other: AxisMassPosition): Double =
        (whole - other.whole).toDouble() + (fraction - other.fraction)

    /** Exact signed difference `(mass - this)` computed integer-first. */
    fun offsetOf(mass: Long): Double =
        (mass - whole).toDouble() - fraction

    override fun compareTo(other: AxisMassPosition): Int {
        whole.compareTo(other.whole).let { if (it != 0) return it }
        return fraction.compareTo(other.fraction)
    }

    companion object {
        val Zero: AxisMassPosition = AxisMassPosition(0L, 0.0)

        /** Converts a finite non-negative `Double` in `[0.0, maxWhole]` into a normalized position. */
        fun fromNonNegativeDouble(value: Double, maxWhole: Long): AxisMassPosition {
            if (!value.isFinite() || value <= 0.0 || maxWhole <= 0L) return Zero
            val maxDouble = maxWhole.toDouble()
            if (value >= maxDouble) return AxisMassPosition(maxWhole, 0.0)
            val floored = floor(value)
            val w = floored.toLong().coerceIn(0L, maxWhole)
            val f = (value - floored).coerceIn(0.0, 1.0)
            return normalize(w, f, maxWhole)
        }

        private fun normalize(whole: Long, fraction: Double, maxWhole: Long): AxisMassPosition {
            if (maxWhole <= 0L || !fraction.isFinite()) return Zero
            val carry = floor(fraction)
            val rem = fraction - carry
            val carryLong = if (carry >= Long.MAX_VALUE.toDouble()) {
                Long.MAX_VALUE
            } else if (carry <= Long.MIN_VALUE.toDouble()) {
                Long.MIN_VALUE
            } else {
                carry.toLong()
            }
            val nextWhole = when {
                carryLong > 0L && whole > Long.MAX_VALUE - carryLong -> Long.MAX_VALUE
                carryLong < 0L && whole < Long.MIN_VALUE - carryLong -> Long.MIN_VALUE
                else -> whole + carryLong
            }
            if (nextWhole < 0L) return Zero
            if (nextWhole >= maxWhole) return AxisMassPosition(maxWhole, 0.0)
            val cleanFrac = if (rem <= 0.0 || rem >= 1.0) 0.0 else rem
            return AxisMassPosition(nextWhole, cleanFrac)
        }
    }
}

/**
 * Pure zoom/pan viewport over the unified measured-token axis `[0, totalMass]`.
 *
 * - Visible mass span `V = clamp(W / zoom, 1, W)` when `W > 1`, otherwise `W`.
 * - Zoom has no arbitrary viewer cap; upper zoom bound is `V = 1.0` (`zoom = W`).
 * - `zoom == 1.0` is always a hard Fit reset (`from = 0`, `visibleSpan = W`).
 * - Local zoom never alters full-axis percentages (which always divide by `totalMass`).
 */
internal data class ContextAxisViewport(
    val totalMass: Long,
    val zoom: Double,
    val from: AxisMassPosition,
    val visibleSpan: Double,
) {
    init {
        require(totalMass >= 0L) { "ContextAxisViewport.totalMass must be non-negative: $totalMass." }
        require(zoom.isFinite() && zoom >= 1.0) { "ContextAxisViewport.zoom must be finite and >= 1.0: $zoom." }
        require(visibleSpan.isFinite() && visibleSpan >= 0.0) {
            "ContextAxisViewport.visibleSpan must be finite and non-negative: $visibleSpan."
        }
    }

    /** Zoom and pan are enabled iff `W > 1`. */
    val canZoomOrPan: Boolean
        get() = totalMass > 1L

    /** True when the entire axis is currently displayed at Fit (`1x`) or `W <= 1`. */
    val isFit: Boolean
        get() = !canZoomOrPan || zoom <= 1.0

    /** Maximum valid start offset `W - V` for the current [visibleSpan]. */
    val maxFrom: AxisMassPosition
        get() = maxStartFor(totalMass, visibleSpan)

    /** Approximate inclusive-start to exclusive-end mass coordinates for rendering and intersection. */
    val endMass: AxisMassPosition
        get() = if (isFit) {
            AxisMassPosition(totalMass, 0.0)
        } else {
            addMassDelta(from, visibleSpan, AxisMassPosition(totalMass, 0.0), snapDirection = 0)
        }

    /** Maps a mass coordinate [mass] into `[0.0, axisHeight]` using integer-first offset math. */
    fun massToAxisCoordinate(mass: Long, axisHeight: Double): Double {
        if (!axisHeight.isFinite() || axisHeight <= 0.0 || visibleSpan <= 0.0) return 0.0
        val relative = from.offsetOf(mass)
        return ((relative / visibleSpan) * axisHeight).coerceIn(0.0, axisHeight)
    }

    /** Maps a local coordinate in `[0.0, axisHeight]` to a mass position along the axis. */
    fun axisCoordinateToMass(localY: Double, axisHeight: Double): AxisMassPosition {
        if (!axisHeight.isFinite() || axisHeight <= 0.0 || !localY.isFinite() || visibleSpan <= 0.0) {
            return from
        }
        val ratio = (localY / axisHeight).coerceIn(0.0, 1.0)
        return addMassDelta(from, ratio * visibleSpan, AxisMassPosition(totalMass, 0.0), snapDirection = 0)
    }

    companion object {
        /** Exact hard Fit reset (`1x`, `from = 0`, `visibleSpan = totalMass`). */
        fun fit(totalMass: Long): ContextAxisViewport {
            val safeMass = totalMass.coerceAtLeast(0L)
            return ContextAxisViewport(
                totalMass = safeMass,
                zoom = 1.0,
                from = AxisMassPosition.Zero,
                visibleSpan = safeMass.toDouble(),
            )
        }
    }
}

/** Result of a single discrete gesture or button step on [ContextAxisViewport]. */
internal data class ContextAxisGestureResult(
    val viewport: ContextAxisViewport,
    /** Whether the axis consumed the event (plain scroll at bounds returns `false` to hand off to host). */
    val consumed: Boolean,
    /** Whether zoom or visible offset actually changed (callers cancel hover / re-layout only when `true`). */
    val changed: Boolean,
)

/**
 * Pointer-anchored zoom around relative position `anchorRatio in [0, 1]`.
 *
 * Uses `from' = from + p * (V - V')` so large offsets keep full `Long` + fractional precision,
 * hard-resets to Fit when `targetZoom <= 1.0`, and snaps to `[0, W - V']` only when moving toward
 * that boundary within [ContextAxisGestureConstants.BoundarySnapEpsilon].
 */
internal fun zoomContextAxisAtAnchor(
    viewport: ContextAxisViewport,
    zoomFactor: Double,
    anchorRatio: Double,
    consumeAtLimit: Boolean = true,
): ContextAxisGestureResult {
    if (!viewport.canZoomOrPan || !zoomFactor.isFinite() || zoomFactor <= 0.0 || !anchorRatio.isFinite()) {
        return ContextAxisGestureResult(viewport, consumed = false, changed = false)
    }
    val maxZoom = viewport.totalMass.toDouble()
    val rawTargetZoom = viewport.zoom * zoomFactor
    if (!rawTargetZoom.isFinite()) {
        return ContextAxisGestureResult(viewport, consumed = consumeAtLimit, changed = false)
    }
    val targetZoom = rawTargetZoom.coerceIn(1.0, maxZoom)
    if (targetZoom <= 1.0) {
        val reset = ContextAxisViewport.fit(viewport.totalMass)
        val changed = reset != viewport
        return ContextAxisGestureResult(reset, consumed = consumeAtLimit || changed, changed = changed)
    }

    val newSpan = (viewport.totalMass.toDouble() / targetZoom).coerceIn(1.0, maxZoom)
    val clampedAnchor = anchorRatio.coerceIn(0.0, 1.0)
    val deltaFrom = clampedAnchor * (viewport.visibleSpan - newSpan)
    val maxStart = maxStartFor(viewport.totalMass, newSpan)
    val snapDir = when {
        deltaFrom < 0.0 -> -1
        deltaFrom > 0.0 -> 1
        else -> 0
    }
    val newFrom = addMassDelta(viewport.from, deltaFrom, maxStart, snapDir)
    val next = ContextAxisViewport(
        totalMass = viewport.totalMass,
        zoom = targetZoom,
        from = newFrom,
        visibleSpan = newSpan,
    )
    val changed = next != viewport
    return ContextAxisGestureResult(next, consumed = consumeAtLimit || changed, changed = changed)
}

/** Center-anchored `±` button zoom (`2x` in or `0.5x` out). */
internal fun zoomContextAxisByButton(
    viewport: ContextAxisViewport,
    zoomIn: Boolean,
): ContextAxisGestureResult {
    val factor = if (zoomIn) {
        ContextAxisGestureConstants.ButtonZoomFactor
    } else {
        1.0 / ContextAxisGestureConstants.ButtonZoomFactor
    }
    return zoomContextAxisAtAnchor(
        viewport = viewport,
        zoomFactor = factor,
        anchorRatio = 0.5,
        consumeAtLimit = false,
    )
}

/**
 * Pans the viewport by [deltaFractionOfView] of the current visible span `V`
 * (`> 0` moves toward later content, `< 0` moves toward earlier content).
 *
 * Returns `consumed = false` when already at Fit (`1x`) or already against the target boundary,
 * allowing outer containers to handle continued scrolling.
 */
internal fun panContextAxisByFraction(
    viewport: ContextAxisViewport,
    deltaFractionOfView: Double,
): ContextAxisGestureResult {
    if (viewport.isFit || !deltaFractionOfView.isFinite() || deltaFractionOfView == 0.0) {
        return ContextAxisGestureResult(viewport, consumed = false, changed = false)
    }
    val deltaMass = deltaFractionOfView * viewport.visibleSpan
    if (!deltaMass.isFinite() || deltaMass == 0.0) {
        return ContextAxisGestureResult(viewport, consumed = false, changed = false)
    }
    val maxStart = viewport.maxFrom
    val snapDir = if (deltaMass < 0.0) -1 else 1
    val newFrom = addMassDelta(viewport.from, deltaMass, maxStart, snapDir)
    val changed = newFrom != viewport.from
    if (!changed) {
        return ContextAxisGestureResult(viewport, consumed = false, changed = false)
    }
    return ContextAxisGestureResult(
        viewport = viewport.copy(from = newFrom),
        consumed = true,
        changed = true,
    )
}

/**
 * Applies a pointer drag displacement [pointerDeltaY] on an axis of height [axisHeight].
 *
 * Dragging downward (`pointerDeltaY > 0`) pulls earlier content down into view (`from` decreases);
 * dragging upward (`pointerDeltaY < 0`) pulls later content up into view (`from` increases).
 */
internal fun applyContextAxisDragPan(
    viewport: ContextAxisViewport,
    pointerDeltaY: Double,
    axisHeight: Double,
): ContextAxisGestureResult {
    if (!axisHeight.isFinite() || axisHeight <= 0.0 || !pointerDeltaY.isFinite() || pointerDeltaY == 0.0) {
        return ContextAxisGestureResult(viewport, consumed = false, changed = false)
    }
    return panContextAxisByFraction(viewport, -pointerDeltaY / axisHeight)
}

/**
 * Pure Web/Wasm wheel gesture math (`pre-cost.md` L157–159):
 * - Computes `H = layoutHeightPx / density` and `p = clamp(localYPx / layoutHeightPx, 0, 1)`
 *   without double-multiplying screen density.
 * - Normalizes `deltaY` by `deltaMode` (`Pixel = 1`, `Line = 16`, `Page = H`).
 * - Pure Ctrl: zooms by `exp(-clamp(d, -500, 500) / 500)` around `p`, consuming even at limits.
 * - No modifiers: pans `from` by `(d / H) * V`, consuming only on actual movement.
 * - Other modifiers or active drag: ignored (`consumed = false`).
 */
internal fun applyContextAxisWebWheel(
    viewport: ContextAxisViewport,
    deltaY: Double,
    deltaMode: ContextAxisWheelDeltaMode,
    localYPx: Double,
    layoutHeightPx: Double,
    density: Double,
    ctrlPressed: Boolean,
    hasOtherModifiers: Boolean,
    isDragging: Boolean,
): ContextAxisGestureResult {
    if (!viewport.canZoomOrPan || hasOtherModifiers || isDragging) {
        return ContextAxisGestureResult(viewport, consumed = false, changed = false)
    }
    if (!deltaY.isFinite() || deltaY == 0.0 ||
        !localYPx.isFinite() ||
        !layoutHeightPx.isFinite() || layoutHeightPx <= 0.0 ||
        !density.isFinite() || density <= 0.0
    ) {
        return ContextAxisGestureResult(viewport, consumed = false, changed = false)
    }
    val heightCssPx = layoutHeightPx / density
    if (!heightCssPx.isFinite() || heightCssPx <= 0.0) {
        return ContextAxisGestureResult(viewport, consumed = false, changed = false)
    }
    val unit = when (deltaMode) {
        ContextAxisWheelDeltaMode.Pixel -> 1.0
        ContextAxisWheelDeltaMode.Line -> ContextAxisGestureConstants.WebWheelLinePx
        ContextAxisWheelDeltaMode.Page -> heightCssPx
    }
    val normalizedDelta = deltaY * unit
    if (!normalizedDelta.isFinite() || normalizedDelta == 0.0) {
        return ContextAxisGestureResult(viewport, consumed = false, changed = false)
    }
    return if (ctrlPressed) {
        val clamped = normalizedDelta.coerceIn(
            -ContextAxisGestureConstants.WebCtrlWheelMaxDeltaPx,
            ContextAxisGestureConstants.WebCtrlWheelMaxDeltaPx,
        )
        val factor = exp(-clamped / ContextAxisGestureConstants.WebCtrlWheelDecayPx)
        val anchorRatio = (localYPx / layoutHeightPx).coerceIn(0.0, 1.0)
        zoomContextAxisAtAnchor(
            viewport = viewport,
            zoomFactor = factor,
            anchorRatio = anchorRatio,
            consumeAtLimit = true,
        )
    } else {
        panContextAxisByFraction(viewport, normalizedDelta / heightCssPx)
    }
}

/**
 * Pure TUI wheel gesture math (`pre-cost.md` L160):
 * - Pure Ctrl: zooms by `1.25` (WheelUp) or `1 / 1.25` (WheelDown) anchored at `(localRow + 0.5) / axisHeightRows`,
 *   consuming even at limits.
 * - No modifiers: pans by `min(3, axisHeightRows) / axisHeightRows` screen, consuming only on actual movement.
 * - Other modifiers, invalid height, or active drag: ignored (`consumed = false`).
 */
internal fun applyContextAxisTuiWheel(
    viewport: ContextAxisViewport,
    wheelUp: Boolean,
    localRow: Int,
    axisHeightRows: Int,
    ctrlPressed: Boolean,
    hasOtherModifiers: Boolean,
    isDragging: Boolean,
): ContextAxisGestureResult {
    if (!viewport.canZoomOrPan || axisHeightRows <= 0 || hasOtherModifiers || isDragging) {
        return ContextAxisGestureResult(viewport, consumed = false, changed = false)
    }
    return if (ctrlPressed) {
        val anchorRatio = ((localRow.toDouble() + 0.5) / axisHeightRows.toDouble()).coerceIn(0.0, 1.0)
        val factor = if (wheelUp) {
            ContextAxisGestureConstants.TuiCtrlWheelZoomFactor
        } else {
            1.0 / ContextAxisGestureConstants.TuiCtrlWheelZoomFactor
        }
        zoomContextAxisAtAnchor(
            viewport = viewport,
            zoomFactor = factor,
            anchorRatio = anchorRatio,
            consumeAtLimit = true,
        )
    } else {
        val stepRows = minOf(ContextAxisGestureConstants.TuiPlainWheelMaxRows, axisHeightRows).toDouble()
        val deltaFraction = stepRows / axisHeightRows.toDouble()
        panContextAxisByFraction(viewport, if (wheelUp) -deltaFraction else deltaFraction)
    }
}

private fun maxStartFor(totalMass: Long, visibleSpan: Double): AxisMassPosition {
    if (totalMass <= 1L || !visibleSpan.isFinite()) return AxisMassPosition.Zero
    val clampedSpan = visibleSpan.coerceIn(1.0, totalMass.toDouble())
    val spanFloor = floor(clampedSpan)
    val spanFrac = clampedSpan - spanFloor
    val spanWhole = spanFloor.toLong().coerceIn(0L, totalMass)
    return if (spanFrac == 0.0) {
        AxisMassPosition((totalMass - spanWhole).coerceAtLeast(0L), 0.0)
    } else {
        val whole = totalMass - spanWhole - 1L
        if (whole < 0L) AxisMassPosition.Zero else AxisMassPosition(whole, (1.0 - spanFrac).coerceIn(0.0, 1.0))
    }
}

private fun addMassDelta(
    current: AxisMassPosition,
    delta: Double,
    maxStart: AxisMassPosition,
    snapDirection: Int,
): AxisMassPosition {
    if (!delta.isFinite() || maxStart == AxisMassPosition.Zero) return AxisMassPosition.Zero
    val deltaFloor = floor(delta)
    val deltaFrac = delta - deltaFloor
    val deltaWhole = when {
        deltaFloor >= Long.MAX_VALUE.toDouble() -> Long.MAX_VALUE
        deltaFloor <= Long.MIN_VALUE.toDouble() -> Long.MIN_VALUE
        else -> deltaFloor.toLong()
    }
    var nextWhole = when {
        deltaWhole > 0L && current.whole > Long.MAX_VALUE - deltaWhole -> Long.MAX_VALUE
        deltaWhole < 0L && current.whole < Long.MIN_VALUE - deltaWhole -> Long.MIN_VALUE
        else -> current.whole + deltaWhole
    }
    var nextFrac = current.fraction + deltaFrac
    if (nextFrac >= 1.0) {
        nextFrac -= 1.0
        if (nextWhole < Long.MAX_VALUE) nextWhole += 1L
    } else if (nextFrac < 0.0) {
        nextFrac += 1.0
        if (nextWhole > Long.MIN_VALUE) nextWhole -= 1L
    }
    if (nextWhole < 0L) return AxisMassPosition.Zero
    val cleanFrac = if (nextFrac <= 0.0 || nextFrac >= 1.0) 0.0 else nextFrac
    val candidate = AxisMassPosition(nextWhole, cleanFrac)
    if (candidate >= maxStart) return maxStart

    if (snapDirection < 0 && candidate.whole == 0L && candidate.fraction <= ContextAxisGestureConstants.BoundarySnapEpsilon) {
        return AxisMassPosition.Zero
    }
    if (snapDirection > 0 && maxStart.minusToDouble(candidate) <= ContextAxisGestureConstants.BoundarySnapEpsilon) {
        return maxStart
    }
    return candidate
}
