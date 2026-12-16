package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.sessiontabbar.contract.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun collectSessionTabRenderStates(
    tabs: List<AgentTabViewModel>, selectedIndex: Int?,
): List<SessionTabRenderState> = buildList(tabs.size) {
    tabs.forEachIndexed { index, target ->
        key(ApplicationChildKey(target)) {
            val name = target.name.collectAsState().value
            val agent = target.agent.collectAsState().value
            val role = target.role.collectAsState().value
            val running = target.running.collectAsState().value
            add(SessionTabRenderState(target, index == selectedIndex, name, running, agent, role))
        }
    }
}

internal val SessionTabRenderState.rootAgentId: AgentId?
    get() = when (val current = role) {
        AgentTabRole.Resolving -> null
        AgentTabRole.Root -> target.agentId
        is AgentTabRole.Subagent -> current.rootId
    }

public actual fun <T : Any> retainApplicationHistoryWidgetStates(
    states: MutableList<Pair<AgentHistoryViewModel, T>>, histories: List<AgentHistoryViewModel>,
) {
    states.removeAll { (previous, _) -> histories.none { current -> current === previous } }
}

public actual fun <T : Any> applicationHistoryWidgetStateFor(
    states: MutableList<Pair<AgentHistoryViewModel, T>>, history: AgentHistoryViewModel, create: () -> T,
): T = states.firstOrNull { (owner, _) -> owner === history }?.second
    ?: create().also { states += history to it }

/** Retains renderer keys by exact child; an observed departure retires its key before readmission. */
@Composable
public actual fun collectApplicationTabBar(navigation: ApplicationNavigationState): ApplicationTabBarProjection {
    val builtInTabs = navigation.builtInTabs
    val selectedIndex = builtInTabs.indexOfFirst { it === navigation.selectedTab }.takeIf { it >= 0 }
    val tabs = collectSessionTabRenderStates(builtInTabs, selectedIndex)
    val identities = remember { SessionTabKeys<ApplicationTab>() }.identify(navigation.tabs)
    val builtIn = tabs.iterator()
    val presentations = identities.map { (tab, identity) ->
        when (tab) {
            is ApplicationTab.BuiltInAgent -> builtIn.next().let {
                SessionTabPresentation(identity, it.sessionName, it.running)
            }
        }
    }
    val selected = (navigation.selection as? io.github.stream29.kodex.app.application.contract.ApplicationTabSelection.SelectedTab)?.index
    val state = SessionTabBarState(presentations, selected?.let { presentations[it].identity })
    val runningRoots = tabs.mapNotNullTo(mutableSetOf()) {
        if (it.running) it.rootAgentId else null
    }
    return ApplicationTabProjection(tabs, state, runningRoots, identities)
}

private class ApplicationTabProjection(
    override val tabs: List<SessionTabRenderState>,
    override val state: SessionTabBarState,
    override val runningRootAgentIds: Set<AgentId>,
    private val identities: List<Pair<ApplicationTab, SessionTabIdentity>>,
) : ApplicationTabBarProjection {
    override fun targetFor(identity: SessionTabIdentity): AgentTabViewModel? =
        (applicationTargetFor(identity) as? ApplicationTab.BuiltInAgent)?.tab

    override fun applicationTargetFor(identity: SessionTabIdentity): ApplicationTab? =
        identities.firstOrNull { it.second == identity }?.first
}

/** Keeps only renderer keys; reference equality also applies to value-equal child implementations. */
internal class SessionTabKeys<T : Any> {
    private val identities = mutableListOf<Pair<T, SessionTabIdentity>>()
    private var serial = 0

    fun identify(open: List<T>): List<Pair<T, SessionTabIdentity>> {
        identities.removeAll { (previous, _) -> open.none { it === previous } }
        return open.map { target ->
            identities.firstOrNull { it.first === target }
                ?: (target to SessionTabIdentity("tab-${++serial}")).also { identities += it }
        }
    }
}

@Composable
public actual fun ApplicationTabBarContent(
    viewModel: ApplicationViewModel,
    navigation: ApplicationNavigationState,
    projection: ApplicationTabBarProjection,
    renderer: SessionTabBarRenderer,
    onOperationFailure: (Throwable) -> Unit,
    onOpenTabMenu: (ApplicationTabMenuTarget) -> Unit,
    leadingAction: (@Composable () -> Unit)?,
) {
    val leading = leadingAction
    val scope = rememberCoroutineScope()
    val currentNavigation by rememberUpdatedState(navigation)
    val currentProjection by rememberUpdatedState(projection)
    val report by rememberUpdatedState(onOperationFailure)
    val openMenu by rememberUpdatedState(onOpenTabMenu)
    fun targetFor(identity: SessionTabIdentity): AgentTabViewModel? =
        currentProjection.targetFor(identity)?.takeIf { target ->
            currentNavigation.builtInTabs.any { it === target } && viewModel.navigation.value.builtInTabs.any { it === target }
        }
    fun command(block: suspend () -> Unit) {
        scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { report(failure) }
        }
    }
    SessionTabBarContent(
        projection.state,
        object : SessionTabBarCallbacks {
            override val leadingAction = leading

            override fun select(identity: SessionTabIdentity) {
                val target = targetFor(identity) ?: return
                command { viewModel.selectTab(target) }
            }

            override fun close(identity: SessionTabIdentity) {
                val target = targetFor(identity) ?: return
                command { viewModel.closeTab(target) }
            }
        },
        renderer,
        onOpenTabMenu = { request ->
            val target = targetFor(request.identity)
            if (target != null) openMenu(ApplicationTabMenuTarget(target, request.label, request.placement))
        },
    )
}
