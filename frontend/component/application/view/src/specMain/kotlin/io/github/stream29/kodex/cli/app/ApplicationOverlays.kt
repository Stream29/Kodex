package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationPopupState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.*
import io.github.stream29.kodex.cli.settings.ToolWindowId

/** One fresh root menu opening; placement and child handles are borrowed, not command authority. */
public sealed interface ApplicationOverlayMenu {
    public class Tab(public val opening: ApplicationTabMenuTarget) : ApplicationOverlayMenu
    public class History(public val opening: ApplicationHistoryMenuOpening) : ApplicationOverlayMenu
    public class StreamingHistory(public val opening: ApplicationStreamingHistoryMenuOpening) : ApplicationOverlayMenu
    public sealed interface Sidebar : ApplicationOverlayMenu { public val side: SessionSidebarSide }
    public class Shell(
        override val side: SessionSidebarSide, public val opening: SidebarShellMenuOpening,
    ) : Sidebar
    public class ShellOutput internal constructor(
        public val original: Shell,
        public val agent: AgentViewModel,
        public val placement: SidebarShellOutputPlacement,
        public val returnToMenu: Boolean = true,
    ) : Sidebar {
        override val side: SessionSidebarSide get() = original.side
    }
    public class Index(
        override val side: SessionSidebarSide, public val opening: HistoryIndexMenuOpening,
    ) : Sidebar
}

/** A row identity is renderer-local; repeated events from it retain the same detail-read lifetime. */
public sealed interface ApplicationOverlayHover {
    public val side: SessionSidebarSide
    public val rowIdentity: Any
    public class Shell(
        override val side: SessionSidebarSide,
        public val interaction: SidebarShellInteraction,
        override val rowIdentity: Any = interaction,
    ) : ApplicationOverlayHover
    public class Index(
        override val side: SessionSidebarSide,
        public val interaction: HistoryIndexInteraction,
        override val rowIdentity: Any = interaction,
    ) : ApplicationOverlayHover
    public class ContextAxis(
        override val side: SessionSidebarSide,
        public val interaction: ContextInspectionHoverInteraction,
        public val binding: ContextInspectionHoverBinding,
        override val rowIdentity: Any = interaction,
        public val onGraceExpired: (() -> Unit)? = null,
    ) : ApplicationOverlayHover
}

/**
 * Renderer-only menu/hover arbitration. Opening any menu clears hover and blocks new row hover.
 * An open application popup clears and blocks both surfaces.
 * Shell row exit waits 180ms; entering the matching popup cancels that wait. Index and ContextAxis
 * exit clears immediately before popup content mounts, and waits 180ms only once mounted.
 * Old exits, timers, popup events and dismissals cannot affect a replacement opening.
 * No operation closes a borrowed child.
 */
public interface ApplicationOverlayState {
    public val menu: ApplicationOverlayMenu?
    public val hover: ApplicationOverlayHover?
    public fun openMenu(opening: ApplicationOverlayMenu): Unit
    public fun openShellOutput(
        expected: ApplicationOverlayMenu.Shell, agent: AgentViewModel, placement: SidebarShellOutputPlacement,
    ): Boolean
    public fun openDirectShellOutput(
        opening: ApplicationOverlayMenu.Shell, agent: AgentViewModel, placement: SidebarShellOutputPlacement,
    ): Boolean
    public fun backFromShellOutput(expected: ApplicationOverlayMenu.ShellOutput): Boolean
    public fun hoverChanged(candidate: ApplicationOverlayHover, entered: Boolean): Unit
    public fun popupHoverChanged(expected: ApplicationOverlayHover, entered: Boolean): Unit
    /** Reports composition mount/unmount for the current Index hover popup instance only. */
    public fun indexPopupMountChanged(expected: ApplicationOverlayHover.Index, mounted: Boolean): Unit
    /** Reports composition mount/unmount for the current ContextAxis hover popup instance only. */
    public fun contextAxisPopupMountChanged(expected: ApplicationOverlayHover.ContextAxis, mounted: Boolean): Unit
    public fun dismissMenu(expected: ApplicationOverlayMenu): Boolean
    public fun dismissHover(expected: ApplicationOverlayHover): Boolean
    public fun clearSide(side: SessionSidebarSide): Unit
    public fun clearSidebar(): Unit
    public fun clear(): Unit
}

/**
 * Context changes clear sidebar overlays; an Application popup additionally clears all root menus.
 * @param selectedAgent Null when no Agent is selected.
 * @param rightBody Null when the right side has no shared body, even if another tool is open.
 */
@Composable
public expect fun rememberApplicationOverlays(
    selectedAgent: AgentViewModel?, rightBody: ToolWindowId?, popup: ApplicationPopupState,
): ApplicationOverlayState

/** Filters exact selected children before delegating existing Shell/Index/ContextAxis content and read lifetimes. */
@Composable
public expect fun ApplicationSidebarOverlaysContent(
    state: ApplicationOverlayState, selectedAgent: AgentViewModel?,
    shellRenderer: SidebarShellRenderer, indexRenderer: HistoryIndexRenderer,
    isSideVisible: (SessionSidebarSide) -> Boolean = { true },
    onShellOutputFallback: () -> Unit = {},
    application: ApplicationViewModel? = null,
    focusEditedComposer: (AgentViewModel) -> Unit = {},
    onOperationFailure: (Throwable) -> Unit = { throw it },
    contextInspectionRenderer: ContextInspectionRenderer? = null,
): Unit
