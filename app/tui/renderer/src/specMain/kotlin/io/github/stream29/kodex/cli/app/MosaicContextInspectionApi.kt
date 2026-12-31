@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.unit.IntSize
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchorBounds
import io.github.stream29.kodex.app.tui.components.rememberTuiPopupAnchor

/**
 * Tracks whether the live terminal has reported an actual unmodified pointer motion event
 * (`MouseEvent.Type.Motion` with `MouseEvent.Button.None`).
 *
 * Terminals that do not report pointer motion remain in structure-only mode without simulated
 * hover or keyboard body-reading alternatives.
 */
@Stable
public expect class TuiPointerMotionCapability() {
    public val hasObservedRealMotion: Boolean
    public fun recordPointerEvent(type: MouseEvent.Type, button: MouseEvent.Button): Unit
    public fun reset(): Unit
}

/** Host-provided terminal pointer-motion capability observed across the active TUI session. */
public expect val LocalTuiPointerMotionCapability: ProvidableCompositionLocal<TuiPointerMotionCapability?>

@Composable
public expect fun rememberTuiPointerMotionCapability(): TuiPointerMotionCapability

/** Captures the live terminal anchor and target for a Context Inspection hover popup. */
@Stable
public expect class ContextInspectionInteractionRequest(
    side: SessionSidebarSide,
    target: ContextAxisHoverTargetState,
    anchor: TuiPopupAnchor,
) {
    public val side: SessionSidebarSide
    public val target: ContextAxisHoverTargetState
    public val anchor: TuiPopupAnchor
}

/**
 * Evaluated left-of-axis terminal popup geometry enforcing the 1-column gap and minimum `24x4`
 * bounds without flipping right or overlapping the axis.
 */
@Immutable
public data class ContextInspectionTuiPopupMetrics(
    public val availableLeftColumns: Int,
    public val availableRows: Int,
    public val width: Int,
    public val height: Int,
    public val hasSufficientSpace: Boolean,
)

public expect fun resolveContextInspectionTuiPopupMetrics(
    anchorBounds: TuiPopupAnchorBounds,
    surfaceSize: IntSize,
    maxContentColumns: Int,
    maxContentRows: Int,
): ContextInspectionTuiPopupMetrics

/** Converts a TUI [ContextInspectionInteractionRequest] into a shared [ContextInspectionHoverInteraction]. */
public expect fun mosaicContextInspectionHover(
    request: ContextInspectionInteractionRequest,
): ContextInspectionHoverInteraction

/** Creates a TUI [ContextInspectionRenderer] for right-sidebar panel rendering inside Mosaic. */
@Composable
public expect fun rememberMosaicContextInspectionRenderer(
    columns: Int,
    rows: Int,
    side: SessionSidebarSide = SessionSidebarSide.Right,
    pointerCapability: TuiPointerMotionCapability? = null,
    axisAnchor: TuiPopupAnchor = rememberTuiPopupAnchor(),
    popupBudgetColumns: Int = Int.MAX_VALUE,
    popupBudgetRows: Int = Int.MAX_VALUE,
): ContextInspectionRenderer

/** Creates a TUI [ContextInspectionRenderer] bound to the enclosing `TuiPopupHost` [BoxScope] for hover overlays. */
@Composable
public expect fun BoxScope.rememberMosaicContextInspectionOverlayRenderer(
    contentColumns: Int,
    contentRows: Int,
    pointerCapability: TuiPointerMotionCapability? = null,
    fallbackAxisAnchor: TuiPopupAnchor? = null,
): ContextInspectionRenderer
