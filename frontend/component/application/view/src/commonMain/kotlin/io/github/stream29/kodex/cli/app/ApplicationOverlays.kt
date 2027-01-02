package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.frontend.component.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationPopupState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputReader
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.*
import io.github.stream29.kodex.cli.settings.ToolWindowId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

@Composable
public actual fun rememberApplicationOverlays(
    selectedAgent: AgentViewModel?, rightBody: ToolWindowId?, popup: ApplicationPopupState,
): ApplicationOverlayState {
    val scope = rememberCoroutineScope()
    val state = remember(scope) { ApplicationOverlayStateImpl(scope) }
    LaunchedEffect(ApplicationChildKey(selectedAgent)) { state.clearSidebar() }
    LaunchedEffect(rightBody) { state.clearSide(SessionSidebarSide.Right) }
    LaunchedEffect(popup) { state.onPopupChanged(popup) }
    return state
}

internal class ApplicationOverlayStateImpl(private val scope: CoroutineScope) : ApplicationOverlayState {
    override var menu by mutableStateOf<ApplicationOverlayMenu?>(null)
        private set
    override var hover by mutableStateOf<ApplicationOverlayHover?>(null)
        private set
    private var popupHovered = false
    private var indexPopupMounted = false
    private var contextAxisPopupMounted = false
    private var popupOpen = false
    private var closeJob: Job? = null

    fun onPopupChanged(popup: ApplicationPopupState) {
        popupOpen = popup is ApplicationPopupState.Open
        if (popupOpen) clear()
    }

    override fun openMenu(opening: ApplicationOverlayMenu) {
        if (popupOpen) return
        clearHover()
        menu = opening
    }
    override fun openShellOutput(
        expected: ApplicationOverlayMenu.Shell, agent: AgentViewModel, placement: SidebarShellOutputPlacement,
    ): Boolean {
        if (popupOpen || menu !== expected || !expected.isAvailableFrom(agent)) return false
        openMenu(ApplicationOverlayMenu.ShellOutput(expected, agent, placement, returnToMenu = true))
        return true
    }

    override fun openDirectShellOutput(
        opening: ApplicationOverlayMenu.Shell, agent: AgentViewModel, placement: SidebarShellOutputPlacement,
    ): Boolean {
        if (popupOpen || !opening.isAvailableFrom(agent)) return false
        openMenu(ApplicationOverlayMenu.ShellOutput(opening, agent, placement, returnToMenu = false))
        return true
    }

    /** Returns false when the original entry is gone (no menu or row to restore). */
    override fun backFromShellOutput(expected: ApplicationOverlayMenu.ShellOutput): Boolean {
        if (menu !== expected) return false
        val original = expected.original
        if (!expected.returnToMenu) {
            dismissMenu(expected)
            return original.isAvailableFrom(expected.agent)
        }
        if (!original.isAvailableFrom(expected.agent)) {
            dismissMenu(expected)
            return false
        }
        openMenu(ApplicationOverlayMenu.Shell(original.side, SidebarShellMenuOpening(original.opening.interaction)))
        return true
    }
    override fun hoverChanged(candidate: ApplicationOverlayHover, entered: Boolean) {
        if (entered) {
            if (popupOpen || menu != null) return
            closeJob?.cancel()
            closeJob = null
            popupHovered = false
            if (!sameRow(hover, candidate)) {
                indexPopupMounted = false
                contextAxisPopupMounted = false
                hover = candidate
            }
        } else if (sameRow(hover, candidate)) {
            val current = hover ?: return
            when (current) {
                is ApplicationOverlayHover.Index -> {
                    if (!indexPopupMounted) clearHover()
                    else if (!popupHovered) closeAfterGrace(current)
                }
                is ApplicationOverlayHover.ContextAxis -> {
                    if (!contextAxisPopupMounted) clearHover()
                    else if (!popupHovered) closeAfterGrace(current)
                }
                is ApplicationOverlayHover.Shell -> closeAfterGrace(current)
            }
        }
    }
    override fun popupHoverChanged(expected: ApplicationOverlayHover, entered: Boolean) {
        if (hover !== expected) return
        if (expected is ApplicationOverlayHover.Index && (!indexPopupMounted || popupHovered == entered)) return
        if (expected is ApplicationOverlayHover.ContextAxis && (!contextAxisPopupMounted || popupHovered == entered)) return
        popupHovered = entered
        closeJob?.cancel()
        closeJob = null
        if (!entered) closeAfterGrace(expected)
    }
    override fun indexPopupMountChanged(expected: ApplicationOverlayHover.Index, mounted: Boolean) {
        if (hover !== expected) return
        if (mounted) {
            if (indexPopupMounted) return
            indexPopupMounted = true
        } else {
            if (!indexPopupMounted) return
            if (popupHovered || closeJob?.isActive == true) {
                clearHover()
            } else {
                indexPopupMounted = false
            }
        }
    }
    override fun contextAxisPopupMountChanged(expected: ApplicationOverlayHover.ContextAxis, mounted: Boolean) {
        if (hover !== expected) return
        if (mounted) {
            if (contextAxisPopupMounted) return
            contextAxisPopupMounted = true
        } else {
            if (!contextAxisPopupMounted) return
            if (popupHovered || closeJob?.isActive == true) {
                clearHover()
            } else {
                contextAxisPopupMounted = false
            }
        }
    }
    override fun dismissMenu(expected: ApplicationOverlayMenu): Boolean {
        if (menu !== expected) return false
        menu = null
        return true
    }
    override fun dismissHover(expected: ApplicationOverlayHover): Boolean {
        if (hover !== expected) return false
        clearHover()
        return true
    }
    override fun clearSide(side: SessionSidebarSide) {
        if ((menu as? ApplicationOverlayMenu.Sidebar)?.side == side) menu = null
        if (hover?.side == side) clearHover()
    }
    override fun clearSidebar() {
        if (menu is ApplicationOverlayMenu.Sidebar) menu = null
        clearHover()
    }
    override fun clear() {
        menu = null
        clearHover()
    }
    private fun clearHover() {
        closeJob?.cancel()
        closeJob = null
        hover = null
        popupHovered = false
        indexPopupMounted = false
        contextAxisPopupMounted = false
    }
    private fun closeAfterGrace(expected: ApplicationOverlayHover) {
        closeJob?.cancel()
        closeJob = scope.launch {
            delay(ContextInspectionUiSpec.HoverBridgeGraceMillis.milliseconds)
            if (hover === expected && !popupHovered) {
                clearHover()
                if (expected is ApplicationOverlayHover.ContextAxis) {
                    expected.onGraceExpired?.invoke()
                }
            }
        }
    }
}

private fun ApplicationOverlayMenu.Shell.isAvailableFrom(agent: AgentViewModel): Boolean {
    val interaction = opening.interaction
    val session = interaction.session
    return interaction.isPlaced &&
        agent.lifecycle.value == AgentLifecycleState.Open &&
        agent.terminals.terminals.value[session.id] === session
}

private fun sameRow(first: ApplicationOverlayHover?, second: ApplicationOverlayHover): Boolean =
    first != null && first.side == second.side && first.rowIdentity === second.rowIdentity &&
        (first is ApplicationOverlayHover.Shell && second is ApplicationOverlayHover.Shell ||
            first is ApplicationOverlayHover.Index && second is ApplicationOverlayHover.Index ||
            first is ApplicationOverlayHover.ContextAxis && second is ApplicationOverlayHover.ContextAxis)

@Composable
public actual fun ApplicationSidebarOverlaysContent(
    state: ApplicationOverlayState, selectedAgent: AgentViewModel?,
    shellRenderer: SidebarShellRenderer, indexRenderer: HistoryIndexRenderer,
    isSideVisible: (SessionSidebarSide) -> Boolean,
    onShellOutputFallback: () -> Unit,
    application: ApplicationViewModel?,
    focusEditedComposer: (AgentViewModel) -> Unit,
    onOperationFailure: (Throwable) -> Unit,
    contextInspectionRenderer: ContextInspectionRenderer?,
) {
    val currentAgent by rememberUpdatedState(selectedAgent)
    val currentVisibility by rememberUpdatedState(isSideVisible)
    val focus by rememberUpdatedState(focusEditedComposer)
    val report by rememberUpdatedState(onOperationFailure)
    val scope = rememberCoroutineScope()
    when (val hover = state.hover) {
        is ApplicationOverlayHover.Shell -> {
            val sessions = selectedAgent?.terminals?.terminals?.collectAsState()?.value
            val lifecycle = selectedAgent?.lifecycle?.collectAsState()?.value
            val session = hover.interaction.session
            val valid = sessions?.get(session.id) === session && hover.interaction.isPlaced &&
                isSideVisible(hover.side) && lifecycle == AgentLifecycleState.Open
            LaunchedEffect(hover, valid) { if (!valid) state.dismissHover(hover) }
            if (valid) SidebarShellHoverContent(
                hover.interaction, shellRenderer,
                { state.popupHoverChanged(hover, it) },
                terminal = session,
            )
        }
        is ApplicationOverlayHover.Index -> {
            val valid = hover.interaction.target.viewModel === selectedAgent?.historyIndex && hover.interaction.isPlaced
            LaunchedEffect(hover, valid) { if (!valid) state.dismissHover(hover) }
            if (valid) key(hover) {
                HistoryIndexHoverContent(
                    hover.interaction,
                    indexRenderer,
                    { state.popupHoverChanged(hover, it) },
                    { state.dismissHover(hover) },
                    popupMount = {
                        DisposableEffect(hover) {
                            state.indexPopupMountChanged(hover, true)
                            onDispose { state.indexPopupMountChanged(hover, false) }
                        }
                    },
                )
            }
        }
        is ApplicationOverlayHover.ContextAxis -> {
            val activeRenderer = contextInspectionRenderer
            if (activeRenderer == null) {
                LaunchedEffect(hover) { state.dismissHover(hover) }
            } else {
                key(hover) {
                    ContextInspectionHoverOverlayContent(
                        state = state,
                        hover = hover,
                        selectedAgent = selectedAgent,
                        renderer = activeRenderer,
                        isSideVisible = isSideVisible,
                    )
                }
            }
        }
        null -> Unit
    }
    when (val menu = state.menu) {
        is ApplicationOverlayMenu.Shell -> {
            val sessions = selectedAgent?.terminals?.terminals?.collectAsState()?.value
            val lifecycle = selectedAgent?.lifecycle?.collectAsState()?.value
            val session = menu.opening.interaction.session
            val valid = sessions?.get(session.id) === session && menu.opening.interaction.isPlaced &&
                isSideVisible(menu.side) && lifecycle == AgentLifecycleState.Open
            LaunchedEffect(menu, valid) { if (!valid) state.dismissMenu(menu) }
            if (valid) SidebarShellMenuContent(
                menu.opening, shellRenderer,
                onViewOutput = {
                    val agent = currentAgent
                    if (agent != null) shellRenderer.captureShellOutputPlacement(menu.opening)?.let {
                        state.openShellOutput(menu, agent, it)
                    }
                },
                canAct = {
                    val agent = currentAgent
                    state.menu === menu && currentVisibility(menu.side) && agent != null && menu.isAvailableFrom(agent)
                },
                terminal = session,
            ) { state.dismissMenu(menu) }
        }
        is ApplicationOverlayMenu.ShellOutput -> {
            val lifecycle by menu.agent.lifecycle.collectAsState()
            val terminals by menu.agent.terminals.terminals.collectAsState()
            val terminal = menu.original.opening.interaction.session
            val valid = menu.agent === selectedAgent && isSideVisible(menu.side) &&
                lifecycle == AgentLifecycleState.Open && terminals[terminal.id] === terminal
            LaunchedEffect(menu, valid) { if (!valid) state.dismissMenu(menu) }
            if (valid) key(menu) {
                val reader = remember(menu) { TerminalOutputReader(terminal) }
                LaunchedEffect(reader) { reader.observe() }
                shellRenderer.ShellOutput(menu, reader.state) {
                    if (state.menu === menu && currentAgent === menu.agent && currentVisibility(menu.side)) {
                        if (!state.backFromShellOutput(menu)) onShellOutputFallback()
                    }
                }
            }
        }
        is ApplicationOverlayMenu.Index -> {
            val agent = selectedAgent
            val tab = application?.let { currentWorkspaceNavigation(it) }?.selectedTab
            val origin = menu.opening.interaction
            val valid = agent != null && origin.target.viewModel === agent.historyIndex && origin.isPlaced && isSideVisible(menu.side)
            LaunchedEffect(menu, valid) { if (!valid) state.dismissMenu(menu) }
            if (valid) {
                val canEdit = tab != null && agent.collectCanEditBoundHistory()
                fun isCurrent(): Boolean = currentAgent === agent && currentVisibility(menu.side) && origin.isPlaced &&
                    (application == null || tab != null && application.isSelectedHistoryAgent(tab, agent))
                HistoryIndexMenuContent(
                    menu.opening, indexRenderer,
                    canEdit = canEdit,
                    admit = { state.menu === menu && isCurrent() },
                    edit = { command, target, text ->
                        if (application != null && tab != null && isCurrent() && target.isCurrent() &&
                            agent.canEditBoundHistory() && state.dismissMenu(menu)
                        ) scope.launch {
                            if (!currentVisibility(menu.side) || currentAgent !== agent ||
                                !application.isSelectedHistoryAgent(tab, agent) ||
                                !agent.canEditBoundHistory() || !target.isCurrent()
                            ) return@launch
                            try { application.editHistory(tab, agent, target.index, target.generation, command, text, focus) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Throwable) { report(failure) }
                        }
                    },
                ) { state.dismissMenu(menu) }
            }
        }
        else -> Unit
    }
}
