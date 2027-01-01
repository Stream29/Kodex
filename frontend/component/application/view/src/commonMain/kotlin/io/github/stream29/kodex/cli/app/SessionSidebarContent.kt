package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.frontend.component.agent.contract.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationPopupState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputItem
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputPhase
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputReader
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalSessionsRetry
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.describeFrontendFailure
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexSide
import io.github.stream29.kodex.frontend.component.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

@Composable
public actual fun SessionSidebarContent(
    side: SessionSidebarSide, content: ToolWindowId?, selectedAgent: AgentViewModel?,
    renderer: SessionSidebarRenderer, onToggleExpanded: () -> Unit,
    contextInspectionRenderer: ContextInspectionRenderer?,
    overlays: ApplicationOverlayState?,
) {
    val tool = content.sharedSidebarTool ?: return
    val headerLabel = when (tool) {
        ToolWindowId.HistoryIndex -> "History Index"
        ToolWindowId.ContextInspection -> ContextInspectionUiSpec.PanelTitle
        else -> "Script Runs"
    }
    val resolvedContextRenderer = contextInspectionRenderer ?: renderer.contextInspectionRenderer
    renderer.Frame(
        side,
        header = { renderer.Header(side, headerLabel, onToggleExpanded) },
        body = {
            when {
                selectedAgent == null -> {
                    if (tool == ToolWindowId.ContextInspection) {
                        DismissContextAxisHoverForSide(overlays, side)
                    }
                    renderer.NoAgent()
                }
                tool == ToolWindowId.HistoryIndex -> renderer.Index(
                    selectedAgent.historyIndex,
                    if (side == SessionSidebarSide.Left) HistoryIndexSide.Left else HistoryIndexSide.Right,
                )
                tool == ToolWindowId.ContextInspection -> {
                    val hostEnv = LocalContextInspectionHostEnvironment.current
                    val panelHost = LocalContextInspectionPanelHost.current as? ContextInspectionPanelHostImpl
                    if (!hostEnv.canShowContent) {
                        DismissContextAxisHoverForSide(overlays, side)
                        DisposableEffect(panelHost) {
                            panelHost?.closeActiveSessionImmediately(overlays)
                            onDispose {}
                        }
                    } else if (resolvedContextRenderer != null) {
                        val agentLifecycle = selectedAgent.lifecycle.collectAsState().value
                        if (agentLifecycle == AgentLifecycleState.Open) {
                            ContextInspectionSidebarContentImpl(
                                side = side,
                                selectedAgent = selectedAgent,
                                renderer = resolvedContextRenderer,
                                overlays = overlays,
                                isPopupOpen = false,
                            )
                        } else {
                            DisposableEffect(panelHost) {
                                panelHost?.closeActiveSessionImmediately(overlays)
                                onDispose {}
                            }
                            ContextInspectionStaticStatusContent(
                                side = side,
                                status = ContextInspectionPanelStatus.AgentUnavailable,
                                renderer = resolvedContextRenderer,
                                overlays = overlays,
                                onRetry = null,
                                retryableOverride = false,
                            )
                        }
                    } else {
                        renderer.ShellStatus("Context inspection renderer unavailable.", false, null)
                    }
                }
                else -> {
                    val observation = selectedAgent.terminals.loadState
                    val loadState = key(observation) { observation.collectAsState().value }
                    when (loadState) {
                        AgentTerminalsLoadState.Loading -> renderer.ShellStatus("Loading script runs…", false, null)
                        is AgentTerminalsLoadState.Failed -> renderer.ShellStatus(
                            loadState.detail, failed = true,
                            onRetry = (observation as? TerminalSessionsRetry)?.let { retry -> { retry.retry(loadState) } },
                        )
                        AgentTerminalsLoadState.Loaded -> {
                            val entries = terminalEntries(selectedAgent)
                            if (entries.isEmpty()) renderer.ShellStatus("No script runs", false, null)
                            else renderer.Shells(entries) { row ->
                                key(ApplicationChildKey(row.terminal)) {
                                    terminalRow(side, row.terminal, row.lifecycle, renderer)
                                }
                            }
                        }
                    }
                }
            }
        },
    )
}

@Composable
public actual fun SessionSidebarContent(
    frame: ApplicationFrame,
    side: SessionSidebarSide,
    content: ToolWindowId?,
    renderer: SessionSidebarRenderer,
    onToggleExpanded: () -> Unit,
    contextInspectionRenderer: ContextInspectionRenderer?,
    overlays: ApplicationOverlayState?,
) {
    val tool = content.sharedSidebarTool ?: return
    if (tool != ToolWindowId.ContextInspection) {
        SessionSidebarContent(
            side = side,
            content = tool,
            selectedAgent = frame.selectedAgent,
            renderer = renderer,
            onToggleExpanded = onToggleExpanded,
            contextInspectionRenderer = contextInspectionRenderer,
            overlays = overlays,
        )
        return
    }
    val resolvedContextRenderer = contextInspectionRenderer ?: renderer.contextInspectionRenderer
    val hostEnv = LocalContextInspectionHostEnvironment.current
    val panelHost = LocalContextInspectionPanelHost.current as? ContextInspectionPanelHostImpl
    renderer.Frame(
        side,
        header = { renderer.Header(side, ContextInspectionUiSpec.PanelTitle, onToggleExpanded) },
        body = {
            val selectedTab = frame.navigation.selectedTab
            when {
                !hostEnv.canShowContent -> {
                    DismissContextAxisHoverForSide(overlays, side)
                    DisposableEffect(panelHost) {
                        panelHost?.closeActiveSessionImmediately(overlays)
                        onDispose {}
                    }
                }
                selectedTab == null -> {
                    DismissContextAxisHoverForSide(overlays, side)
                    DisposableEffect(panelHost) {
                        panelHost?.closeActiveSessionImmediately(overlays)
                        onDispose {}
                    }
                    renderer.NoAgent()
                }
                resolvedContextRenderer == null -> {
                    DismissContextAxisHoverForSide(overlays, side)
                    DisposableEffect(panelHost) {
                        panelHost?.closeActiveSessionImmediately(overlays)
                        onDispose {}
                    }
                    renderer.ShellStatus("Context inspection renderer unavailable.", false, null)
                }
                else -> key(ApplicationChildKey(selectedTab)) {
                    val child = frame.selectedAgent
                    val isPopupOpen = frame.popup != ApplicationPopupState.Closed
                    when (val lifecycle = frame.selectedLifecycle) {
                        is PersistedSessionLifecycleState.Failed -> {
                            DisposableEffect(panelHost) {
                                panelHost?.closeActiveSessionImmediately(overlays)
                                onDispose {}
                            }
                            ContextInspectionStaticStatusContent(
                                side = side,
                                status = ContextInspectionPanelStatus.LoadFailed,
                                renderer = resolvedContextRenderer,
                                overlays = overlays,
                                onRetry = if (lifecycle.retryable) selectedTab::retry else null,
                                retryableOverride = lifecycle.retryable,
                            )
                        }
                        PersistedSessionLifecycleState.Closed -> {
                            DisposableEffect(panelHost) {
                                panelHost?.closeActiveSessionImmediately(overlays)
                                onDispose {}
                            }
                            ContextInspectionStaticStatusContent(
                                side = side,
                                status = ContextInspectionPanelStatus.AgentUnavailable,
                                renderer = resolvedContextRenderer,
                                overlays = overlays,
                                onRetry = null,
                                retryableOverride = false,
                            )
                        }
                        PersistedSessionLifecycleState.Open -> {
                            val agentLifecycle = child?.let { agent ->
                                key(ApplicationChildKey(agent)) { agent.lifecycle.collectAsState().value }
                            }
                            if (child != null && agentLifecycle == AgentLifecycleState.Open) {
                                key(ApplicationChildKey(child)) {
                                    ContextInspectionSidebarContentImpl(
                                        side = side,
                                        selectedAgent = child,
                                        renderer = resolvedContextRenderer,
                                        overlays = overlays,
                                        isPopupOpen = isPopupOpen,
                                    )
                                }
                            } else {
                                DisposableEffect(panelHost) {
                                    panelHost?.closeActiveSessionImmediately(overlays)
                                    onDispose {}
                                }
                                ContextInspectionStaticStatusContent(
                                    side = side,
                                    status = if (child == null) {
                                        ContextInspectionPanelStatus.Loading
                                    } else {
                                        ContextInspectionPanelStatus.AgentUnavailable
                                    },
                                    renderer = resolvedContextRenderer,
                                    overlays = overlays,
                                    onRetry = null,
                                    retryableOverride = false,
                                )
                            }
                        }
                        PersistedSessionLifecycleState.Loading,
                        null,
                        -> {
                            DisposableEffect(panelHost) {
                                panelHost?.closeActiveSessionImmediately(overlays)
                                onDispose {}
                            }
                            ContextInspectionStaticStatusContent(
                                side = side,
                                status = ContextInspectionPanelStatus.Loading,
                                renderer = resolvedContextRenderer,
                                overlays = overlays,
                                onRetry = null,
                                retryableOverride = false,
                            )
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
): Unit = key(ApplicationChildKey(session)) {
    terminalRow(side, session, session.lifecycle.collectAsState().value, renderer)
}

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
                key(terminal.id, ApplicationChildKey(terminal)) {
                    SidebarTerminalEntry.Row(terminal, terminal.lifecycle.collectAsState().value)
                }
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
    key(ApplicationChildKey(session)) {
        SidebarShellHoverBody(current, session, renderer, onHoverChanged)
    }
}

@Composable
private fun SidebarShellHoverBody(
    current: SidebarShellInteraction, session: AgentTerminal, renderer: SidebarShellRenderer,
    onHoverChanged: (Boolean) -> Unit,
) {
    var visible by remember(current) { mutableStateOf(false) }
    LaunchedEffect(current) { delay(300.milliseconds); visible = true }
    if (visible) {
        val reader = remember(current) { TerminalOutputReader(session) }
        LaunchedEffect(reader) { reader.observe() }
        val preview = session.preview(session.lifecycle.collectAsState().value)
        renderer.ShellHover(current, preview, reader.state, onHoverChanged)
    }
}

@Composable
public actual fun SidebarShellMenuContent(
    opening: SidebarShellMenuOpening?, renderer: SidebarShellRenderer,
    onViewOutput: (() -> Unit)?, canAct: () -> Boolean, terminal: AgentTerminal?, onDismiss: () -> Unit,
) {
    val current = opening ?: return
    val session = terminal ?: return
    key(ApplicationChildKey(session)) {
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
}

@Composable
private fun AgentTerminal.preview(state: TerminalLifecycle): SidebarTerminalPreview =
    SidebarTerminalPreview(terminalIntentTitle(), id, environmentName.collectAsState().value, state, cwd, shell, command)

public actual fun AgentTerminal.terminalIntentTitle(): String = buildString {
    for (ch in name.ifBlank { command }) append(
        if (ch.isISOControl() || ch == '\u2028' || ch == '\u2029') ' ' else ch,
    )
}.trim().ifBlank { "Script run" }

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
    TerminalOutputPhase.Removed -> "Script run no longer registered. See History for the script result."
    TerminalOutputPhase.OutputLost -> if (hasOutput) "Output no longer retained. Showing captured output." else "Output is no longer retained."
    TerminalOutputPhase.Unavailable -> if (hasOutput) "Output temporarily unavailable. Showing captured output." else "Output temporarily unavailable. Reopen the inspector to try again."
    TerminalOutputPhase.SessionInactive -> "Session is inactive. Showing only the last captured output."
    TerminalOutputPhase.ReadFailed -> "Could not read output. Reopen the inspector to try again."
}

public actual fun terminalOutputDiagnostic(state: TerminalOutputState): String? =
    state.failure?.let(::describeFrontendFailure)
