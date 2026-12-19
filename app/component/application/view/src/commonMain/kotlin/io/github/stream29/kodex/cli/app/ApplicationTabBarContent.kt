package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.ui.LocalAgentSummaryReader
import io.github.stream29.kodex.app.ui.AgentSummaryReader
import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.sessiontabbar.contract.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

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
    val reader = LocalAgentSummaryReader.current
    val identities = remember { SessionTabKeys<AgentTabViewModel>() }.identify(navigation.tabs)
    val tabs = identities.map { (target, identity) ->
        key(identity) { SessionTabRenderState(target, target.agent.collectAsState().value, identity) }
    }
    val state = SessionTabBarState(
        tabs.map { SessionTabPresentation(it.identity, it.target.agentId) },
        tabs.firstOrNull { it.target === navigation.selectedTab }?.identity,
    )
    return ApplicationTabProjection(tabs, state, reader)
}

private class ApplicationTabProjection(
    override val tabs: List<SessionTabRenderState>,
    override val state: SessionTabBarState,
    private val reader: AgentSummaryReader,
) : ApplicationTabBarProjection {
    override val runningRootAgentIds: Set<AgentId>
        get() = tabs.mapNotNullTo(mutableSetOf()) {
            reader.readSummary(it.target.agentId)?.takeIf { row -> row.running != false }?.rootAgentId
        }

    override fun targetFor(identity: SessionTabIdentity): AgentTabViewModel? =
        tabs.firstOrNull { it.identity == identity }?.target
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
            currentNavigation.tabs.any { it === target } && viewModel.navigation.value.tabs.any { it === target }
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
            if (target != null) openMenu(ApplicationTabMenuTarget(target, request.placement))
        },
    )
}
