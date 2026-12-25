package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val emptySidebarLocalPersistenceState: StateFlow<SidebarLocalSeed?> = MutableStateFlow(null)

/** Invocation-local requested widths, in logical columns before any renderer layout constraints. */
public data class SidebarWidthRequests(val left: Double, val right: Double)

/**
 * Host-local sidebar seed or restored state: active tool windows and optional requested widths
 * in logical columns before renderer clamping.
 *
 * When [leftColumns] and [rightColumns] are both non-null, applying this state also satisfies
 * initial viewport width initialization so a later [SidebarSettingsViewModel.initializeViewport]
 * call does not overwrite the restored widths with `columns / 4`.
 */
public data class SidebarLocalSeed(
    public val activeLeft: ToolWindowId? = null,
    public val activeRight: ToolWindowId? = null,
    public val leftColumns: Double? = null,
    public val rightColumns: Double? = null,
) {
    init {
        require(activeLeft == null || activeLeft.side == ToolWindowSide.Left) {
            "Left sidebar selection must belong to ToolWindowSide.Left, got $activeLeft."
        }
        require(activeRight == null || activeRight.side == ToolWindowSide.Right) {
            "Right sidebar selection must belong to ToolWindowSide.Right, got $activeRight."
        }
        require(leftColumns == null || (leftColumns.isFinite() && leftColumns >= 0.0)) {
            "Left sidebar width must be finite and non-negative, got $leftColumns."
        }
        require(rightColumns == null || (rightColumns.isFinite() && rightColumns >= 0.0)) {
            "Right sidebar width must be finite and non-negative, got $rightColumns."
        }
    }

    public val hasBothWidths: Boolean
        get() = leftColumns != null && rightColumns != null
}

/**
 * Exposes local content preferences and transient widths for both session sidebars.
 *
 * One application-scoped owner supplies both renderers. Its existing implementation
 * receives optional host-local seeds and application-width input directly;
 * this contract adds no factory, second state authority or duplicated preferences values.
 * Active panels and widths are host-local and never persisted to cloud settings. Render [state]
 * directly, with local focus/scroll/hover/drag and popup geometry in the renderer.
 * A collapsed/unmounted sidebar does not close its borrowed Agent or process children.
 *
 * A null selection collapses that side. TerminalSessions borrows the Agent's registry
 * and groups running and recent sessions, newest first within each group.
 * HistoryIndex borrows that Agent's existing child and acquires independent read
 * handles for each side. Both tools prompt for a selection when no Agent is selected.
 * Arrows, splitters, popup anchors and terminal-width
 * clamping are view-only concerns; they do not become persistent/spec geometry.
 */
public interface SidebarSettingsViewModel {
    /** Latest application-wide sidebar configuration; both sides borrow the same observation. */
    public val state: StateFlow<SidebarSettings>

    /** Same width preferences as [state], without its whole-column projection. */
    public val requestedWidths: StateFlow<SidebarWidthRequests>

    /**
     * Emits the latest user-committed local sidebar snapshot (panels and logical requested widths)
     * whenever the user explicitly toggles, selects, or collapses a sidebar or commits a width resize.
     *
     * Remains `null` until the first user commit. [initializeViewport] and unconditional restores never
     * update it. After a user commit, [restoreLocalState] with `onlyIfUntouched = true` refreshes the
     * snapshot from current selections and persistable widths, which may notify existing collectors.
     */
    public val localPersistenceState: StateFlow<SidebarLocalSeed?>
        get() = emptySidebarLocalPersistenceState

    /** Synchronously updates just this side's local request; never persists or performs RPC. */
    public fun resizeRequestedWidth(side: ToolWindowSide, columns: Double)

    /**
     * Captures the initial viewport width once; later resizes do not reset user sizing.
     * An explicit application-width input or restored local widths take precedence over viewport initialization.
     * @throws IllegalArgumentException when the first uncaptured viewport has negative columns.
     */
    public fun initializeViewport(columns: Int): Unit

    /**
     * Applies host-local restored sidebar selections and widths.
     *
     * Any non-null width in [seed] marks that side's initial viewport width as initialized so a
     * subsequent [initializeViewport] call does not overwrite it with `columns / 4`.
     * When [onlyIfUntouched] is `true`, selections are updated only if the user has not yet
     * toggled, selected, or collapsed a sidebar, and widths are updated only if the user has not
     * yet manually resized a sidebar (even if [initializeViewport] already populated `columns / 4`).
     */
    public fun restoreLocalState(
        seed: SidebarLocalSeed,
        onlyIfUntouched: Boolean = false,
    ): Unit

    /** Opens or closes this tool window on its own side; widths remain unchanged. */
    public suspend fun toggle(id: ToolWindowId)

    /** Selects this tool on its own side without closing it if it is already active. */
    public suspend fun select(id: ToolWindowId) {
        val current = when (id.side) {
            ToolWindowSide.Left -> state.value.activeLeft
            ToolWindowSide.Right -> state.value.activeRight
        }
        if (current != id) toggle(id)
    }

    /** Closes the tool window on this side only. */
    public suspend fun collapse(side: ToolWindowSide)

    /** Changes the left width for this frontend invocation only, clamped to the preferences minimum. */
    public suspend fun resizeLeft(columns: Int)

    /** Changes the right width for this frontend invocation only, clamped to the preferences minimum. */
    public suspend fun resizeRight(columns: Int)
}
