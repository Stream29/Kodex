@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.acp.AcpAskUserViewModel
import io.github.stream29.kodex.app.acp.AcpComposerViewModel
import io.github.stream29.kodex.app.acp.AcpHistoryIndexViewModel
import io.github.stream29.kodex.app.acp.AcpHistoryViewModel
import io.github.stream29.kodex.app.acp.AcpSessionTabState
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.agent.contract.AgentShellSession
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuPlacement
import io.github.stream29.kodex.cli.historyindex.*
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Instant

val applicationOverlaysTest by testSuite {
    test("ACP, built-in and sidebar menus replace each other and an application popup excludes menus and hover") { runTest {
        val state = ApplicationOverlayStateImpl(this)
        val placement = object : SessionTabMenuPlacement {}
        val tab = object : AgentTabViewModel {
            override val agentId = AgentId(1)
            override val name = MutableStateFlow("Built-in")
            override val agent = MutableStateFlow<AgentViewModel?>(null)
            override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Loading)
            override fun close() = error("The overlay does not own tabs")
        }
        val builtIn = ApplicationOverlayMenu.Tab(ApplicationTabMenuTarget(tab, "Built-in", placement))
        val acp = ApplicationOverlayMenu.AcpTab(ApplicationAcpTabMenuTarget(OverlayAcpTab, "ACP", placement))
        val side = ApplicationOverlayMenu.Index(SessionSidebarSide.Right, HistoryIndexMenuOpening(OverlayIndex))
        val hover = ApplicationOverlayHover.Index(SessionSidebarSide.Right, OverlayIndex)
        state.hoverChanged(hover, true)
        assertSame(hover, state.hover)
        for (opening in listOf(acp, builtIn, acp, side, acp)) {
            state.openMenu(opening)
            assertSame(opening, state.menu)
            state.hoverChanged(hover, true)
            assertNull(state.hover)
        }
        assertFalse(state.dismissMenu(builtIn))
        assertFalse(state.dismissMenu(side))
        val popup = ApplicationPopupState.DeleteSession(object : SessionDeleteViewModel {
            override val ref = SessionRef.Acp(OverlayAcpTab.sessionId)
            override val name = null
            override val isActive = true
            override suspend fun delete() = error("The overlay does not run commands")
            override fun close() = error("The overlay does not own popups")
        })
        state.onPopupChanged(popup)
        assertNull(state.menu)
        state.openMenu(acp)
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
        advanceTimeBy(10_000)
        runCurrent()
        assertSame(hover, state.hover)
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

private object OverlayAcpTab : AcpSessionTabViewModel {
    override val sessionId = AcpSessionId(1)
    override val state = MutableStateFlow(AcpSessionTabState())
    override val history: AcpHistoryViewModel get() = error("Unexpected history read")
    override val historyIndex: AcpHistoryIndexViewModel get() = error("Unexpected index read")
    override val askUser: AcpAskUserViewModel get() = error("Unexpected question read")
    override val composer: AcpComposerViewModel get() = error("Unexpected composer read")
    override fun stopSession() = error("Unexpected stop")
    override fun setSessionConfig(configId: String, value: String) = error("Unexpected config")
    override fun renameSession(title: String) = error("Unexpected rename")
    override fun setArchived(archived: Boolean) = error("Unexpected archive")
    override fun applySessionMetadata(updatedAt: Instant, title: String?, archived: Boolean?) = error("Unexpected metadata write")
    override fun close() = error("The overlay does not own tabs")
}

private class OverlayShell : SidebarShellInteraction {
    override val session = OverlayProcess()
    override val isPlaced = true
}

private class OverlayProcess : AgentShellSession {
    override val sessionId = 1
    override val arguments = ExecCommandArguments("test", name = "Inspect overlay fixture", yieldTimeMillis = 10_000)
    override val completed = MutableStateFlow(false)
    override val exitCode = MutableStateFlow<Int?>(null)
    override suspend fun readOutput(offset: ULong, limit: UInt): Nothing = error("Unexpected shell read")
    var closes = 0
    override fun close() { closes++ }
}

private object OverlayIndex : HistoryIndexInteraction {
    override val target: HistoryIndexTarget get() = error("Arbitration must not read a business child")
    override val isPlaced = true
}
