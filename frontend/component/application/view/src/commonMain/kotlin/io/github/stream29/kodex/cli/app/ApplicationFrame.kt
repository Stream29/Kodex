package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.frontend.component.widgets.ui.AgentSummaryReader
import io.github.stream29.kodex.frontend.component.widgets.ui.AgentSummarySnapshotBridge
import io.github.stream29.kodex.frontend.component.widgets.ui.createAgentSummarySnapshotBridge
import io.github.stream29.kodex.frontend.component.widgets.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.role
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.frontend.component.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.cli.settings.SettingsSectionId
import io.github.stream29.kodex.app.settings.contract.SessionSettingsViewModel
import io.github.stream29.kodex.frontend.component.history.view.HistorySubagentNavigation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexCompletion
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexNavigation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexParentAnchor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

private data class WorkspaceCoreCommit(
    val summaries: Map<AgentId, AgentSummary>,
    val navigation: ApplicationNavigationState,
    val environments: List<EnvironmentDescriptor>,
    val popup: ApplicationPopupState,
)

/**
 * Single top-level workspace projection snapshot bridging [ApplicationViewModel] core state
 * (`summaries`, `navigation`, `environments`, `popup`) into Compose through one atomic
 * [Snapshot.withMutableSnapshot] commit per update (§6.2).
 */
internal class ApplicationWorkspaceSnapshot(
    val viewModel: ApplicationViewModel,
) : AgentSummaryReader {
    private val bridge: AgentSummarySnapshotBridge = createAgentSummarySnapshotBridge()
    private val navigationState: MutableState<ApplicationNavigationState> =
        mutableStateOf(viewModel.navigation.value)
    private val openTabsState: MutableState<List<AgentId>> =
        mutableStateOf(viewModel.navigation.value.tabs.map { it.agentId })
    internal val environmentsState: MutableState<List<EnvironmentDescriptor>> =
        mutableStateOf(viewModel.newSession.environments.value)
    private val popupState: MutableState<ApplicationPopupState> =
        mutableStateOf(viewModel.popup.value)
    private var lastPublishedSummaries: Map<AgentId, AgentSummary>? = null

    init {
        commit(
            summaries = viewModel.summaries.value,
            navigation = viewModel.navigation.value,
            environments = viewModel.newSession.environments.value,
            popup = viewModel.popup.value,
            forceSummaries = true,
        )
    }

    val navigation: ApplicationNavigationState get() = navigationState.value
    val environments: List<EnvironmentDescriptor> get() = environmentsState.value
    val popup: ApplicationPopupState get() = popupState.value
    override val openTabs: List<AgentId> get() = openTabsState.value
    override fun readSummary(id: AgentId): AgentSummary? = bridge.readSummary(id)

    fun commit(
        summaries: Map<AgentId, AgentSummary>,
        navigation: ApplicationNavigationState,
        environments: List<EnvironmentDescriptor>,
        popup: ApplicationPopupState,
        forceSummaries: Boolean = false,
    ) {
        Snapshot.withoutReadObservation {
            Snapshot.withMutableSnapshot {
                if (forceSummaries || summaries !== lastPublishedSummaries) {
                    bridge.publish(summaries)
                    lastPublishedSummaries = summaries
                }
                if (navigationState.value !== navigation) {
                    navigationState.value = navigation
                    openTabsState.value = navigation.tabs.map { it.agentId }
                }
                if (environmentsState.value != environments) {
                    environmentsState.value = environments
                }
                if (popupState.value !== popup) {
                    popupState.value = popup
                }
            }
        }
    }
}

@Composable
internal fun currentWorkspaceSnapshot(viewModel: ApplicationViewModel): ApplicationWorkspaceSnapshot? =
    (LocalAgentSummaryReader.current as? ApplicationWorkspaceSnapshot)?.takeIf { it.viewModel === viewModel }

@Composable
internal fun currentWorkspaceNavigation(viewModel: ApplicationViewModel): ApplicationNavigationState =
    currentWorkspaceSnapshot(viewModel)?.navigation ?: viewModel.navigation.collectAsState().value

@Composable
public actual fun rememberApplicationSummaries(viewModel: ApplicationViewModel): AgentSummaryReader {
    val snapshot = remember(viewModel) { ApplicationWorkspaceSnapshot(viewModel) }
    DisposableEffect(snapshot) {
        snapshot.commit(
            summaries = viewModel.summaries.value,
            navigation = viewModel.navigation.value,
            environments = viewModel.newSession.environments.value,
            popup = viewModel.popup.value,
            forceSummaries = true,
        )
        val subscription = viewModel.subscribeSummaries { summaries ->
            snapshot.commit(
                summaries = summaries,
                navigation = viewModel.navigation.value,
                environments = viewModel.newSession.environments.value,
                popup = viewModel.popup.value,
                forceSummaries = true,
            )
        }
        onDispose { subscription.close() }
    }
    val coreFlow = remember(viewModel) {
        combine(
            viewModel.summaries,
            viewModel.navigation,
            viewModel.newSession.environments,
            viewModel.popup,
        ) { summaries, navigation, environments, popup ->
            WorkspaceCoreCommit(summaries, navigation, environments, popup)
        }
    }
    LaunchedEffect(snapshot, coreFlow) {
        coreFlow.collect { commit ->
            snapshot.commit(
                summaries = commit.summaries,
                navigation = commit.navigation,
                environments = commit.environments,
                popup = commit.popup,
            )
        }
    }
    return snapshot
}

@Composable
public actual fun collectApplicationFrame(viewModel: ApplicationViewModel): ApplicationFrame =
    key(ApplicationChildKey(viewModel)) {
        val workspace = currentWorkspaceSnapshot(viewModel)
        val navigation = workspace?.navigation ?: viewModel.navigation.collectAsState().value
        val tabs = collectApplicationTabBar(navigation)
        val popup = workspace?.popup ?: viewModel.popup.collectAsState().value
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
public actual fun rememberSessionEditor(
    viewModel: ApplicationViewModel, target: AgentPageActionTarget,
): SessionSettingsViewModel? {
    // The page target becomes current only after its own mount effect has run.
    var editor by remember(viewModel, target) { mutableStateOf<SessionSettingsViewModel?>(null) }
    DisposableEffect(viewModel, target) {
        val child = viewModel.createSessionEditor(target)
        editor = child
        onDispose(child::close)
    }
    return editor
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
            override fun openSharedSettings() = command {
                viewModel.openSettings(SettingsNavState(section = SettingsSectionId.SharedSettings))
            }
            override fun openGlobalSettings() = command {
                viewModel.openSettings(SettingsNavState())
            }
            override fun browseAgentWorkingDirectory(target: AgentPageActionTarget) = command {
                viewModel.openWorkingDirectory(target)
            }
        }
    }
}

internal class ApplicationChildKey(private val child: Any?) {
    override fun equals(other: Any?): Boolean = other is ApplicationChildKey && other.child === child
    override fun hashCode(): Int = 0
}
