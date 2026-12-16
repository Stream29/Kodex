package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.application.contract.ApplicationTab

import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.PasteEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.app.faketest.fakeDeleteTestDirectory as deleteTestDirectory
import io.github.stream29.kodex.app.faketest.withFakeKodexApplication
import io.github.stream29.kodex.mcp.contract.*
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.utils.terminaltext.terminalCellWidth
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.*

val settingsLoginLifetimeTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("root uses the full terminal width before and after resize") {
        withSettingsApplication { app ->
            val observedWidth = MutableStateFlow<Int?>(null)
            val sidebar = object : SidebarSettingsViewModel by app.sidebarSettings {
                override fun initializeViewport(columns: Int) {
                    observedWidth.value = columns
                    app.sidebarSettings.initializeViewport(columns)
                }
            }
            runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        SessionTreeCliScreen(app.viewModel, app.newLineKey, sidebar)
                    }
                }
                for ((index, width) in listOf(120, 32, 120).withIndex()) {
                    if (index > 0) {
                        observedWidth.value = null
                        state.size.value = Terminal.Size(width, 40)
                    }
                    awaitRootCondition { observedWidth.value == width }
                    assertEquals(width, observedWidth.value)
                    val groupWidth = minOf(width, 80)
                    val groupLeft = (width - groupWidth) / 2
                    val settingsColumn = groupLeft + groupWidth - 1 - "[Settings]".length
                    val snapshot = awaitRootGeometry(width, groupLeft, settingsColumn)
                    val lines = snapshot.lines()
                    val topBar = lines.first()
                    val toolBar = lines[1]
                    assertTrue(topBar.terminalCellWidth() <= width, snapshot)
                    assertEquals(width, toolBar.terminalCellWidth(), snapshot)
                    assertEquals("[+]", topBar.trim(), snapshot)
                    assertFalse("[Sessions]" in topBar || "[Sess]" in topBar, snapshot)
                    if (width < 40) {
                        assertTrue(toolBar.startsWith("[S]") && toolBar.endsWith("[H] [A] [X]"), snapshot)
                    } else {
                        assertTrue(toolBar.startsWith("[Sessions]") && toolBar.endsWith("[History] [Subagents] [Terminal]"), snapshot)
                    }
                    assertEquals(
                        groupLeft,
                        lines.first { "Start a new session" in it }.indexOf("Start a new session"),
                        snapshot,
                    )
                    assertEquals(
                        settingsColumn,
                        lines.first { "[Settings]" in it }.indexOf("[Settings]"),
                        snapshot,
                    )
                    assertTrue(lines.all { it.terminalCellWidth() <= width }, snapshot)
                }
                state.size.value = Terminal.Size(32, 3)
                val short = awaitRootText("[S]")
                assertEquals("[+]", short.lines().first().trim(), short)
                assertTrue(short.lines()[1].endsWith("[H] [A] [X]"), short)
                assertFalse("Start a new session" in short, short)
            }
        }
    }

    for (unsupportedRight in listOf(ToolWindowId.Preview, ToolWindowId.SessionConfig)) {
        test("saved Files and $unsupportedRight leave no blank gutters and stay in settings") {
            withSettingsApplication { app ->
                app.sidebarSettings.select(ToolWindowId.Files)
                app.sidebarSettings.select(unsupportedRight)
                val saved = withTimeout(5_000) {
                    app.sidebarSettings.state.first {
                        it.activeLeft == ToolWindowId.Files && it.activeRight == unsupportedRight
                    }
                }
                runSettingsRootTest {
                    val width = 120
                    state.size.value = Terminal.Size(width, 40)
                    setContentAndSnapshot { SessionTreeCliScreen(app.viewModel, app.newLineKey, app.sidebarSettings) }

                    // Both sides must leave the full viewport available to the centered 80-column draft.
                    val groupLeft = (width - 80) / 2
                    awaitRootGeometry(width, groupLeft, groupLeft + 80 - 1 - "[Settings]".length)
                    assertEquals(saved, app.sidebarSettings.state.value)
                }
            }
        }
    }

    test("tool windows switch independently and keep the New Session draft") {
        withSettingsApplication { app ->
            val root = object : ApplicationViewModel by app.viewModel {
                override val sessionCatalog = null
                override val schedulesCatalog = null
            }
            val draft = root.newSession
            draft.composer.update("draft kept", 3)
            runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                setContentAndSnapshot { SessionTreeCliScreen(root, app.newLineKey, app.sidebarSettings) }

                clickText(awaitRootText("[Sessions]"), "[Sessions]")
                awaitRootText("Sessions unavailable")
                val initialWidths = app.sidebarSettings.state.value
                assertEquals(ToolWindowId.Sessions, initialWidths.activeLeft)
                assertNull(initialWidths.activeRight)

                clickText(awaitRootText("[History]"), "[History]")
                val history = awaitRootText("No Agent selected")
                assertTrue("History Index" in history && "[History Index]" !in history, history)
                assertEquals(ToolWindowId.HistoryIndex, app.sidebarSettings.state.value.activeRight)

                clickText(awaitRootText("[Terminal]"), "[Terminal]")
                val terminal = awaitRootText("Terminal sessions")
                assertTrue("No Agent selected" in terminal, terminal)
                val switched = app.sidebarSettings.state.value
                assertEquals(ToolWindowId.TerminalSessions, switched.activeRight)
                assertEquals(ToolWindowId.Sessions, switched.activeLeft)
                assertEquals(initialWidths.rightWidth, switched.rightWidth)

                clickText(terminal, "[Schedules]")
                val schedules = awaitRootText("Schedules unavailable")
                assertTrue("Terminal sessions" in schedules, schedules)
                val schedulesWidths = app.sidebarSettings.state.value
                assertEquals(ToolWindowId.Schedules, schedulesWidths.activeLeft)
                assertEquals(ToolWindowId.TerminalSessions, schedulesWidths.activeRight)
                assertEquals(initialWidths.leftWidth, schedulesWidths.leftWidth)
                assertEquals(initialWidths.rightWidth, schedulesWidths.rightWidth)

                clickText(schedules, "[—]")
                awaitRootCondition { app.sidebarSettings.state.value.activeRight == null }
                assertEquals(ToolWindowId.Schedules, app.sidebarSettings.state.value.activeLeft)
                clickText(awaitRootText("[Schedules]"), "[Schedules]")
                awaitRootCondition { app.sidebarSettings.state.value.activeLeft == null }

                assertSame(draft, root.newSession)
                assertEquals(ApplicationTabSelection.NewSession, root.navigation.value.selection)
                assertEquals("draft kept", draft.composer.state.value.text)
                assertEquals(3, draft.composer.state.value.cursorOffset)
            }
        }
    }

    test("Schedules rail opens the live application catalog") {
        withSettingsApplication { app ->
            runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                setContentAndSnapshot { SessionTreeCliScreen(app.viewModel, app.newLineKey, app.sidebarSettings) }
                clickText(awaitRootText("[Schedules]"), "[Schedules]")
                val catalog = awaitRootText("No schedules")
                assertFalse("Schedules unavailable" in catalog, catalog)
                assertEquals(ToolWindowId.Schedules, app.sidebarSettings.state.value.activeLeft)
                assertFalse(requireNotNull(app.viewModel.schedulesCatalog).state.value.loading)
            }
        }
    }

    test("New Session Settings has no target and background close keeps its default page and owner") {
        withSettingsApplication { app ->
            val background = app.viewModel.submitRendererSession("background")
            app.viewModel.openNewSession()
            runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    SessionTreeCliScreen(app.viewModel, app.newLineKey, app.sidebarSettings)
                }
                }
                clickText(awaitRootText("[Settings]"), "[Settings]")
                val popup = assertIs<ApplicationPopupState.Settings>(
                    app.viewModel.popup.first { it is ApplicationPopupState.Settings },
                )
                assertNull(popup.target)
                assertEquals(SettingsPage.NewSession, popup.viewModel.selectedPage.value)
                assertEquals(SessionSettingsDataState.Unavailable, popup.viewModel.session.state.value)
                assertTrue(app.viewModel.closeTab(background))
                assertSame(popup, app.viewModel.popup.value)
                assertEquals(ApplicationTabSelection.NewSession, app.viewModel.navigation.value.selection)
                assertTrue(app.viewModel.navigation.value.tabs.isEmpty())
                clickText(awaitRootText("Current session"), "Current session")
                awaitRootText("No selected session")
                assertEquals(SettingsPage.CurrentSession, popup.viewModel.selectedPage.value)
                assertSame(popup, app.viewModel.popup.value)
            }
        }
    }

    test("root routes singleton cwd picker and exact persisted Settings without rebinding") {
        withSettingsApplication { app ->
            val session = app.viewModel.submitRendererSession("persisted settings target")
            app.viewModel.openNewSession()
            val singleton = app.viewModel.newSession
            singleton.composer.update("retained input", 3)
            runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    SessionTreeCliScreen(app.viewModel, app.newLineKey, app.sidebarSettings)
                }
                }
                val environmentName = singleton.environments.value.firstOrNull {
                    it.environmentId.value == singleton.environmentId.value
                }?.displayName
                val cwdPrefix = "[$environmentName:"
                val draftSnapshot = awaitRootText(cwdPrefix)
                val cwdLine = draftSnapshot.lines().single { cwdPrefix in it }
                val cwdStart = cwdLine.indexOf(cwdPrefix)
                val cwdEnd = cwdLine.indexOf(']', cwdStart)
                assertTrue(cwdEnd > cwdStart, draftSnapshot)
                val cwdButton = cwdLine.substring(cwdStart, cwdEnd + 1)
                // Long temporary paths may be abbreviated, but must retain the directory name.
                val cwdName = Path(assertNotNull(singleton.settings.value.cwd).path).name
                assertTrue(cwdButton.endsWith("$cwdName]"), draftSnapshot)
                assertTrue(cwdStart >= 20, draftSnapshot)
                assertTrue(
                    cwdLine.substring(0, cwdEnd + 1).terminalCellWidth() <= 99,
                    draftSnapshot,
                )
                clickText(draftSnapshot, cwdButton)
                val picker = assertIs<ApplicationPopupState.WorkingDirectory>(
                    app.viewModel.popup.first { it is ApplicationPopupState.WorkingDirectory },
                )
                assertTrue(picker.viewModel.isActive)
                awaitRootText("Select workspace")
                app.viewModel.dismissPopup(picker)
                assertTrue(app.viewModel.selectTab(session))
                clickText(awaitRootText("persisted settings target", absent = "Select workspace"), "[Settings]")
                val settings = assertIs<ApplicationPopupState.Settings>(
                    app.viewModel.popup.first { it is ApplicationPopupState.Settings },
                )
                assertSame(session, settings.target)
                assertEquals(SettingsPage.CurrentSession, settings.viewModel.selectedPage.value)
                awaitRootText("Current session")
                app.viewModel.dismissPopup(settings)
                clickText(awaitRootText("[Sessions]", absent = "Current session"), "[Sessions]")
                clickText(awaitRootText("[+][…]"), "[+]", onLineWith = "[+][…]")
                awaitRootText("retained input")
                assertSame(singleton, app.viewModel.newSession)
                assertEquals(3, singleton.composer.state.value.cursorOffset)
            }
        }
    }

    test("root passes the synchronous revision through a delayed submit and remounts its cleared singleton") {
        withSettingsApplication { app ->
            val singleton = app.viewModel.newSession
            val captured = CompletableDeferred<Long>()
            val release = CompletableDeferred<Unit>()
            val staleFinished = CompletableDeferred<Unit>()
            val root = object : ApplicationViewModel by app.viewModel {
                override suspend fun submitNewSession(expectedRevision: Long): ApplicationTab? {
                    if (!captured.isCompleted) {
                        captured.complete(expectedRevision)
                        release.await()
                        return app.viewModel.submitNewSession(expectedRevision).also {
                            assertNull(it)
                            staleFinished.complete(Unit)
                        }
                    }
                    return app.viewModel.submitNewSession(expectedRevision)
                }
            }
            runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { SessionTreeCliScreen(root, app.newLineKey, app.sidebarSettings) }
                }
                sendPasteEvent(PasteEvent("first revision"))
                awaitRootText("first revision")
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                val revision = awaitRootResult(captured)
                singleton.composer.update("later revision")
                release.complete(Unit)
                withTimeout(2_000) { staleFinished.await() }
                assertTrue(root.navigation.value.tabs.isEmpty())
                assertEquals("later revision", singleton.composer.state.value.text)
                awaitRootText("later revision")
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitRootCondition { root.navigation.value.selectedSession != null }
                val navigation = root.navigation.value
                assertEquals(1, navigation.tabs.size)
                assertEquals("", singleton.composer.state.value.text)
                assertEquals(0, singleton.composer.state.value.cursorOffset)
                clickText(awaitRootText("[Sessions]"), "[Sessions]")
                clickText(awaitRootText("[+][…]"), "[+]", onLineWith = "[+][…]")
                awaitRootText("[Settings]")
                assertEquals(ApplicationTabSelection.NewSession, root.navigation.value.selection)
                assertSame(singleton, root.newSession)
                sendPasteEvent(PasteEvent("next unsent draft"))
                awaitRootText("next unsent draft")
                assertNull(app.viewModel.submitNewSession(revision))
                assertEquals("next unsent draft", singleton.composer.state.value.text)
            }
        }
    }

    test("root live New Session submit reports an ordinary failure once") {
        withSettingsApplication { app ->
            val failure = IllegalStateException("renderer submit failure")
            val reports = mutableListOf<Throwable>()
            val reported = CompletableDeferred<Unit>()
            val root = object : ApplicationViewModel by app.viewModel {
                override suspend fun submitNewSession(expectedRevision: Long): ApplicationTab? =
                    throw failure
            }
            runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    SessionTreeCliScreen(root, app.newLineKey, app.sidebarSettings, onOperationFailure = {
                        reports += it
                        reported.complete(Unit)
                    })
                }
                }
                sendPasteEvent(PasteEvent("keep on failure"))
                awaitRootText("keep on failure")
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitRootResult(reported)
                awaitRootText("keep on failure")
                assertEquals(1, reports.size)
                assertSame(failure, reports.single())
                assertTrue(root.navigation.value.tabs.isEmpty())
            }
        }
    }

    test("root New Session cancellation propagates without an operation failure notification") {
        withSettingsApplication { app ->
            val completed = CompletableDeferred<Unit>()
            val reports = mutableListOf<Throwable>()
            val root = object : ApplicationViewModel by app.viewModel {
                override suspend fun submitNewSession(expectedRevision: Long): ApplicationTab? {
                    try {
                        throw CancellationException("renderer waiter cancelled")
                    } finally {
                        completed.complete(Unit)
                    }
                }
            }
            runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    SessionTreeCliScreen(
                        root, app.newLineKey, app.sidebarSettings,
                        onOperationFailure = { reports += it },
                    )
                }
                }
                sendPasteEvent(PasteEvent("cancelled waiter input"))
                awaitRootText("cancelled waiter input")
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitRootResult(completed)
                awaitRootText("cancelled waiter input")
                assertTrue(reports.isEmpty())
                assertTrue(root.navigation.value.tabs.isEmpty())
            }
        }
    }

    test("root tab identity churn releases departed keys and stale exact close cannot target replacement") {
        withSettingsApplication { app ->
            val root = app.viewModel
            val survivor = root.submitRendererSession("survivor")
            runSettingsRootTest {
                var projection: ApplicationTabBarProjection? = null
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    val current = collectApplicationFrame(root).tabs
                    projection = current
                    Text(current.tabs.joinToString(prefix = "Tabs:[", postfix = "]") { (it.target as PersistedSessionViewModel).rootAgentId.toString() })
                }
                }
                val survivorIdentity = requireNotNull(projection).state.tabs.single().identity
                repeat(40) { index ->
                    val departed = root.submitRendererSession("departed-$index")
                    awaitRootText("Tabs:[${survivor.rootAgentId}, ${departed.rootAgentId}]")
                    val departedIdentity = requireNotNull(projection).state.tabs.last().identity
                    // Retain the original exact target, not the later slot or label.
                    val staleClose: suspend () -> Boolean = { root.closeTab(departed) }
                    assertTrue(root.closeTab(departed))
                    awaitRootText("Tabs:[${survivor.rootAgentId}]")
                    val current = requireNotNull(projection)
                    assertSame(survivor, current.targetFor(survivorIdentity))
                    assertEquals(survivorIdentity, current.state.tabs.single().identity)
                    assertNull(current.targetFor(departedIdentity))
                    val replacement = root.submitRendererSession("replacement-$index")
                    awaitRootText("Tabs:[${survivor.rootAgentId}, ${replacement.rootAgentId}]")
                    val before = root.navigation.value
                    assertFalse(staleClose())
                    assertSame(before, root.navigation.value)
                    assertSame(replacement, root.navigation.value.selectedSession)
                    assertTrue(root.closeTab(replacement))
                    awaitRootText("Tabs:[${survivor.rootAgentId}]")
                }
            }
        }
    }
    for (phase in listOf("prepare", "opener")) {
        test("real root retains exact Settings MCP consumer during gated $phase and Login return") {
            withSettingsApplication { app ->
                runSettingsRootTest {
                    state.size.value = Terminal.Size(120, 40)
                    val ports = RootMcpPorts()
                    if (phase == "prepare") ports.prepareGate = CompletableDeferred()
                    val opening = CompletableDeferred<Unit>()
                    val opened = CompletableDeferred<Unit>()
                    val calls = mutableListOf<String>()
                    withBoundSettings(app, ports) { root, mcp ->
                        setContentAndSnapshot {
                            io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                            SessionTreeCliScreen(root, app.newLineKey, app.sidebarSettings) { url ->
                                calls += url
                                opened.complete(Unit)
                                if (phase == "opener") opening.await()
                                true
                            }
                        }
                        }
                        mcp.details("server")
                        clickText(awaitRootText("[Log in]"), "[Log in]")
                        withTimeout(2_000) { ports.preparing.await() }
                        if (phase == "opener") withTimeout(2_000) { opened.await() }
                        root.owner.viewModel.selectPage(SettingsPage.Providers)
                        clickText(awaitRootText("[+ Add ChatGPT OAuth]"), "[+ Add ChatGPT OAuth]")
                        awaitRootText("Sign in to OpenAI")
                        assertSame(root.owner, assertIs<ApplicationPopupState.Login>(root.popup.value).returnTo)
                        assertFalse(mcp.state.value.closed)
                        assertTrue(ports.logins.all { it.cancellations == 0 })

                        ports.prepareGate?.complete(Unit)
                        withTimeout(2_000) { opened.await() }
                        assertEquals(1, calls.size) // no collector handoff or replay
                        assertEquals(0, ports.logins.single().cancellations)
                        opening.complete(Unit)
                        sendKeyEvent(KeyboardEvent(codepoint = 27))
                        awaitRootText("[+ Add ChatGPT OAuth]")
                        assertSame(root.owner, root.popup.value)
                        assertSame(root.original, app.viewModel.popup.value)
                        assertEquals(0, ports.logins.single().cancellations)
                        assertEquals(1, calls.size)
                        ports.logins.single().completion.complete(Unit)
                        withTimeout(2_000) { ports.logins.single().released.await() }
                    }
                }
            }
        }
    }

    test("real root late opener failure releases only captured attempt after Login return") {
        withSettingsApplication { app ->
            runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                val ports = RootMcpPorts()
                val opening = CompletableDeferred<Unit>()
                val opened = CompletableDeferred<Unit>()
                val secondOpened = CompletableDeferred<Unit>()
                var calls = 0
                withBoundSettings(app, ports) { root, mcp ->
                    setContentAndSnapshot {
                        io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        SessionTreeCliScreen(root, app.newLineKey, app.sidebarSettings) {
                            calls++
                            if (calls == 1) {
                                opened.complete(Unit)
                                opening.await()
                                false
                            } else {
                                secondOpened.complete(Unit)
                                true
                            }
                        }
                    }
                    }
                    mcp.details("server")
                    clickText(awaitRootText("[Log in]"), "[Log in]")
                    withTimeout(2_000) { opened.await() }
                    root.owner.viewModel.selectPage(SettingsPage.Providers)
                    clickText(awaitRootText("[+ Add ChatGPT OAuth]"), "[+ Add ChatGPT OAuth]")
                    awaitRootText("Sign in to OpenAI")
                    ports.logins.first().completion.complete(Unit)
                    withTimeout(2_000) { ports.logins.first().released.await() }
                    sendKeyEvent(KeyboardEvent(codepoint = 27))
                    awaitRootText("[+ Add ChatGPT OAuth]")
                    root.owner.viewModel.selectPage(SettingsPage.Mcp)
                    mcp.details("server")
                    clickText(awaitRootText("[Log in]"), "[Log in]")
                    withTimeout(2_000) { ports.secondPrepared.await() }
                    opening.complete(Unit)
                    withTimeout(2_000) { secondOpened.await() }
                    assertEquals(2, calls)
                    assertEquals(1, ports.logins.first().releases)
                    assertEquals(0, ports.logins.first().cancellations)
                    assertEquals(0, ports.logins.last().cancellations)
                    assertFalse(ports.operationFailure.value)
                }
            }
        }
    }

    test("root renderer removal releases its exact effect but Login transition retains Settings owner") {
        withSettingsApplication { app ->
            runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                val ports = RootMcpPorts()
                val opening = CompletableDeferred<Unit>()
                val opened = CompletableDeferred<Unit>()
                var visible by mutableStateOf(true)
                withBoundSettings(app, ports) { root, mcp ->
                    setContentAndSnapshot {
                        io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        if (visible) SessionTreeCliScreen(root, app.newLineKey, app.sidebarSettings) {
                            opened.complete(Unit)
                            opening.await()
                            true
                        } else Text("root renderer removed")
                    }
                    }
                    mcp.details("server")
                    clickText(awaitRootText("[Log in]"), "[Log in]")
                    withTimeout(2_000) { opened.await() }
                    visible = false
                    awaitRootText("root renderer removed")
                    assertFalse(mcp.state.value.closed)
                    // Whole-renderer removal releases the effect without explicit backend cancel.
                    // It is distinct from Settings -> Login, which keeps the same root mount.
                    withTimeout(2_000) { ports.logins.single().released.await() }
                    assertEquals(1, ports.logins.single().releases)
                    assertEquals(0, ports.logins.single().cancellations)
                    visible = true
                    clickText(awaitRootText("[Log in]"), "[Log in]")
                    withTimeout(2_000) { ports.secondPrepared.await() }
                    root.owner.viewModel.selectPage(SettingsPage.Providers)
                    clickText(awaitRootText("[+ Add ChatGPT OAuth]"), "[+ Add ChatGPT OAuth]")
                    awaitRootText("Sign in to OpenAI")
                    assertSame(root.owner, assertIs<ApplicationPopupState.Login>(root.popup.value).returnTo)
                    assertTrue(root.closeTab(requireNotNull(root.owner.target)))
                    withTimeout(2_000) { mcp.state.first { it.closed } }
                    withTimeout(2_000) { ports.logins.last().released.await() }
                    assertEquals(listOf(1, 1), ports.logins.map { it.releases })
                    assertEquals(listOf(0, 0), ports.logins.map { it.cancellations })
                    assertEquals(ApplicationPopupState.Closed, app.viewModel.popup.value)
                }
            }
        }
    }
}

/**
 * Full production SessionTreeCliScreen and real Application popup commands. Only the MCP port is
 * substituted to gate external OAuth; other Settings children, Login factory and exact owner close
 * are real. The display binding maps the real Settings handle once and maps Login.returnTo back to
 * that same handle. It forwards every owner command to its original, never implements a second
 * navigation or Settings state machine.
 */
private class BoundSettingsRoot(
    private val application: ApplicationViewModel,
    val original: ApplicationPopupState.Settings,
    mcp: McpSettingsViewModel,
) : ApplicationViewModel by application {
    private val global = object : GlobalSettingsViewModel by original.viewModel.global {
        override val mcpSettings = mcp
    }
    val owner = ApplicationPopupState.Settings(original.target,
        object : SettingsViewModel by original.viewModel {
            override val global = this@BoundSettingsRoot.global
            override fun selectPage(page: SettingsPage) {
                if (selectedPage.value == SettingsPage.Mcp && page != SettingsPage.Mcp) mcp.hidePage()
                original.viewModel.selectPage(page)
            }
        },
    )
    override val popup = MutableStateFlow<ApplicationPopupState>(owner)
    private var originalLogin: ApplicationPopupState.Login? = null
    private var displayedLogin: ApplicationPopupState.Login? = null
    override suspend fun openLoginPopup(
        returnTo: ApplicationPopupState.Settings,
        target: io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget,
    ): ApplicationPopupState.Login {
        assertSame(owner, returnTo)
        val actual = application.openLoginPopup(original, target)
        return ApplicationPopupState.Login(actual.viewModel, owner).also {
            originalLogin = actual
            displayedLogin = it
            popup.value = it
        }
    }
    override fun dismissPopup(expected: ApplicationPopupState.Open): Boolean {
        val actual = when {
            expected === owner -> original
            expected === displayedLogin -> requireNotNull(originalLogin)
            else -> return false
        }
        if (!application.dismissPopup(actual)) return false
        popup.value = if (application.popup.value === original) owner else application.popup.value
        return true
    }
    override suspend fun closeTab(target: AgentTabViewModel): Boolean =
        application.closeTab(target).also {
            if (application.popup.value === ApplicationPopupState.Closed) {
                popup.value = ApplicationPopupState.Closed
            }
        }
}

private suspend fun withBoundSettings(
    app: KodexApplication,
    ports: RootMcpPorts,
    block: suspend (BoundSettingsRoot, McpSettingsViewModel) -> Unit,
) = coroutineScope {
    val original = app.viewModel.openSettingsPopup(
        app.viewModel.navigation.value.selectedSession ?: app.viewModel.submitRendererSession("Settings owner"),
        SettingsPage.Mcp,
    )
    val mcp = createMcpSettingsViewModel(ports, this)
    // The injected child is closed by actual Settings owner closure, not renderer disposal.
    val closure = launch {
        original.viewModel.global.mcpSettings.state.first { it.closed }
        mcp.close()
    }
    try {
        block(BoundSettingsRoot(app.viewModel, original, mcp), mcp)
    } finally {
        withContext(NonCancellable) {
            val current = app.viewModel.popup.value
            if (current is ApplicationPopupState.Login) app.viewModel.dismissPopup(current)
            app.viewModel.dismissPopup(original)
            closure.cancelAndJoin()
            mcp.close()
        }
    }
}

internal suspend fun runSettingsRootTest(block: suspend TestMosaic<String>.() -> Unit) =
    withContext(settingsRootDispatcher) {
        runMosaicTest { try { block() } finally { cancel() } }
    }

private class RootMcpPorts : McpSettingsDependencies {
    override val servers = MutableStateFlow(listOf(McpServerSettingsState(
        "server", McpTransportKind.StreamableHttp, true, McpAuthenticationState.LoginRequired,
        McpServerSettingsStatus.AuthenticationBlocked(McpAuthenticationState.LoginRequired),
    )))
    val operationFailure = MutableStateFlow(false)
    val preparing = CompletableDeferred<Unit>()
    val secondPrepared = CompletableDeferred<Unit>()
    var prepareGate: CompletableDeferred<Unit>? = null
    val logins = mutableListOf<Attempt>()
    override suspend fun startLogin(serverName: String, interactionScope: CoroutineScope): McpSettingsLogin {
        preparing.complete(Unit)
        prepareGate?.await()
        return Attempt(serverName).also {
            logins += it
            if (logins.size == 2) secondPrepared.complete(Unit)
        }
    }
    class Attempt(override val serverName: String) : McpSettingsLogin {
        override val authorizationUrl = "https://example.invalid/ephemeral-authorization"
        val completion = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        var cancellations = 0
        var releases = 0
        override suspend fun awaitCompletion() { completion.await() }
        override fun cancel() { cancellations++; cancelled.complete(Unit) }
        override fun release() { releases++; released.complete(Unit) }
    }
    override fun captureEditor(serverName: String?): McpEditHandle? = error("No editor expected")
    override fun captureServer(serverName: String): McpServerHandle? = error("No mutation expected")
    override suspend fun reconnect(serverName: String) = error("No reconnect expected")
    override suspend fun logout(serverName: String) = error("No logout expected")
    override fun reportFailure(failure: Throwable) { operationFailure.value = true }
}

internal suspend fun TestMosaic<String>.clickText(snapshot: String, label: String, onLineWith: String = label) {
    val lines = snapshot.lines()
    val row = lines.indexOfFirst { label in it && onLineWith in it }
    assertTrue(row >= 0, snapshot)
    val column = lines[row].indexOf(label) + 1
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
    sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
    awaitSnapshot()
    repeat(2) { withTimeoutOrNull(50) { awaitSnapshot() } }
}

private suspend fun <T> TestMosaic<String>.awaitRootResult(result: Deferred<T>): T = withTimeout(5_000) {
    awaitRootCondition { result.isCompleted }
    result.await()
}

private suspend fun TestMosaic<String>.awaitRootCondition(condition: () -> Boolean) = withTimeout(5_000) {
    while (!condition()) withTimeoutOrNull(50) { awaitSnapshot() }
}

internal suspend fun TestMosaic<String>.awaitRootText(expected: String, absent: String? = null): String {
    var snapshot = ""
    repeat(8) {
        snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        }
        assertFalse("ephemeral-authorization" in snapshot, snapshot)
        if (expected in snapshot && (absent == null || absent !in snapshot)) return snapshot
    }
    assertTrue(expected in snapshot, "Expected '$expected':\n$snapshot")
    assertTrue(absent == null || absent !in snapshot, "Expected no '$absent':\n$snapshot")
    return snapshot
}

private suspend fun TestMosaic<String>.awaitRootGeometry(
    width: Int,
    groupLeft: Int,
    settingsColumn: Int,
): String {
    var snapshot = ""
    repeat(8) {
        snapshot = try { awaitSnapshot() } catch (_: TimeoutCancellationException) {
            draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
        }
        assertFalse("ephemeral-authorization" in snapshot, snapshot)
        val lines = snapshot.lines()
        if (
            lines.getOrNull(1)?.terminalCellWidth() == width &&
            lines.any { it.indexOf("Start a new session") == groupLeft } &&
            lines.any { it.indexOf("[Settings]") == settingsColumn }
        ) return snapshot
    }
    fail("Expected root width $width, group left $groupLeft, Settings column $settingsColumn:\n$snapshot")
}

private val settingsRootDispatcher = Dispatchers.Default.limitedParallelism(1)

internal suspend fun withSettingsApplication(block: suspend (KodexApplication) -> Unit) =
    withContext(settingsRootDispatcher) {
    val home = Path(SystemTemporaryDirectory, "kodex-settings-root-${Random.nextLong()}")
    try {
        withFakeKodexApplication(
            home = home,
            workingDirectory = home.toString(),
            applicationWidth = 120,
        ) { app -> block(app) }
    } finally { withContext(NonCancellable) { deleteTestDirectory(home) } }
}

internal suspend fun ApplicationViewModel.submitRendererSession(text: String): PersistedSessionViewModel {
    val revision = newSession.composer.update(text)
    val session = assertIs<PersistedSessionViewModel>(assertIs<ApplicationTab.BuiltInAgent>(submitNewSession(revision)).tab)
    val agent = requireNotNull(session.rootAgent.value)
    withTimeout(5_000) {
        // Resume admission can return while the initial idle state is still visible.
        agent.state.first { it == AgentStateSnapshot.AssistantFinal }
        agent.turnState.first { it == TurnState.NotActive }
    }
    return session
}
