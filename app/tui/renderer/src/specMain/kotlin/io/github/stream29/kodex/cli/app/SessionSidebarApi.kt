@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTerminal
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor
import io.github.stream29.kodex.app.tui.renderer.historyindex.HistoryIndexInteractionRequest
import io.github.stream29.kodex.app.tui.renderer.historyindex.HistoryIndexMenuRequest
import io.github.stream29.kodex.cli.settings.ToolWindowId

public const val SessionSidebarCollapsedButtonColumns: Int = 3
public const val SessionSidebarCollapsedButtonRows: Int = 1
public const val SessionSidebarSplitterColumns: Int = 1

/** Renderer request retains the exact process handle, not a process-id lookup on another Agent. */
public data class ShellSessionMenuRequest(
    public val session: AgentTerminal,
    public val anchor: TuiPopupAnchor,
    public val clickPosition: IntOffset?,
)

@Stable
public expect class ShellSessionInteractionRequest(
    side: SessionSidebarSide,
    session: AgentTerminal,
    anchor: TuiPopupAnchor,
) {
    public val side: SessionSidebarSide
    public val session: AgentTerminal
    public val anchor: TuiPopupAnchor
}

public data class SessionSidebarColumns(
    public val left: Int,
    public val content: Int,
    public val right: Int,
)

/** Owns the active pointer gesture's synchronous cancellation, without taking keyboard focus. */
@Stable
public expect class SessionSidebarResizeHandle() {
    /** Clears the active gesture and invokes its cancellation callback before returning. */
    public fun cancel(): Boolean
}

/**
 * Renders one independently configured side, borrowing its exact Agent and children.
 * @param content Null means no shared body; the outer frame and any override still render.
 * @param selectedAgent Null shows a selection prompt for shared tools.
 * @param bodyOverride Null delegates to the shared body; otherwise this takes precedence.
 */
@Composable
public expect fun SessionSidebar(
    side: SessionSidebarSide,
    content: ToolWindowId?,
    selectedAgent: AgentViewModel?,
    columns: Int,
    rows: Int,
    onHoverChanged: ((Boolean) -> Unit)? = null,
    onToggleExpanded: () -> Unit,
    onOpenShellSessionMenu: (ShellSessionMenuRequest) -> Unit,
    onOpenShellSessionOutput: (ShellSessionMenuRequest) -> Unit = {},
    onShellSessionHoverChanged: (ShellSessionInteractionRequest, Boolean) -> Unit = { _, _ -> },
    onHistoryIndexHoverChanged: (HistoryIndexInteractionRequest, Boolean) -> Unit = { _, _ -> },
    onOpenHistoryIndexMenu: (HistoryIndexMenuRequest) -> Unit = {},
    resizable: Boolean = true,
    onResizeStart: (Int) -> Unit = {},
    onResize: (Int) -> Unit = {},
    onResizeEnd: (Int) -> Unit = {},
    bodyOverride: (@Composable (Int, Int) -> Unit)? = null,
    resizeHandle: SessionSidebarResizeHandle? = null,
    canResizeNow: () -> Boolean = { true },
    onResizeCancel: () -> Unit = {},
    applicationFrame: ApplicationFrame? = null,
    contextInspectionRenderer: ContextInspectionRenderer? = null,
    overlays: ApplicationOverlayState? = null,
): Unit

/**
 * Hosts a sidebar body beside its resize splitter. [content] receives the body width.
 * [canResizeNow] is read at pointer dispatch, including captured input before the next layout.
 * [onResizeCancel] must discard any preview and never persist it.
 */
@Composable
public expect fun SessionSidebarFrame(
    side: SessionSidebarSide,
    columns: Int,
    rows: Int,
    modifier: Modifier = Modifier,
    resizable: Boolean = true,
    onResizeStart: (Int) -> Unit = {},
    onResize: (Int) -> Unit = {},
    onResizeEnd: (Int) -> Unit = {},
    resizeHandle: SessionSidebarResizeHandle? = null,
    canResizeNow: () -> Boolean = { true },
    onResizeCancel: () -> Unit = {},
    content: @Composable (Int) -> Unit,
): Unit

public expect fun clampSessionSidebarResize(
    columns: Int,
    oppositeColumns: Int,
    requestedColumns: Int,
): Int?

public expect fun resolveSessionSidebarColumns(
    columns: Int,
    leftColumns: Int,
    rightColumns: Int,
): SessionSidebarColumns
