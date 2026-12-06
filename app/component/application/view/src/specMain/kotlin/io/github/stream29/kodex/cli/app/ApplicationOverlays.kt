package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuPlacement
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.cli.historyindex.*
import io.github.stream29.kodex.cli.settings.SidebarContent

/** One menu opening tied to the exact ACP child and its rendered origin. */
public class ApplicationAcpTabMenuTarget(
    public val target: AcpSessionTabViewModel,
    public val label: String,
    public val placement: SessionTabMenuPlacement,
)

/** One fresh root menu opening; placement and child handles are borrowed, not command authority. */
public sealed interface ApplicationOverlayMenu {
    public class Tab(public val opening: ApplicationTabMenuTarget) : ApplicationOverlayMenu
    public class AcpTab(public val opening: ApplicationAcpTabMenuTarget) : ApplicationOverlayMenu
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
}

/**
 * Renderer-only menu/hover arbitration. Opening any menu clears hover and blocks new row hover.
 * An open application popup clears and blocks both surfaces.
 * Row exit waits 180ms; entering the matching popup cancels that wait. Old exits, timers and
 * dismissals cannot clear a replacement opening. No operation closes a borrowed child.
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
    public fun dismissMenu(expected: ApplicationOverlayMenu): Boolean
    public fun dismissHover(expected: ApplicationOverlayHover): Boolean
    public fun clearSide(side: SessionSidebarSide): Unit
    public fun clearSidebar(): Unit
    public fun clear(): Unit
}

/** Context changes clear sidebar overlays; an Application popup additionally clears all root menus. */
@Composable
public expect fun rememberApplicationOverlays(
    selectedAgent: AgentViewModel?, left: SidebarContent, right: SidebarContent, popup: ApplicationPopupState,
): ApplicationOverlayState

/** Filters exact selected children before delegating existing Shell/Index content and read lifetimes. */
@Composable
public expect fun ApplicationSidebarOverlaysContent(
    state: ApplicationOverlayState, selectedAgent: AgentViewModel?,
    shellRenderer: SidebarShellRenderer, indexRenderer: HistoryIndexRenderer,
    isSideVisible: (SessionSidebarSide) -> Boolean = { true },
    onShellOutputFallback: () -> Unit = {},
    application: ApplicationViewModel? = null,
    focusEditedComposer: (AgentViewModel) -> Unit = {},
    onOperationFailure: (Throwable) -> Unit = { throw it },
): Unit
