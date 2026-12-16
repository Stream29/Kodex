@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.AgentTerminal
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuPlacement
import io.github.stream29.kodex.cli.historyindex.*
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.*
import kotlin.test.*

private class OverlayTab(override val agentId: AgentId, title: String) : AgentTabViewModel {
    override val name = MutableStateFlow(title)
    override val role = MutableStateFlow<AgentTabRole>(AgentTabRole.Resolving)
    override val running = MutableStateFlow(false)
    override val agent = MutableStateFlow<AgentViewModel?>(null)
    override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Loading)
    override val settings: StateFlow<KodexAgentSettings> get() = unused()
    override val models: StateFlow<List<ModelInfo>> get() = unused()
    override suspend fun updateModel(model: OpenAiModelId) = unused()
    override suspend fun updateWorkingDirectory(workingDirectory: String) = unused()
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = unused()
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = unused()
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = unused()
    override suspend fun updateModelConfiguration(
        model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier,
    ) = unused()
    override suspend fun rename(name: String) = unused()
    override suspend fun shutdown() = unused()
    override fun close() = unused()
    private fun unused(): Nothing = error("The overlay does not own tabs")
}

val applicationOverlaysTest by testSuite {
    test("tab and sidebar menus replace each other and an application popup excludes menus and hover") { runTest {
        val state = ApplicationOverlayStateImpl(this)
        val placement = object : SessionTabMenuPlacement {}
        val firstTab = OverlayTab(AgentId(1), "First")
        val secondTab = OverlayTab(AgentId(2), "Second")
        val first = ApplicationOverlayMenu.Tab(ApplicationTabMenuTarget(firstTab, "First", placement))
        val second = ApplicationOverlayMenu.Tab(ApplicationTabMenuTarget(secondTab, "Second", placement))
        val side = ApplicationOverlayMenu.Index(SessionSidebarSide.Right, HistoryIndexMenuOpening(OverlayIndex))
        val hover = ApplicationOverlayHover.Index(SessionSidebarSide.Right, OverlayIndex)
        state.hoverChanged(hover, true)
        assertSame(hover, state.hover)
        for (opening in listOf(second, first, second, side, second)) {
            state.openMenu(opening)
            assertSame(opening, state.menu)
            state.hoverChanged(hover, true)
            assertNull(state.hover)
        }
        assertFalse(state.dismissMenu(first))
        assertFalse(state.dismissMenu(side))
        val popup = ApplicationPopupState.DeleteSession(object : SessionDeleteViewModel {
            override val rootAgentId = AgentId(2)
            override val name = null
            override val isActive = true
            override suspend fun delete() = error("The overlay does not run commands")
            override fun close() = error("The overlay does not own popups")
        })
        state.onPopupChanged(popup)
        assertNull(state.menu)
        state.openMenu(second)
        state.hoverChanged(hover, true)
        assertNull(state.menu)
        assertNull(state.hover)
        state.onPopupChanged(ApplicationPopupState.Closed)
        state.hoverChanged(hover, true)
        assertSame(hover, state.hover)
    } }

    test("row to popup bridge keeps the same hover and closes exactly at grace expiry") { runTest {
        val state = ApplicationOverlayStateImpl(this)
        val origin = OverlayShell()
        val hover = ApplicationOverlayHover.Shell(SessionSidebarSide.Left, origin)
        state.hoverChanged(hover, true)
        state.hoverChanged(hover, false)
        runCurrent()
        advanceTimeBy(179)
        runCurrent()
        assertSame(hover, state.hover)
        state.popupHoverChanged(hover, true)
        origin.session.lifecycle.value = TerminalLifecycle.Exited(7)
        advanceTimeBy(10_000)
        runCurrent()
        assertSame(hover, state.hover)
        val terminal = origin.session
        val preview = SidebarTerminalPreview(
            terminal.name, terminal.id, terminal.environmentName, terminal.lifecycle.value,
            terminal.cwd, terminal.shell, terminal.command,
        )
        assertEquals(
            listOf("Terminal: ${terminal.id.value}", "Environment: Fixture", "Status: exit 7", "Workdir: /work"),
            preview.metadataLines,
        )
        state.popupHoverChanged(hover, false)
        runCurrent()
        advanceTimeBy(180)
        runCurrent()
        assertNull(state.hover)
        assertEquals(0, origin.session.closes)
    } }
    test("one menu clears hover and stale dismissals cannot clear another opening or side") { runTest {
        val state = ApplicationOverlayStateImpl(this)
        val origin = OverlayShell()
        val hover = ApplicationOverlayHover.Shell(SessionSidebarSide.Left, origin)
        state.hoverChanged(hover, true)
        val first = ApplicationOverlayMenu.Shell(SessionSidebarSide.Left, SidebarShellMenuOpening(origin))
        state.openMenu(first)
        assertNull(state.hover)
        state.hoverChanged(hover, true)
        assertNull(state.hover)
        val second = ApplicationOverlayMenu.Index(SessionSidebarSide.Right, HistoryIndexMenuOpening(OverlayIndex))
        state.openMenu(second)
        assertFalse(state.dismissMenu(first))
        state.clearSide(SessionSidebarSide.Left)
        assertSame(second, state.menu)
        assertTrue(state.dismissMenu(second))
        assertNull(state.menu)
        assertEquals(0, origin.session.closes)
    } }
    test("row identity preserves reads but neither equal rows nor old timers can retire a replacement") { runTest {
        data class EqualRow(val value: Int)
        val state = ApplicationOverlayStateImpl(this)
        val row = EqualRow(1)
        val first = ApplicationOverlayHover.Shell(SessionSidebarSide.Left, OverlayShell(), row)
        state.hoverChanged(first, true)
        state.hoverChanged(ApplicationOverlayHover.Shell(SessionSidebarSide.Left, OverlayShell(), row), true)
        assertSame(first, state.hover)
        val equalRow = ApplicationOverlayHover.Shell(SessionSidebarSide.Left, OverlayShell(), EqualRow(1))
        state.hoverChanged(equalRow, true)
        assertSame(equalRow, state.hover)
        state.hoverChanged(equalRow, false)
        runCurrent()
        advanceTimeBy(100)
        val replacement = ApplicationOverlayHover.Index(SessionSidebarSide.Right, OverlayIndex, EqualRow(1))
        state.hoverChanged(replacement, true)
        state.hoverChanged(first, false)
        state.popupHoverChanged(first, false)
        advanceTimeBy(1_000)
        runCurrent()
        assertSame(replacement, state.hover)
        assertFalse(state.dismissHover(first))
        assertFalse(state.dismissHover(equalRow))
        state.clearSide(SessionSidebarSide.Left)
        assertSame(replacement, state.hover)
        state.clearSidebar()
        assertNull(state.hover)
    } }
}

private class OverlayShell : SidebarShellInteraction {
    override val session = OverlayProcess()
    override val isPlaced = true
}

private class OverlayProcess : AgentTerminal {
    override val id = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
    override val environmentId = "fixture"
    override val environmentName = "Fixture"
    override val name = "Inspect overlay fixture"
    override val command = "test"
    override val cwd = "/work"
    override val shell: String? = null
    override val createdAt = kotlin.time.Instant.DISTANT_PAST
    override val hardDeadlineAt: kotlin.time.Instant? = null
    override val lifecycle = MutableStateFlow<TerminalLifecycle>(TerminalLifecycle.Running)
    override fun followOutput(offset: ULong): Nothing = error("Unexpected terminal stream")
    var closes = 0
    override fun kill() { closes++ }
}

private object OverlayIndex : HistoryIndexInteraction {
    override val target: HistoryIndexTarget get() = error("Arbitration must not read a business child")
    override val isPlaced = true
}
