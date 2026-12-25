package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.frontend.component.widgets.ui.canDelete
import io.github.stream29.kodex.app.sessioncatalog.contract.isCompletedAgentTab
import io.github.stream29.kodex.app.sessioncatalog.contract.role
import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationPopupState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ArchiveAndCloseFailureReporter
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.frontend.component.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
public actual fun ApplicationMenusContent(
    viewModel: ApplicationViewModel,
    navigation: ApplicationNavigationState,
    selectedAgent: AgentViewModel?,
    overlays: ApplicationOverlayState,
    renderer: ApplicationMenuRenderer,
    focusEditedComposer: (AgentViewModel) -> Unit,
    onOperationFailure: (Throwable) -> Unit,
    onCopyText: ((text: String) -> Unit)?,
) {
    val scope = rememberCoroutineScope()
    val currentAgent by rememberUpdatedState(selectedAgent)
    val focus by rememberUpdatedState(focusEditedComposer)
    val report by rememberUpdatedState(onOperationFailure)
    val copy by rememberUpdatedState(onCopyText)
    val tabOpening = (overlays.menu as? ApplicationOverlayMenu.Tab)?.opening
    val historyOpening = (overlays.menu as? ApplicationOverlayMenu.History)?.opening
    fun admitTab(expected: ApplicationTabMenuTarget): Boolean {
        val current = overlays.menu as? ApplicationOverlayMenu.Tab
        return if (current?.opening === expected) overlays.dismissMenu(current) else false
    }
    fun admitHistory(expected: ApplicationHistoryMenuOpening): Boolean {
        val current = overlays.menu as? ApplicationOverlayMenu.History
        return if (current?.opening === expected) overlays.dismissMenu(current) else false
    }
    fun consumeTab(request: ApplicationTabMenuTarget): Boolean =
        renderer.isTabPlaced(request.placement) &&
            viewModel.navigation.value.tabs.any { it === request.target } && admitTab(request)
    fun isCurrentHistory(request: ApplicationHistoryMenuOpening): Boolean {
        val agent = request.agent
        return currentAgent === agent && viewModel.isSelectedHistoryAgent(request.tab, agent) && agent.canEditBoundHistory() &&
            agent.history.historyItems.value.generation == request.generation &&
            agent.history.contains(request.generation, request.storageIndex)
    }
    fun consumeHistory(request: ApplicationHistoryMenuOpening): Boolean =
        renderer.isHistoryPlaced(request.placement) && isCurrentHistory(request) && admitHistory(request)
    fun command(archiveAndClose: Boolean = false, block: suspend () -> Unit) {
        scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) {
                val reporter = report
                if (archiveAndClose && reporter is ArchiveAndCloseFailureReporter) {
                    reporter.reportArchiveAndCloseFailure(failure)
                } else reporter(failure)
            }
        }
    }
    fun AgentTabViewModel.summary() = viewModel.summaries.value[agentId]
    fun tabCommand(
        request: ApplicationTabMenuTarget, archiveAndClose: Boolean = false, block: suspend (AgentTabViewModel) -> Unit,
    ) {
        val tab = request.target
        val binding = tab.agent.value ?: return
        val role = tab.summary()?.role ?: return
        if (role == AgentTabRole.Resolving || !consumeTab(request)) return
        command(archiveAndClose) {
            if (viewModel.navigation.value.tabs.any { it === tab } && tab.summary()?.role == role &&
                tab.lifecycle.value == PersistedSessionLifecycleState.Open && tab.agent.value === binding &&
                binding.lifecycle.value == AgentLifecycleState.Open
            ) block(tab)
        }
    }
    val reader = LocalAgentSummaryReader.current
    val openingIndex = tabOpening?.let { opening -> navigation.tabs.indexOfFirst { it === opening.target } } ?: -1
    val closeOthersEnabled = openingIndex >= 0 && navigation.tabs.size > 1
    val closeCompletedEnabled = openingIndex >= 0 &&
        navigation.tabs.any { tab -> reader.readSummary(tab.agentId).isCompletedAgentTab }
    ApplicationTabMenuContent(
        opening = tabOpening,
        targetIsOpen = openingIndex >= 0,
        renderer = renderer,
        onDismiss = { admitTab(it) },
        onClose = { request -> if (consumeTab(request)) command { viewModel.closeTab(request.target) } },
        onResume = { request ->
            tabCommand(request) { tab ->
                if (tab.summary().canResumeFromTab(tab.agent.value?.turnState?.value)) {
                    viewModel.resumeAgent(tab)
                }
            }
        },
        onRename = { request ->
            tabCommand(request) { tab -> if (tab.summary()?.role == AgentTabRole.Root) viewModel.openRename(tab.agentId, tab) }
        },
        onDelete = { request ->
            tabCommand(request) { tab ->
                if (tab.summary()?.role == AgentTabRole.Root && viewModel.canDeleteOpenRoot(tab.agentId)) {
                    viewModel.openDelete(tab.agentId, tab)
                }
            }
        },
        deleteEnabled = tabOpening != null && reader.canDelete(tabOpening.target.agentId),
        onCopyText = onCopyText?.let {
            { request, text -> copy?.let { clipboard -> if (consumeTab(request)) clipboard(text) } }
        },
        onSetArchived = { request, archived ->
            tabCommand(request) { tab ->
                if (tab.summary()?.role != AgentTabRole.Root) return@tabCommand
                val live = tab.summary()?.lifecycle?.value
                if (archived && live == SessionLifecycle.Active) viewModel.archiveSession(tab, closeTab = false)
                else if (!archived && live?.isArchived == true) viewModel.unarchiveSession(tab)
            }
        },
        onArchiveAndClose = { request ->
            tabCommand(request, archiveAndClose = true) { tab ->
                if (tab.summary()?.role == AgentTabRole.Root && tab.summary()?.lifecycle?.value == SessionLifecycle.Active) {
                    viewModel.archiveSession(tab, closeTab = true)
                }
            }
        },
        closeOthersEnabled = closeOthersEnabled,
        closeCompletedEnabled = closeCompletedEnabled,
        onCloseOthers = { request -> if (consumeTab(request)) command { viewModel.closeOtherTabs(request.target) } },
        onCloseCompleted = { request -> if (consumeTab(request)) command { viewModel.closeCompletedAgentTabs() } },
        onCloseAll = { request -> if (consumeTab(request)) command { viewModel.closeAllTabs() } },
    )
    ApplicationHistoryMenuContent(
        historyOpening, navigation.selectedTab, selectedAgent, renderer,
        onDismiss = { admitHistory(it) },
        onRevert = { request ->
            if (consumeHistory(request)) command {
                if (!isCurrentHistory(request)) return@command
                viewModel.editHistory(request.tab, request.agent, request.storageIndex, request.generation,
                    HistoryIndexCommand.Revert, null, focus)
            }
        },
        onRevertAndEdit = { request, text ->
            if (consumeHistory(request)) command {
                if (!isCurrentHistory(request)) return@command
                viewModel.editHistory(request.tab, request.agent, request.storageIndex, request.generation,
                    HistoryIndexCommand.RevertAndEdit, text, focus)
            }
        },
        onFork = { request ->
            if (consumeHistory(request)) command {
                if (!isCurrentHistory(request)) return@command
                viewModel.editHistory(request.tab, request.agent, request.storageIndex, request.generation,
                    HistoryIndexCommand.Fork, null, focus)
            }
        },
    )
    AgentHistoryRevertContent(selectedAgent, renderer)
}

internal fun ApplicationViewModel.isSelectedHistoryAgent(tab: AgentTabViewModel, agent: AgentViewModel): Boolean =
    navigation.value.selectedTab === tab && tab.agent.value === agent &&
        agent.lifecycle.value == AgentLifecycleState.Open && popup.value == ApplicationPopupState.Closed

internal fun AgentViewModel.canEditBoundHistory(): Boolean =
    lifecycle.value == AgentLifecycleState.Open && canEditHistory(coreSync.value, turnState.value, state.value.value)

@Composable
internal fun AgentViewModel.collectCanEditBoundHistory(): Boolean = key(ApplicationChildKey(this)) {
    val open = lifecycle.collectAsState().value == AgentLifecycleState.Open
    open && canEditHistory(
        coreSync.collectAsState().value,
        turnState.collectAsState().value,
        state.collectAsState().value.value,
    )
}

internal suspend fun ApplicationViewModel.editHistory(
    tab: AgentTabViewModel, agent: AgentViewModel, index: Long, generation: Long,
    command: HistoryIndexCommand, text: String?, focus: (AgentViewModel) -> Unit,
) {
    when (command) {
        HistoryIndexCommand.GoTo -> error("Go to does not edit history.")
        HistoryIndexCommand.Revert -> agent.requestHistoryRevert(index + 1, generation)
        HistoryIndexCommand.Fork -> openSession(agent.forkHistory(index + 1, generation))
        HistoryIndexCommand.RevertAndEdit -> {
            if (!agent.restoreDraftAfterRevert(index, generation, requireNotNull(text))) return
            withFrameNanos { }
            if (isSelectedHistoryAgent(tab, agent)) focus(agent)
        }
    }
}
