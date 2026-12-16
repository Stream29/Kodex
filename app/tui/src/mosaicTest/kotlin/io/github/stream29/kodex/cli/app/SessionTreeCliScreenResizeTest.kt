package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.focus.FocusState
import com.jakewharton.mosaic.focus.focusGroup
import com.jakewharton.mosaic.focus.onFocusChanged
import com.jakewharton.mosaic.layout.clipToBounds
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Layout
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPartition
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.cli.settings.ToolWindowId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val sessionTreeCliScreenResizeTest by testSuite(compartment = { TestCompartment.RealTime }) {
    for (side in SessionSidebarSide.entries) {
        test("$side splitter handles real Escape with ${if (side == SessionSidebarSide.Left) "no focus target" else "focus"}") {
            withSettingsApplication { app ->
                val noFocus = side == SessionSidebarSide.Left
                val id = if (noFocus) ToolWindowId.Sessions else ToolWindowId.TerminalSessions
                app.sidebarSettings.select(id)
                val sidebar = ResizeRecorder(app.sidebarSettings)
                val original = sidebar.width(side)
                var focus = FocusState.Inactive
                runSettingsRootTest {
                    state.size.value = Terminal.Size(Width, Height)
                    setContentAndSnapshot {
                        Box(Modifier.onFocusChanged { focus = it }.focusGroup()) {
                            if (noFocus) {
                                HideTopBar {
                                    SessionTreeCliScreen(loadingRoot(app.viewModel, catalog = null), app.newLineKey, sidebar)
                                }
                            } else SessionTreeCliScreen(loadingRoot(app.viewModel), app.newLineKey, sidebar)
                        }
                    }
                    val label = if (noFocus) LoadingLabel else "Terminal sessions"
                    val oldColumn = if (noFocus) original else Width - original + 1
                    awaitColumn(label, oldColumn)
                    val start = if (noFocus) original - 1 else Width - original
                    val direction = if (noFocus) 1 else -1
                    val y = if (noFocus) 1 else 3
                    pressSplitter(start, y)
                    dragSplitter(start + direction * 5, y)
                    awaitColumn(label, oldColumn + direction * 5)
                    assertEquals(noFocus, focus == FocusState.Inactive)

                    sendKeyEvent(KeyboardEvent(27))
                    dragSplitter(start + direction * 8, y)
                    releaseSplitter(start + direction * 8, y)
                    awaitColumn(label, oldColumn)
                    assertEquals(original, sidebar.width(side))
                    assertTrue(sidebar.commits.isEmpty())
                    assertEquals(noFocus, focus == FocusState.Inactive)
                }
            }
        }
    }

    test("local Options menu opens before captured Drag/Release and keeps its own Escape") {
        withSettingsApplication { app ->
            app.sidebarSettings.select(ToolWindowId.Sessions)
            val sidebar = ResizeRecorder(app.sidebarSettings)
            val original = sidebar.state.value.leftWidth
            val root = loadingRoot(app.viewModel, catalog = requireNotNull(app.viewModel.sessionCatalog))
            runSettingsRootTest {
                state.size.value = Terminal.Size(Width, Height)
                setContentAndSnapshot { SessionTreeCliScreen(root, app.newLineKey, sidebar) }
                awaitColumn(LoadingLabel, original)
                val screen = awaitRootText("[…]")
                val header = screen.lines()[2]
                val option = header.indexOf("[…]") + 1
                assertTrue(option > 0, screen)
                // Pressing a focusable control selects it, but releasing outside does not activate it.
                pressSplitter(option, 2)
                releaseSplitter(original, 2)
                pressSplitter(original - 1, 3)
                dragSplitter(original + 4, 3)
                awaitColumn(LoadingLabel, original + 5)

                sendKeyEvent(KeyboardEvent(13))
                dragSplitter(original + 7, 3)
                releaseSplitter(original + 7, 3)
                awaitRootText("Show archived")
                assertEquals(original, sidebar.state.value.leftWidth)
                assertTrue(sidebar.commits.isEmpty())
                sendKeyEvent(KeyboardEvent(27))
                awaitRootText(LoadingLabel, absent = "Show archived")
                awaitColumn(LoadingLabel, original)
                assertEquals(ToolWindowId.Sessions, sidebar.state.value.activeLeft)
            }
        }
    }

    test("publishing the global Settings modal cancels captured resize and lets the modal consume Escape") {
        withSettingsApplication { app ->
            app.sidebarSettings.select(ToolWindowId.TerminalSessions)
            val sidebar = ResizeRecorder(app.sidebarSettings)
            val original = sidebar.state.value.rightWidth
            val root = loadingRoot(app.viewModel)
            runSettingsRootTest {
                state.size.value = Terminal.Size(Width, Height)
                setContentAndSnapshot { SessionTreeCliScreen(root, app.newLineKey, sidebar) }
                val start = Width - original
                awaitColumn("Terminal sessions", start + 1)
                pressSplitter(start, 3)
                dragSplitter(start - 5, 3)
                awaitColumn("Terminal sessions", start - 4)

                app.viewModel.openSettingsPopup(null, SettingsPage.General)
                dragSplitter(start - 8, 3)
                releaseSplitter(start - 8, 3)
                awaitRootText("General")
                assertTrue(sidebar.commits.isEmpty())
                sendKeyEvent(KeyboardEvent(27))
                awaitRootText("Terminal sessions", absent = "General")
                awaitColumn("Terminal sessions", start + 1)
                assertEquals(ApplicationPopupState.Closed, root.popup.value)
                assertEquals(original, sidebar.state.value.rightWidth)
            }
        }
    }

    test("noninteractive group path hover does not cancel captured resize") {
        withSettingsApplication { app ->
            app.sidebarSettings.select(ToolWindowId.Sessions)
            val sidebar = ResizeRecorder(app.sidebarSettings)
            val original = sidebar.state.value.leftWidth
            val cwd = "/hover-root/path-tail"
            val catalog = requireNotNull(app.viewModel.sessionCatalog)
            val fixedCatalog = object : SessionGroupsViewModel by catalog {
                override val state = MutableStateFlow(catalog.state.value.copy(groups = listOf(
                    UnifiedSessionGroupSummary(
                        "",
                        cwd,
                        mapOf(
                            SessionLifecycleKind.Active to UnifiedSessionGroupPartition(
                                hasRunning = false,
                                hasError = false,
                                latestUpdatedAt = null,
                            ),
                        ),
                    ),
                )))
            }
            val root = loadingRoot(app.viewModel, catalog = fixedCatalog)
            runSettingsRootTest {
                state.size.value = Terminal.Size(Width, Height)
                setContentAndSnapshot { SessionTreeCliScreen(root, app.newLineKey, sidebar) }
                awaitColumn(LoadingLabel, original)
                val screen = awaitRootText("path-tail")
                val row = screen.lines().indexOfFirst { "path-tail" in it }
                pressSplitter(original - 1, row)
                sendMouseEvent(MouseEvent(4, row, MouseEvent.Type.Motion))
                awaitRootText(cwd)
                dragSplitter(original + 4, row)
                releaseSplitter(original + 4, row)
                awaitColumn(LoadingLabel, original + 5)
                withTimeout(5_000) {
                    while (sidebar.state.value.leftWidth != original + 5) {
                        withTimeoutOrNull(100) { awaitSnapshot() }
                    }
                }
                assertEquals(listOf(SessionSidebarSide.Left to original + 5), sidebar.commits)
                assertEquals(original + 5, sidebar.state.value.leftWidth)
            }
        }
    }

    test("idle Docked Subagents stays open on Escape with its collapse button focused") {
        withSettingsApplication { app ->
            app.sidebarSettings.select(ToolWindowId.Subagents)
            val root = loadingRoot(app.viewModel)
            runSettingsRootTest {
                state.size.value = Terminal.Size(Width, Height)
                setContentAndSnapshot { SessionTreeCliScreen(root, app.newLineKey, app.sidebarSettings) }
                val before = awaitRootText("[—]")
                val column = before.lines()[2].lastIndexOf("[—]") + 1
                assertTrue(column > 0, before)
                pressSplitter(column, 2)
                releaseSplitter(Width - app.sidebarSettings.state.value.rightWidth - 1, 2)
                sendKeyEvent(KeyboardEvent(27))
                withTimeoutOrNull(200) { awaitSnapshot() }
                assertEquals(ToolWindowId.Subagents, app.sidebarSettings.state.value.activeRight)
                assertTrue("[—]" in draw().render(AnsiLevel.NONE, false))
            }
        }
    }
}

/** Clip only the toolbars out of the focus/hit tree; keep the real main surface and splitter. */
@Composable
private fun HideTopBar(content: @Composable () -> Unit) {
    Layout(
        modifier = Modifier.width(Width).height(Height - 3).clipToBounds(),
        content = content,
    ) { children, constraints ->
        val screen = children.single().measure(constraints.copy(minHeight = 0, maxHeight = Height - 1))
        layout(screen.width, screen.height - 2) { screen.place(0, -2) }
    }
}

private fun loadingRoot(
    app: ApplicationViewModel,
    catalog: SessionGroupsViewModel? = app.sessionCatalog,
): ApplicationViewModel {
    val tab = object : AgentTabViewModel, ExecutionSettingsEditor by app.newSession {
        override val agentId = AgentId(1)
        override val role = MutableStateFlow<AgentTabRole>(AgentTabRole.Resolving)
        override val running = MutableStateFlow(false)
        override val settings: Nothing get() = error("No settings on an unresolved tab")
        override val name = MutableStateFlow("Loading fixture")
        override val agent = MutableStateFlow<AgentViewModel?>(null)
        override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(
            PersistedSessionLifecycleState.Failed(LoadingLabel),
        )
        override suspend fun rename(name: String): Nothing = error("Cannot rename an unresolved tab")
        override suspend fun shutdown() = Unit
        override fun close() = Unit
    }
    return object : ApplicationViewModel by app {
        override val sessionCatalog = catalog
        override val navigation = MutableStateFlow(
            ApplicationNavigationState(listOf(ApplicationTab.BuiltInAgent(tab)), ApplicationTabSelection.SelectedTab(0)),
        )
    }
}

private class ResizeRecorder(private val delegate: SidebarSettingsViewModel) : SidebarSettingsViewModel by delegate {
    val commits = mutableListOf<Pair<SessionSidebarSide, Int>>()

    fun width(side: SessionSidebarSide): Int = when (side) {
        SessionSidebarSide.Left -> state.value.leftWidth
        SessionSidebarSide.Right -> state.value.rightWidth
    }

    override suspend fun resizeLeft(columns: Int) {
        commits += SessionSidebarSide.Left to columns
        delegate.resizeLeft(columns)
    }

    override suspend fun resizeRight(columns: Int) {
        commits += SessionSidebarSide.Right to columns
        delegate.resizeRight(columns)
    }
}

private suspend fun TestMosaic<String>.awaitColumn(label: String, column: Int) {
    var latest = ""
    val found = withTimeoutOrNull(5_000) {
        fun visibleAt(text: String): Boolean = text.lines().any { it.indexOf(label) == column }
        latest = draw().render(AnsiLevel.NONE, false)
        while (!visibleAt(latest)) {
            withTimeoutOrNull(100) { awaitSnapshot() }
            latest = draw().render(AnsiLevel.NONE, false)
        }
        true
    }
    assertTrue(
        found == true,
        "Expected '$label' at column $column; actual=${latest.lines().firstOrNull { label in it }?.indexOf(label)}\n$latest",
    )
}

private fun TestMosaic<String>.pressSplitter(x: Int, y: Int) =
    sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Press, MouseEvent.Button.Left))

private fun TestMosaic<String>.dragSplitter(x: Int, y: Int) =
    sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Drag, MouseEvent.Button.Left))

private fun TestMosaic<String>.releaseSplitter(x: Int, y: Int) =
    sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Release))

private const val Width = 120
private const val Height = 40
private const val LoadingLabel = "Main surface"
