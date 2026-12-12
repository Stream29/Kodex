package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import kotlinx.coroutines.flow.StateFlow

/** Invocation-local requested widths, in logical columns before any renderer layout constraints. */
public data class SidebarWidthRequests(val left: Double, val right: Double)

/**
 * Exposes local content preferences and transient widths for both session sidebars.
 *
 * One application-scoped owner supplies both renderers. Its existing implementation
 * receives the real preferences/content source and application-width input directly;
 * this contract adds no factory, second state authority or duplicated preferences values.
 * Saved frontend settings provide the initial selection; active panels and widths are invocation-local. Render [state]
 * directly, with local focus/scroll/hover/drag and popup geometry in the renderer.
 * A collapsed/unmounted sidebar does not close its borrowed Agent or process children.
 *
 * None renders an empty body; TerminalSessions borrows the Agent's raw registry and
 * displays only ongoing processes sorted by session id, without deleting retained
 * completed entries. HistoryIndex borrows that Agent's existing child and acquires
 * independent read handles for each side. No selected Agent yields an empty body,
 * not another registry/loader. Arrows, splitters, popup anchors and terminal-width
 * clamping are view-only concerns; they do not become persistent/spec geometry.
 */
public interface SidebarSettingsViewModel {
    /** Latest application-wide sidebar configuration; both sides borrow the same observation. */
    public val state: StateFlow<SidebarSettings>

    /** Same width preferences as [state], without its whole-column projection. */
    public val requestedWidths: StateFlow<SidebarWidthRequests>

    /** Synchronously updates just this side's local request; never persists or performs RPC. */
    public fun resizeRequestedWidth(side: ToolWindowSide, columns: Double)

    /**
     * Captures the initial viewport width once; later resizes do not reset user sizing.
     * An explicit application-width input takes precedence over viewport initialization.
     * @throws IllegalArgumentException when the first uncaptured viewport has negative columns.
     */
    public fun initializeViewport(columns: Int): Unit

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
