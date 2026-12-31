package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.agent.contract.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputItem
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputPhase
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputState
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexSide
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.publicScriptEventId
import io.github.stream29.kodex.tool.spawnterminal.terminalExitedEventId
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import kotlinx.coroutines.flow.StateFlow

/** Placement only; character/pixel sizes remain renderer-local. */
public enum class SessionSidebarSide { Left, Right }

/**
 * @receiver The selected tool, or null when collapsed.
 * @return The tool itself, or null when there is no shared body, including independently rendered tools.
 */
public inline val ToolWindowId?.sharedSidebarTool: ToolWindowId?
    get() = when (this) {
        ToolWindowId.HistoryIndex,
        ToolWindowId.ContextInspection,
        ToolWindowId.TerminalSessions,
        -> this
        else -> null
    }

/** Captures a terminal and its renderer-owned placement. */
public interface SidebarShellInteraction {
    public val session: AgentTerminal
    public val isPlaced: Boolean
}

public interface SidebarShellRowInteraction : SidebarShellInteraction {
    public fun emitHover(hovered: Boolean)
    public fun emitOpenOutput()
    public fun emitMenu()
}

public class SidebarShellMenuOpening(public val interaction: SidebarShellInteraction)

/** Metadata and command captured from the exact Terminal registration. */
public class SidebarTerminalPreview(
    public val title: String,
    public val id: ScriptRunRef,
    public val environmentName: String,
    public val lifecycle: TerminalLifecycle,
    public val workdir: String,
    public val shell: String?,
    public val command: String,
) {
    public val exitedEventId: String = publicScriptEventId(terminalExitedEventId(id))

    public val metadataLines: List<String> = buildList {
        add("Run: ${id.value}")
        add("Exit event: $exitedEventId")
        add("Environment: $environmentName")
        add("Status: ${lifecycle.sidebarStatusLabel()}")
        add("Workdir: $workdir")
        if (!shell.isNullOrBlank()) add("Interpreter: $shell")
    }
}

public expect fun TerminalLifecycle.sidebarStatusLabel(): String

/** A single keyed list keeps a terminal row mounted when it moves between sections. */
public sealed interface SidebarTerminalEntry {
    public val key: String

    public enum class Section(public val title: String) : SidebarTerminalEntry {
        Running("Running"), Recent("Recent");

        override val key: String get() = "section:$name"
    }

    public data class Row(public val terminal: AgentTerminal, public val lifecycle: TerminalLifecycle) : SidebarTerminalEntry {
        override val key: String get() = "terminal:${terminal.id.value}"
    }
}

/** Renderer-owned placement captured at the menu-to-output transition. */
public interface SidebarShellOutputPlacement

public interface SidebarShellRenderer {
    public val canShowHover: Boolean
    @Composable public fun rememberShellInteraction(side: SessionSidebarSide, session: AgentTerminal): SidebarShellRowInteraction
    @Composable public fun ShellRow(
        interaction: SidebarShellRowInteraction, preview: SidebarTerminalPreview,
        onHoverChanged: (Boolean) -> Unit, onOpenOutput: () -> Unit, onOpenMenu: () -> Unit,
    )
    /** Renders the preview; the shared composition owns the output read lifetime. */
    @Composable public fun ShellHover(
        interaction: SidebarShellInteraction, preview: SidebarTerminalPreview,
        output: StateFlow<TerminalOutputState>, onHoverChanged: (Boolean) -> Unit,
    )
    /** View Output replaces the menu; when available, Kill dismisses before terminating. */
    @Composable public fun ShellMenu(
        opening: SidebarShellMenuOpening, preview: SidebarTerminalPreview, onDismiss: () -> Unit,
        onKill: (() -> Unit)?, onViewOutput: (() -> Unit)?,
    )
    public fun captureShellOutputPlacement(opening: SidebarShellMenuOpening): SidebarShellOutputPlacement?
    @Composable public fun ShellOutput(
        opening: ApplicationOverlayMenu.ShellOutput, output: StateFlow<TerminalOutputState>, onBack: () -> Unit,
    )
}

public interface SessionSidebarRenderer : SidebarShellRenderer {
    /** Optional Context Inspection renderer attached directly to this sidebar renderer. */
    public val contextInspectionRenderer: ContextInspectionRenderer?
        get() = null

    @Composable public fun Frame(side: SessionSidebarSide, header: @Composable () -> Unit, body: @Composable () -> Unit)
    @Composable public fun Header(side: SessionSidebarSide, label: String, onToggleExpanded: () -> Unit)
    @Composable public fun NoAgent()
    @Composable public fun Shells(
        entries: List<SidebarTerminalEntry>, row: @Composable (SidebarTerminalEntry.Row) -> Unit,
    )
    /** @param onRetry Null when the observed source offers no retry for this status. */
    @Composable public fun ShellStatus(message: String, failed: Boolean, onRetry: (() -> Unit)?)
    @Composable public fun Index(viewModel: HistoryIndexViewModel, side: HistoryIndexSide)
}

/**
 * @param content Null or a tool without a shared body skips the entire frame.
 * @param selectedAgent Null shows the renderer's selection prompt inside a shared frame.
 */
@Composable
public expect fun SessionSidebarContent(
    side: SessionSidebarSide, content: ToolWindowId?, selectedAgent: AgentViewModel?,
    renderer: SessionSidebarRenderer, onToggleExpanded: () -> Unit,
    contextInspectionRenderer: ContextInspectionRenderer? = null,
    overlays: ApplicationOverlayState? = null,
)

/**
 * Reuses [frame]'s exact selected-tab and persisted-child lifecycle across shared sidebar tools
 * (`HistoryIndex`, `ContextInspection`, `TerminalSessions`) without inventing parallel bindings.
 */
@Composable
public expect fun SessionSidebarContent(
    frame: ApplicationFrame,
    side: SessionSidebarSide,
    content: ToolWindowId?,
    renderer: SessionSidebarRenderer,
    onToggleExpanded: () -> Unit,
    contextInspectionRenderer: ContextInspectionRenderer? = null,
    overlays: ApplicationOverlayState? = null,
)

@Composable
public expect fun ShellSessionSidebarContent(
    side: SessionSidebarSide, session: AgentTerminal, renderer: SidebarShellRenderer,
)

/** Output is observed only while the delayed preview is mounted. */
@Composable
public expect fun SidebarShellHoverContent(
    interaction: SidebarShellInteraction?, renderer: SidebarShellRenderer,
    onHoverChanged: (Boolean) -> Unit,
    terminal: AgentTerminal? = interaction?.session,
)

@Composable
public expect fun SidebarShellMenuContent(
    opening: SidebarShellMenuOpening?, renderer: SidebarShellRenderer,
    onViewOutput: (() -> Unit)? = null, canAct: () -> Boolean = { true },
    terminal: AgentTerminal? = opening?.interaction?.session, onDismiss: () -> Unit,
)

/** Title from this exact registration; never resolves a process by caption or numeric ID. */
public expect fun AgentTerminal.terminalIntentTitle(): String

public expect fun terminalOutputItemLabel(item: TerminalOutputItem): String
public expect fun terminalOutputStatus(phase: TerminalOutputPhase, hasOutput: Boolean): String
public expect fun terminalOutputDiagnostic(state: TerminalOutputState): String?
