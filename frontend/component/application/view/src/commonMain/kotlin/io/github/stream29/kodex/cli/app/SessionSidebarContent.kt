package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.frontend.component.agent.contract.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputItem
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputPhase
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputReader
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalSessionsRetry
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.describeFrontendFailure
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexSide
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

@Composable
public actual fun SessionSidebarContent(
    side: SessionSidebarSide, content: ToolWindowId?, selectedAgent: AgentViewModel?,
    renderer: SessionSidebarRenderer, onToggleExpanded: () -> Unit,
) {
    val tool = content.sharedSidebarTool ?: return
    val history = tool == ToolWindowId.HistoryIndex
    renderer.Frame(
        side,
        header = { renderer.Header(side, if (history) "History Index" else "Terminal sessions", onToggleExpanded) },
        body = {
            when {
                selectedAgent == null -> renderer.NoAgent()
                history -> renderer.Index(
                    selectedAgent.historyIndex, if (side == SessionSidebarSide.Left) HistoryIndexSide.Left else HistoryIndexSide.Right,
                )
                else -> {
                    val observation = selectedAgent.terminals.loadState
                    val loadState = key(observation) { observation.collectAsState().value }
                    when (loadState) {
                        AgentTerminalsLoadState.Loading -> renderer.ShellStatus("Loading terminal sessions…", false, null)
                        is AgentTerminalsLoadState.Failed -> renderer.ShellStatus(
                            loadState.detail, failed = true,
                            onRetry = (observation as? TerminalSessionsRetry)?.let { retry -> { retry.retry(loadState) } },
                        )
                        AgentTerminalsLoadState.Loaded -> {
                            val entries = terminalEntries(selectedAgent)
                            if (entries.isEmpty()) renderer.ShellStatus("No terminal sessions", false, null)
                            else renderer.Shells(entries) { row ->
                                terminalRow(side, row.terminal, row.lifecycle, renderer)
                            }
                        }
                    }
                }
            }
        },
    )
}

@Composable
public actual fun ShellSessionSidebarContent(
    side: SessionSidebarSide, session: AgentTerminal, renderer: SidebarShellRenderer,
): Unit = terminalRow(side, session, session.lifecycle.collectAsState().value, renderer)

@Composable
private fun terminalRow(
    side: SessionSidebarSide, session: AgentTerminal, lifecycle: TerminalLifecycle, renderer: SidebarShellRenderer,
) {
    val interaction = renderer.rememberShellInteraction(side, session)
    DisposableEffect(interaction) { onDispose { interaction.emitHover(false) } }
    renderer.ShellRow(
        interaction, session.preview(lifecycle),
        interaction::emitHover, interaction::emitOpenOutput, interaction::emitMenu,
    )
}

@Composable
private fun terminalEntries(agent: AgentViewModel): List<SidebarTerminalEntry> {
    return key(agent) {
        val sessions = agent.terminals.terminals.collectAsState().value
        val rows = sessions.values.sortedWith(compareByDescending<AgentTerminal> { it.createdAt }.thenBy { it.id.value })
            .map { terminal ->
                key(terminal.id) { SidebarTerminalEntry.Row(terminal, terminal.lifecycle.collectAsState().value) }
            }
        val (running, recent) = rows.partition { it.lifecycle == TerminalLifecycle.Running }
        buildList {
            if (running.isNotEmpty()) { add(SidebarTerminalEntry.Section.Running); addAll(running) }
            if (recent.isNotEmpty()) { add(SidebarTerminalEntry.Section.Recent); addAll(recent) }
        }
    }
}

@Composable
public actual fun SidebarShellHoverContent(
    interaction: SidebarShellInteraction?, renderer: SidebarShellRenderer,
    onHoverChanged: (Boolean) -> Unit,
    terminal: AgentTerminal?,
) {
    val current = interaction ?: return
    if (!current.isPlaced || !renderer.canShowHover) return
    val session = terminal ?: return
    var visible by remember(current) { mutableStateOf(false) }
    LaunchedEffect(current) { delay(300.milliseconds); visible = true }
    if (!visible) return

    val reader = remember(current) { TerminalOutputReader(session) }
    LaunchedEffect(reader) { reader.observe() }
    val preview = session.preview(session.lifecycle.collectAsState().value)
    renderer.ShellHover(current, preview, reader.state, onHoverChanged)
}

@Composable
public actual fun SidebarShellMenuContent(
    opening: SidebarShellMenuOpening?, renderer: SidebarShellRenderer,
    onViewOutput: (() -> Unit)?, canAct: () -> Boolean, terminal: AgentTerminal?, onDismiss: () -> Unit,
) {
    val current = opening ?: return
    val session = terminal ?: return
    val lifecycle by session.lifecycle.collectAsState()
    fun canUseMenu(): Boolean = canAct() && current.interaction.isPlaced
    renderer.ShellMenu(
        current, session.preview(lifecycle), onDismiss,
        onKill = if (lifecycle == TerminalLifecycle.Running) {
            { if (canUseMenu() && session.lifecycle.value == TerminalLifecycle.Running) { onDismiss(); session.kill() } }
        } else null,
        onViewOutput = onViewOutput?.let { open -> { if (canUseMenu()) open() } },
    )
}

private fun AgentTerminal.preview(state: TerminalLifecycle): SidebarTerminalPreview =
    SidebarTerminalPreview(terminalIntentTitle(), id, environmentName, state, cwd, shell, command)

public actual fun AgentTerminal.terminalIntentTitle(): String = buildString {
    for (ch in name.ifBlank { command }) append(
        if (ch.isISOControl() || ch == '\u2028' || ch == '\u2029') ' ' else ch,
    )
}.trim().ifBlank { "Terminal" }

public actual fun TerminalLifecycle.sidebarStatusLabel(): String = when (this) {
    TerminalLifecycle.Running -> "running"
    is TerminalLifecycle.Exited -> "exit $exitCode"
    TerminalLifecycle.Killed -> "killed"
}

public actual fun terminalOutputItemLabel(item: TerminalOutputItem): String = when (item) {
    is TerminalOutputItem.Text -> item.text
    is TerminalOutputItem.BackendOmission -> "… ${item.bytes} bytes omitted by backend …"
    is TerminalOutputItem.WindowEviction -> "… ${item.items} earlier items removed from this view …"
}

public actual fun terminalOutputStatus(phase: TerminalOutputPhase, hasOutput: Boolean): String = when (phase) {
    TerminalOutputPhase.Reading -> if (hasOutput) "" else "Waiting for output…"
    is TerminalOutputPhase.Complete -> if (hasOutput) "Exit code ${phase.exitCode}" else "Exit code ${phase.exitCode} (no output)"
    TerminalOutputPhase.Killed -> if (hasOutput) "Killed" else "Killed (no output)"
    TerminalOutputPhase.Removed -> "Terminal no longer registered. See History for the command result."
    TerminalOutputPhase.OutputLost -> if (hasOutput) "Output no longer retained. Showing captured output." else "Output is no longer retained."
    TerminalOutputPhase.Unavailable -> if (hasOutput) "Output temporarily unavailable. Showing captured output." else "Output temporarily unavailable. Reopen the inspector to try again."
    TerminalOutputPhase.SessionInactive -> "Session is inactive. Showing only the last captured output."
    TerminalOutputPhase.ReadFailed -> "Could not read output. Reopen the inspector to try again."
}

public actual fun terminalOutputDiagnostic(state: TerminalOutputState): String? =
    state.failure?.let(::describeFrontendFailure)
