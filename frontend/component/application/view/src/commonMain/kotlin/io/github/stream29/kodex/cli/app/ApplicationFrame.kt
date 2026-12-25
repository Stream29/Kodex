package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.frontend.component.widgets.ui.AgentSummaryReader
import io.github.stream29.kodex.frontend.component.widgets.ui.createAgentSummarySnapshotBridge
import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.app.sessioncatalog.contract.role
import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.frontend.component.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.frontend.component.history.view.HistorySubagentNavigation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexCompletion
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexNavigation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexParentAnchor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
public actual fun rememberApplicationSummaries(viewModel: ApplicationViewModel): AgentSummaryReader {
    val bridge = remember(viewModel) { createAgentSummarySnapshotBridge().apply { publish(viewModel.summaries.value) } }
    DisposableEffect(bridge) {
        val subscription = viewModel.subscribeSummaries(bridge::publish)
        onDispose { subscription.close() }
    }
    val navigation = viewModel.navigation.collectAsState()
    return remember(bridge) {
        object : AgentSummaryReader by bridge {
            override val openTabs get() = navigation.value.tabs.map { it.agentId }
        }
    }
}

@Composable
public actual fun collectApplicationFrame(viewModel: ApplicationViewModel): ApplicationFrame =
    key(ApplicationChildKey(viewModel)) {
        val navigation = viewModel.navigation.collectAsState().value
        val tabs = collectApplicationTabBar(navigation)
        val popup = viewModel.popup.collectAsState().value
        val selected = tabs.state.selectedIndex?.let { tabs.tabs[it] }
        val agent = selected?.agent
        val lifecycle = selected?.target?.let { target ->
            key(ApplicationChildKey(target)) { target.lifecycle.collectAsState().value }
        }
        RootFrame(navigation, popup, tabs, agent, lifecycle)
    }

private class RootFrame(
    override val navigation: ApplicationNavigationState,
    override val popup: ApplicationPopupState,
    override val tabs: ApplicationTabBarProjection,
    override val selectedAgent: AgentViewModel?,
    override val selectedLifecycle: PersistedSessionLifecycleState?,
) : ApplicationFrame

@Composable
@Suppress("UNUSED_PARAMETER")
public actual fun collectSessionGroupFocus(viewModel: ApplicationViewModel, frame: ApplicationFrame): SessionGroupFocus? {
    val selected = frame.navigation.selectedTab ?: return null
    val rootAgentId = readSummary(selected.agentId)?.rootAgentId ?: return null
    val group = readSummary(rootAgentId)?.cwd?.value?.let { SessionGroupKey(it.environmentId, it.path) }
    return SessionGroupFocus(group, rootAgentId)
}

@Composable
public actual fun ApplicationPersistedSurfaceContent(
    frame: ApplicationFrame, agent: @Composable (AgentViewModel) -> Unit, status: @Composable (String) -> Unit,
): Unit = ApplicationPersistedSurfaceContent(frame, agent) { detail, _ -> status(detail) }

@Composable
public actual fun ApplicationPersistedSurfaceContent(
    frame: ApplicationFrame, agent: @Composable (AgentViewModel) -> Unit,
    status: @Composable (detail: String, onRetry: (() -> Unit)?) -> Unit,
) {
    val selected = frame.navigation.selectedTab ?: return
    key(ApplicationChildKey(selected)) {
        val child = frame.selectedAgent
        when (val lifecycle = frame.selectedLifecycle) {
            is PersistedSessionLifecycleState.Failed -> status(lifecycle.detail, if (lifecycle.retryable) selected::retry else null)
            PersistedSessionLifecycleState.Closed -> status("Agent view closed.", null)
            else -> if (child != null) key(ApplicationChildKey(child)) { agent(child) } else status("Loading Agent…", null)
        }
    }
}

@Composable
public actual fun rememberAgentPageActionTarget(
    tab: AgentTabViewModel, agent: AgentViewModel,
): AgentPageActionTarget {
    val mounted = remember(ApplicationChildKey(tab), ApplicationChildKey(agent)) { mutableStateOf(false) }
    DisposableEffect(mounted) {
        mounted.value = true
        onDispose { mounted.value = false }
    }
    return remember(mounted) { AgentPageActionTarget(tab, agent) { mounted.value && tab.agent.value === agent } }
}

@Composable
public actual fun rememberApplicationIndexNavigation(
    viewModel: ApplicationViewModel, frame: ApplicationFrame, onOperationFailure: (Throwable) -> Unit,
): HistoryIndexNavigation? {
    val scope = rememberCoroutineScope()
    val tab = frame.navigation.selectedTab ?: return null
    val agent = frame.selectedAgent ?: return null
    val reader = LocalAgentSummaryReader.current
    val role = remember(reader, tab) {
        derivedStateOf { reader.readSummary(tab.agentId)?.role ?: AgentTabRole.Resolving }
    }.value
    val parentId = (role as? AgentTabRole.Subagent)?.parentId
    val parent = frame.tabs.tabs.firstOrNull { it.target.agentId == parentId }
    val parentBinding = parent?.agent
    val report = rememberUpdatedState(onOperationFailure)
    return remember(viewModel, ApplicationChildKey(tab), ApplicationChildKey(agent), role,
        ApplicationChildKey(parent?.target), ApplicationChildKey(parentBinding),
    ) {
        fun command(block: suspend (AgentPageActionTarget) -> Unit) {
            val selection = viewModel.navigation.value
            val source = AgentPageActionTarget(tab, agent) {
                viewModel.navigation.value === selection && viewModel.summaries.value[tab.agentId]?.role == role && tab.agent.value === agent
            }
            if (selection.selectedTab !== tab || tab.agent.value !== agent || !source.isCurrent()) return
            scope.launch {
                try { block(source) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Throwable) { if (source.isCurrent()) report.value(failure) }
            }
        }
        val completion = if (parent != null && parentBinding != null) {
            HistoryIndexCompletion(
                available = parent.target.observeCompletionAnchor(tab.agentId),
                isCurrent = {
                    val selection = viewModel.navigation.value
                    selection.selectedTab === tab && tab.agent.value === agent &&
                        viewModel.summaries.value[tab.agentId]?.role == role &&
                        parent.target.agent.value === parentBinding &&
                        selection.tabs.any { it === parent.target }
                },
            )
        } else null
        HistoryIndexNavigation(
            agent.historyIndex,
            enterChild = { target, child ->
                if (target.viewModel === agent.historyIndex) command { source ->
                    viewModel.enterChild(source, child, ChildNavigationOrigin.HistoryIndex(
                        target.generation, target.revision, target.index, target.partIndex,
                    ))
                }
            },
            returnToParent = if (parentId != null) { anchor ->
                command { source ->
                    val type = when (anchor) {
                        HistoryIndexParentAnchor.Creation -> ChildKind.Creation
                        HistoryIndexParentAnchor.Completion -> ChildKind.Completion
                    }
                    viewModel.returnToParent(source, type)
                }
            } else null,
            completion = completion,
        )
    }
}

@Composable
public actual fun rememberApplicationHistorySubagentNavigation(
    viewModel: ApplicationViewModel, frame: ApplicationFrame, onOperationFailure: (Throwable) -> Unit,
): HistorySubagentNavigation? {
    val scope = rememberCoroutineScope()
    val tab = frame.navigation.selectedTab ?: return null
    val agent = frame.selectedAgent ?: return null
    val report = rememberUpdatedState(onOperationFailure)
    return remember(viewModel, ApplicationChildKey(tab), ApplicationChildKey(agent)) {
        HistorySubagentNavigation(agent.history) { generation, rowKey, child ->
            val selection = viewModel.navigation.value
            val source = AgentPageActionTarget(tab, agent) { viewModel.navigation.value === selection }
            if (selection.selectedTab !== tab || tab.agent.value !== agent || !source.isCurrent()) {
                return@HistorySubagentNavigation
            }
            scope.launch {
                try { viewModel.enterChild(source, child, ChildNavigationOrigin.MainHistory(generation, rowKey)) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Throwable) { if (source.isCurrent()) report.value(failure) }
            }
        }
    }
}

@Composable
public actual fun rememberApplicationRootActions(
    viewModel: ApplicationViewModel, onOperationFailure: (Throwable) -> Unit,
): ApplicationRootActions {
    val scope = rememberCoroutineScope()
    val report = rememberUpdatedState(onOperationFailure)
    return remember(viewModel, scope) {
        object : ApplicationRootActions {
            private fun command(block: suspend () -> Unit) {
                scope.launch {
                    try { block() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Throwable) { report.value(failure) }
                }
            }
            override fun openNewSession() = command { viewModel.openNewSession() }
            override fun browseWorkingDirectory() = command {
                viewModel.openWorkingDirectory(WorkingDirectoryTarget.NewSession)
            }
            override fun openSettings(target: AgentTabViewModel?) {
                if (target == null) return command { viewModel.openSettings(initialPage = SettingsPage.NewSession) }
                if (viewModel.summaries.value[target.agentId]?.role != AgentTabRole.Root) return
                val binding = target.agent.value ?: return
                command {
                    if (viewModel.summaries.value[target.agentId]?.role == AgentTabRole.Root && target.agent.value === binding &&
                        target.lifecycle.value == PersistedSessionLifecycleState.Open &&
                        binding.lifecycle.value == io.github.stream29.kodex.frontend.component.agent.contract.AgentLifecycleState.Open
                    ) viewModel.openSettings(SettingsPopupTarget.Session(target), SettingsPage.CurrentSession)
                }
            }
            override fun browseAgentWorkingDirectory(target: AgentPageActionTarget) = command {
                viewModel.openWorkingDirectory(target)
            }
            override fun openAgentSettings(target: AgentPageActionTarget) = command {
                viewModel.openSettings(target, SettingsPage.CurrentSession)
            }
        }
    }
}

internal class ApplicationChildKey(private val child: Any?) {
    override fun equals(other: Any?): Boolean = other is ApplicationChildKey && other.child === child
    override fun hashCode(): Int = 0
}
