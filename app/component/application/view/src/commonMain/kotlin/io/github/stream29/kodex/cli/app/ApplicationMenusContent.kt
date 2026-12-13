package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.cli.historyindex.HistoryIndexCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
public actual fun ApplicationMenusContent(
    viewModel: ApplicationViewModel,
    navigation: ApplicationNavigationState,
    selectedAgent: AgentViewModel?,
    tabOpening: ApplicationTabMenuTarget?,
    historyOpening: ApplicationHistoryMenuOpening?,
    renderer: ApplicationMenuRenderer,
    admitTab: (ApplicationTabMenuTarget) -> Boolean,
    admitHistory: (ApplicationHistoryMenuOpening) -> Boolean,
    focusEditedComposer: (AgentViewModel) -> Unit,
    onOperationFailure: (Throwable) -> Unit,
    onCopyText: ((text: String, toast: String) -> Unit)?,
    tabs: ApplicationTabBarProjection?,
) {
    val scope = rememberCoroutineScope()
    val acceptTab by rememberUpdatedState(admitTab)
    val acceptHistory by rememberUpdatedState(admitHistory)
    val currentAgent by rememberUpdatedState(selectedAgent)
    val focus by rememberUpdatedState(focusEditedComposer)
    val report by rememberUpdatedState(onOperationFailure)
    val copy by rememberUpdatedState(onCopyText)
    fun consumeTab(request: ApplicationTabMenuTarget): Boolean =
        renderer.isTabPlaced(request.placement) &&
            viewModel.navigation.value.builtInTabs.any { it === request.target } && acceptTab(request)
    fun isCurrentHistory(request: ApplicationHistoryMenuOpening): Boolean {
        val agent = request.agent
        return currentAgent === agent && viewModel.isSelectedHistoryAgent(request.tab, agent) && agent.canEditBoundHistory() &&
            agent.history.historyItems.value.generation == request.generation &&
            agent.history.contains(request.generation, request.storageIndex)
    }
    fun consumeHistory(request: ApplicationHistoryMenuOpening): Boolean =
        renderer.isHistoryPlaced(request.placement) && isCurrentHistory(request) && acceptHistory(request)
    fun command(block: suspend () -> Unit) {
        scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { report(failure) }
        }
    }
    val rootId = (tabOpening?.target as? PersistedSessionViewModel)?.rootAgentId
    val subtreeRunning = rootId != null && if (tabs != null) {
        rootId in tabs.runningRootAgentIds
    } else collectOpenSubtreeRunning(navigation, rootId)
    ApplicationTabMenuContent(
        tabOpening, navigation.builtInTabs.any { it === tabOpening?.target }, renderer,
        onDismiss = { acceptTab(it) },
        onClose = { request -> if (consumeTab(request)) command { viewModel.closeTab(request.target) } },
        onComplete = { request, outcome ->
            if (request.target !is PersistedSessionViewModel &&
                request.target.completionStatus.value == null &&
                consumeTab(request)
            ) {
                command { viewModel.completeAgent(request.target, outcome) }
            }
        },
        onReopen = { request ->
            if (request.target !is PersistedSessionViewModel &&
                request.target.completionStatus.value != null &&
                consumeTab(request)
            ) {
                command { viewModel.reopenAgent(request.target) }
            }
        },
        onRename = { request ->
            val root = request.target as? PersistedSessionViewModel
            if (root != null && consumeTab(request)) command { viewModel.openRenameSessionPopup(root) }
        },
        onDelete = { request ->
            val root = request.target as? PersistedSessionViewModel
            if (root != null && viewModel.canDeleteOpenRoot(root.rootAgentId) && consumeTab(request)) {
                command { viewModel.openDeleteSessionPopup(root) }
            }
        },
        deleteEnabled = !subtreeRunning,
        onCopyText = onCopyText?.let {
            { request, text, toast -> copy?.let { clipboard -> if (consumeTab(request)) clipboard(text, toast) } }
        },
        onSetArchived = { request, archived ->
            val root = request.target as? PersistedSessionViewModel
            val live = root?.sessionLifecycle?.value
            val validLifecycle = (archived && live == SessionLifecycle.Active) || (!archived && live?.isArchived == true)
            if (root != null && validLifecycle && consumeTab(request)) {
                command {
                    if (archived) viewModel.archiveSession(root, closeTab = false)
                    else viewModel.unarchiveSession(root)
                }
            }
        },
        onArchiveAndClose = { request ->
            val root = request.target as? PersistedSessionViewModel
            if (root != null && root.sessionLifecycle.value == SessionLifecycle.Active && consumeTab(request)) {
                command { viewModel.archiveSession(root, closeTab = true) }
            }
        },
    )
    ApplicationHistoryMenuContent(
        historyOpening, navigation.selectedTab, selectedAgent, renderer,
        onDismiss = { acceptHistory(it) },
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

@Composable
private fun collectOpenSubtreeRunning(navigation: ApplicationNavigationState, rootId: AgentId): Boolean {
    var subtreeRunning = false
    for (tab in navigation.builtInTabs) {
        if (navigation.rootAgentIdOf(tab) != rootId) continue
        key(ApplicationChildKey(tab)) {
            val binding = tab.agent.collectAsState().value
            if (binding != null) key(ApplicationChildKey(binding)) {
                if (binding.turnState.collectAsState().value != TurnState.NotActive) subtreeRunning = true
            }
        }
    }
    return subtreeRunning
}

internal fun ApplicationViewModel.isSelectedHistoryAgent(tab: AgentTabViewModel, agent: AgentViewModel): Boolean =
    navigation.value.selectedTab === tab && tab.agent.value === agent &&
        agent.lifecycle.value == AgentLifecycleState.Open && popup.value == ApplicationPopupState.Closed

internal fun AgentViewModel.canEditBoundHistory(): Boolean =
    lifecycle.value == AgentLifecycleState.Open && canEditHistory(coreSync.value, turnState.value)

@Composable
internal fun AgentViewModel.collectCanEditBoundHistory(): Boolean = key(ApplicationChildKey(this)) {
    val open = lifecycle.collectAsState().value == AgentLifecycleState.Open
    open && canEditHistory(coreSync.collectAsState().value, turnState.collectAsState().value)
}

internal suspend fun ApplicationViewModel.editHistory(
    tab: AgentTabViewModel, agent: AgentViewModel, index: Int, generation: Long,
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
