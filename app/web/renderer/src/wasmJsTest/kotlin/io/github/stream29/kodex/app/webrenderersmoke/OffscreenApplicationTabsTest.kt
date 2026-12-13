package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.sessiontabbar.contract.*
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionTabBarRenderer
import io.github.stream29.kodex.cli.app.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.*
import kotlin.time.Instant

val offscreenApplicationTabsTest by testSuite {
    test("shared projection follows exact name and Agent observations without merging same-index replacements") { offscreenTest {
        val firstAgent = NavigationAgent()
        val secondAgent = NavigationAgent()
        val first = NavigationSession(1, "Same", firstAgent)
        val second = NavigationAgentTab(2, "Same", secondAgent)
        val replacement = NavigationSession(1, "Replacement", NavigationAgent())
        val app = NavigationApplication(listOf(first, second))
        val probe = NavigationProbe()
        val scene = OffscreenScene.create { NavigationHost(app, probe) }
        try {
            scene.settle { probe.projection?.tabs?.size == 2 && probe.firstSelect != null }
            val original = assertNotNull(probe.projection)
            val firstIdentity = original.state.tabs.first().identity
            val secondIdentity = original.state.tabs.last().identity
            scene.clickDescription("Session tab: ${secondIdentity.value}")
            scene.settle { app.selected.singleOrNull() === second && app.navigation.value.selectedTab === second }
            first.name.value = "Renamed"
            firstAgent.turnState.value = activeTestTurnState()
            scene.settle { scene.hasText("Renamed") && scene.hasDescription("Running") }
            assertEquals(firstIdentity, assertNotNull(probe.projection).state.tabs.first().identity)
            val newAgent = NavigationAgent()
            first.rootAgent.value = newAgent
            scene.settle { !scene.hasDescription("Running") }
            firstAgent.turnState.value = TurnState.NotActive
            firstAgent.turnState.value = activeTestTurnState()
            scene.advance()
            assertFalse(scene.hasDescription("Running"))
            app.navigation.value = app.navigation.value.let {
                it.copy(tabs = it.tabs.reversed(), selection = ApplicationTabSelection.SelectedTab(0))
            }
            scene.settle { probe.projection?.tabs?.firstOrNull()?.target === second }
            assertEquals(secondIdentity, assertNotNull(probe.projection).state.tabs.first().identity)
            assertNotNull(probe.firstSelect).invoke()
            scene.settle { app.selected.lastOrNull() === first }
            val placement = object : SessionTabMenuPlacement {}
            assertNotNull(probe.firstMenu).invoke(placement)
            assertNotNull(probe.firstMenu).invoke(placement)
            assertEquals(2, probe.menus.size)
            assertNotEquals(probe.menus[0], probe.menus[1])
            assertSame(first, probe.menus.first().target)
            assertSame(placement, probe.menus.first().placement)
            app.navigation.value = app.navigation.value.let {
                it.copy(tabs = listOf(it.tabs.first(), ApplicationTab.BuiltInAgent(replacement)), selection = ApplicationTabSelection.NewSession)
            }
            scene.settle { probe.projection?.tabs?.lastOrNull()?.target === replacement }
            val current = assertNotNull(probe.projection)
            assertNull(current.targetFor(firstIdentity))
            assertEquals(secondIdentity, current.state.tabs.first().identity)
            val replacementIdentity = current.state.tabs.last().identity
            assertNotEquals(firstIdentity, replacementIdentity)
            val before = app.selected.toList()
            assertNotNull(probe.firstSelect).invoke()
            assertNotNull(probe.firstMenu).invoke(object : SessionTabMenuPlacement {})
            assertEquals(before, app.selected)
            assertEquals(2, probe.menus.size)
            scene.clickDescription("Session tab: ${replacementIdentity.value}")
            scene.settle { app.selected.lastOrNull() === replacement }
            scene.frame()
        } finally { scene.close() }
        assertEquals(0, app.closeCount + first.closeCount + replacement.closeCount)
        assertEquals(0, firstAgent.closeCount + secondAgent.closeCount)
    } }
    test("navigation intents report an ordinary failure once and do not report or replay cancellation") { offscreenTest {
        val session = NavigationSession(7, "Target", NavigationAgent())
        val app = NavigationApplication(listOf(session))
        val probe = NavigationProbe()
        val scene = OffscreenScene.create { NavigationHost(app, probe) }
        try {
            scene.settle { probe.projection != null }
            val identity = assertNotNull(probe.projection).state.tabs.single().identity
            val failure = IllegalStateException("explicit navigation failure")
            app.selectFailure = failure
            scene.clickDescription("Session tab: ${identity.value}")
            scene.settle { probe.failures.size == 1 }
            assertSame(failure, probe.failures.single())
            assertEquals(1, app.selected.size)
            app.selectFailure = CancellationException("caller wait stopped")
            scene.clickDescription("Session tab: ${identity.value}")
            scene.settle { app.selected.size == 2 }
            scene.advance()
            assertEquals(1, probe.failures.size)
            assertFalse(scene.hasText("Sessions"))
            assertFalse(scene.hasDescription("New Session"))
            scene.advance()
            assertEquals(2, app.selected.size)
            assertEquals(1, probe.failures.size)
            scene.frame()
        } finally { scene.close() }
        assertEquals(0, app.closeCount + session.closeCount)
    } }
}

@Composable
private fun NavigationHost(app: NavigationApplication, probe: NavigationProbe) {
    val navigation = app.navigation.collectAsState().value
    val projection = collectApplicationTabBar(navigation)
    probe.projection = projection
    val graphical = rememberComposeSessionTabBarRenderer()
    val renderer = object : SessionTabBarRenderer by graphical {
        @Composable
        override fun Tab(
            tab: SessionTabPresentation, selected: Boolean, first: Boolean,
            onSelect: () -> Unit, onClose: () -> Unit, onMenu: (SessionTabMenuPlacement) -> Unit,
        ) {
            if (first && probe.firstSelect == null) { probe.firstSelect = onSelect; probe.firstMenu = onMenu }
            graphical.Tab(tab, selected, first, onSelect, onClose, onMenu)
        }
    }
    ApplicationTabBarContent(
        app, navigation, projection, renderer, probe.failures::add, probe.menus::add,
    )
}

private class NavigationProbe {
    var projection: ApplicationTabBarProjection? = null
    var firstSelect: (() -> Unit)? = null
    var firstMenu: ((SessionTabMenuPlacement) -> Unit)? = null
    val failures = mutableListOf<Throwable>()
    val menus = mutableListOf<ApplicationTabMenuTarget>()
}

internal class NavigationAgent : SidebarTestAgent() {
    override val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
}

internal class NavigationAgentTab(
    override val agentId: AgentId, name: String, agent: AgentViewModel,
) : AgentTabViewModel {
    constructor(agentId: Int, name: String, agent: AgentViewModel) : this(AgentId(agentId), name, agent)
    override val name = MutableStateFlow(name)
    override val agent = MutableStateFlow<AgentViewModel?>(agent)
    override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
    override val sessionLifecycle = MutableStateFlow<SessionLifecycle>(SessionLifecycle.Active)
    override val completionStatus = MutableStateFlow<AgentCompletionOutcome?>(null)
    override val hasError = MutableStateFlow(false)
    override fun close() { error("The renderer must not close a borrowed tab.") }
}

/** Only observations used by tab projection are supplied; unexpected Session work fails. */
internal open class NavigationSession(
    override val agentId: AgentId, name: String, agent: AgentViewModel,
) : PersistedSessionViewModel, AgentSettingsViewModel by agent {
    constructor(rootAgentId: Int, name: String, agent: AgentViewModel) : this(AgentId(rootAgentId), name, agent)
    override val name = MutableStateFlow(name)
    override val rootAgent = MutableStateFlow<AgentViewModel?>(agent)
    override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
    override val sessionLifecycle = MutableStateFlow<SessionLifecycle>(SessionLifecycle.Active)
    override val completionStatus = MutableStateFlow<AgentCompletionOutcome?>(null)
    override val hasError = MutableStateFlow(false)
    var closeCount = 0
    override fun close() { closeCount++ }
    override suspend fun rename(name: String): Unit = unused()
    override suspend fun readCreatedAt(): Instant? = null
    override suspend fun readUpdatedAt(): Instant? = null
    override suspend fun shutdown(): Unit = unused()
    private fun unused(): Nothing = error("Unexpected Session API in navigation wiring fixture")
}

internal fun builtInNavigation(
    tabs: List<AgentTabViewModel>, selection: ApplicationTabSelection, parents: Map<AgentId, AgentId> = emptyMap(),
) = ApplicationNavigationState(tabs.map { ApplicationTab.BuiltInAgent(it) }, selection, parents)

/** Command/observation probe, not an alternate Application implementation or backend fixture. */
internal open class NavigationApplication(tabs: List<AgentTabViewModel>) : ApplicationViewModel {
    override val navigation = MutableStateFlow(builtInNavigation(tabs, ApplicationTabSelection.NewSession))
    override val newSession: NewSessionViewModel get() = unused()
    override val popup: StateFlow<ApplicationPopupState> get() = unused()
    val selected = mutableListOf<AgentTabViewModel>()
    var selectFailure: Throwable? = null
    var newSessionIntents = 0
    var closeCount = 0
    override suspend fun selectTab(target: AgentTabViewModel): Boolean {
        selected += target
        selectFailure?.let { throw it }
        val current = navigation.value
        val index = current.tabs.indexOfFirst { (it as? ApplicationTab.BuiltInAgent)?.tab === target }
        if (index < 0) return false
        navigation.value = current.copy(selection = ApplicationTabSelection.SelectedTab(index))
        return true
    }
    override suspend fun openNewSession(environmentId: String?, cwd: String?) {
        newSessionIntents++
        navigation.value = navigation.value.copy(selection = ApplicationTabSelection.NewSession)
    }
    override fun close() { closeCount++ }
    override suspend fun openSession(rootAgentId: AgentId): PersistedSessionViewModel = unused()
    override suspend fun openAgent(agentId: AgentId): AgentTabViewModel = unused()
    override suspend fun enterChild(
        source: AgentPageActionTarget, index: Int, generation: Long, revision: Long, childAgentId: AgentId,
    ): Unit = unused()
    override suspend fun returnToParent(source: AgentPageActionTarget, anchor: AgentParentAnchor): Unit = unused()
    override suspend fun closeTab(target: AgentTabViewModel): Boolean = unused()
    override suspend fun archiveSession(target: PersistedSessionViewModel): Boolean = unused()
    override suspend fun archiveAndCloseSession(target: PersistedSessionViewModel): Boolean = unused()
    override suspend fun unarchiveSession(target: PersistedSessionViewModel): Boolean = unused()
    override suspend fun completeAgent(target: AgentTabViewModel, outcome: AgentCompletionOutcome): Boolean = unused()
    override suspend fun completeAndCloseAgent(target: AgentTabViewModel, outcome: AgentCompletionOutcome): Boolean = unused()
    override suspend fun reopenAgent(target: AgentTabViewModel): Boolean = unused()
    override fun canDeleteOpenRoot(rootAgentId: AgentId): Boolean = true
    override suspend fun submitNewSession(expectedRevision: Long): ApplicationTab? = unused()
    override suspend fun openSettingsPopup(target: PersistedSessionViewModel?, initialPage: SettingsPage): ApplicationPopupState.Settings = unused()
    override suspend fun openRenameSessionPopup(target: PersistedSessionViewModel): ApplicationPopupState.RenameSession = unused()
    override suspend fun openDeleteSessionPopup(rootAgentId: AgentId): ApplicationPopupState.DeleteSession? = unused()
    override suspend fun openDeleteSessionPopup(target: PersistedSessionViewModel): ApplicationPopupState.DeleteSession? = unused()
    override suspend fun openLoginPopup(
        returnTo: ApplicationPopupState.Settings,
        target: io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget,
    ): ApplicationPopupState.Login = unused()
    override suspend fun openWorkingDirectoryPopup(target: ExecutionSettingsEditor): ApplicationPopupState.WorkingDirectory = unused()
    override fun dismissPopup(expected: ApplicationPopupState.Open): Boolean = unused()
    override suspend fun shutdown(): Unit = unused()
    private fun unused(): Nothing = error("Unexpected Application API in navigation wiring fixture")
}
