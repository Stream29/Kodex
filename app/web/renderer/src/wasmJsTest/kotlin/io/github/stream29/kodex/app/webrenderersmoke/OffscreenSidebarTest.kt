@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.ui.compose.captureComposeShellOutputPlacement
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryIndexRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionSidebarRenderer
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.cli.historyindex.HistoryIndexMenuContent
import io.github.stream29.kodex.cli.historyindex.HistoryIndexMenuOpening
import io.github.stream29.kodex.cli.settings.SidebarContent
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlin.test.*
import kotlin.time.Instant

val offscreenSidebarTest by testSuite {
    for (side in SessionSidebarSide.entries) {
        test("terminal inspector wraps and follows safe output in ${side.name.lowercase()} sidebar") { offscreenTest {
            val narrow = side == SessionSidebarSide.Left
            val width = if (narrow) 320 else 920
            val height = if (narrow) 240 else 480
            val title = "读取终端 🧪 " + "long intent ".repeat(22).trimEnd()
            val shell = SidebarTestShell(32, "long fixture command " + "word ".repeat(30), title)
            val payload = (1..100).joinToString("") { "record $it 终端\n" }.encodeToByteArray()
            shell.output.value = payload
            val registry = MutableStateFlow(terminalMap(shell))
            val agent = SidebarTestAgent(registry)
            var visible by mutableStateOf(true)
            var overlays: ApplicationOverlayState? = null
            val scene = OffscreenScene.create(width = width, height = height) {
                MaterialTheme(colorScheme = if (narrow) darkColorScheme() else lightColorScheme()) {
                    val state = rememberApplicationOverlays(
                        agent, SidebarContent.TerminalSessions, SidebarContent.TerminalSessions, ApplicationPopupState.Closed,
                    )
                    overlays = state
                    val renderer = rememberComposeSessionSidebarRenderer(
                        onOpenShellMenu = { state.openMenu(ApplicationOverlayMenu.Shell(side, it)) },
                    )
                    Box(Modifier.fillMaxWidth().height(120.dp)) {
                        Box(Modifier.width((width / 2).dp).align(
                            if (side == SessionSidebarSide.Left) androidx.compose.ui.Alignment.TopStart
                            else androidx.compose.ui.Alignment.TopEnd,
                        )) {
                            if (visible) SessionSidebarContent(side, SidebarContent.TerminalSessions, agent, renderer, {})
                        }
                    }
                    ApplicationSidebarOverlaysContent(
                        state, agent, renderer, rememberComposeHistoryIndexRenderer(), isSideVisible = { visible },
                    )
                }
            }
            try {
                scene.settle { scene.hasDescription(shell.description) }
                assertTrue(scene.hasText(title))
                assertFalse(scene.hasText(shell.command))
                assertEquals(0, shell.readCount)
                scene.secondaryShell(32)
                scene.settle { scene.hasText("View output") && scene.hasText("Kill terminal") && scene.hasText("Terminal: ${shell.id.value}") }
                assertTrue(scene.hasText("Environment: ${shell.environmentName}"))
                assertTrue(scene.hasText(shell.command))
                assertEquals(0, shell.readCount)
                scene.click("View output")
                scene.settle { scene.hasTerminalOutput(title) && scene.hasText("record 100 终端") }
                assertTrue(scene.text("Back").boundsInWindow.bottom <= height)
                assertTrue(scene.nodes().single { it.config.getOrNull(SemanticsProperties.PaneTitle) == title }.boundsInWindow.right <= width)
                scene.key(Key.PageUp)
                scene.settle { scene.hasDescription("Scroll to latest") && !scene.hasText("record 100 终端") }
                shell.output.value = payload + "new tail\n".encodeToByteArray()
                // The reader keeps collecting without moving the reader's viewport.
                val count = shell.readCount
                scene.advance()
                assertEquals(count, shell.readCount)
                assertFalse(scene.hasText("new tail"))
                scene.clickDescription("Scroll to latest")
                scene.settle { scene.hasText("new tail") && !scene.hasDescription("Scroll to latest") }
                scene.escape()
                scene.settle("Escape restores the running terminal menu") { scene.hasText("View output") && !scene.hasTerminalOutput(title) }
                assertIs<ApplicationOverlayMenu.Shell>(overlays?.menu)
                val stopped = shell.readCount
                delay(225)
                assertEquals(stopped, shell.readCount)
                scene.click("View output")
                scene.settle { scene.hasText("new tail") }
                shell.lifecycle.value = TerminalLifecycle.Exited(12)
                scene.settle("final output remains after row exit") {
                    scene.hasTerminalOutput(title) && scene.hasText("Exit code 12") && scene.hasText("new tail") &&
                        scene.hasDescription(shell.description)
                }
                assertIs<ApplicationOverlayMenu.ShellOutput>(overlays?.menu)
                registry.value = emptyMap()
                scene.settle { overlays?.menu == null && !scene.hasTerminalOutput(title) }
                assertEquals(0, shell.closeCount)
                scene.frame()
            } finally { scene.close() }
        } }
    }

    test("an inspector survives opposite hover but stops reading when its side or root opening is replaced") { offscreenTest {
        val shell = SidebarTestShell(32, "old registration", "Inspect original registration")
        val agent = SidebarTestAgent(MutableStateFlow(terminalMap(shell)))
        var visible by mutableStateOf(true)
        var overlays: ApplicationOverlayState? = null
        var row: SidebarShellRowInteraction? = null
        var released = 0
        shell.read = { _, _ ->
            try { kotlinx.coroutines.awaitCancellation() } finally { released++ }
        }
        val scene = OffscreenScene.create {
            val state = rememberApplicationOverlays(agent, SidebarContent.TerminalSessions, SidebarContent.HistoryIndex, ApplicationPopupState.Closed)
            overlays = state
            val product = rememberComposeSessionSidebarRenderer(
                onOpenShellMenu = { state.openMenu(ApplicationOverlayMenu.Shell(SessionSidebarSide.Left, it)) },
            )
            val renderer = object : SessionSidebarRenderer by product {
                @Composable override fun rememberShellInteraction(side: SessionSidebarSide, session: AgentTerminal): SidebarShellRowInteraction =
                    product.rememberShellInteraction(side, session).also { row = it }
            }
            if (visible) SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {})
            ApplicationSidebarOverlaysContent(state, agent, renderer, rememberComposeHistoryIndexRenderer(), isSideVisible = { visible })
        }
        try {
            scene.settle { scene.hasDescription(shell.description) }
            scene.secondaryShell(32)
            scene.settle { scene.hasText("View output") }
            scene.click("View output")
            scene.settle { shell.readCount == 1 && scene.hasTerminalOutput("Inspect original registration") }
            val opening = assertIs<ApplicationOverlayMenu.ShellOutput>(overlays?.menu)
            val state = assertNotNull(overlays)
            state.hoverChanged(ApplicationOverlayHover.Shell(SessionSidebarSide.Right, assertNotNull(row)), true)
            assertSame(opening, state.menu)
            assertNull(state.hover)
            visible = false
            scene.settle { released == 1 && !scene.hasTerminalOutput("Inspect original registration") && state.menu == null }
            visible = true
            scene.settle { scene.hasDescription(shell.description) }
            scene.secondaryShell(32)
            scene.settle { scene.hasText("View output") }
            scene.click("View output")
            scene.settle { shell.readCount == 2 }
            state.openMenu(ApplicationOverlayMenu.Shell(SessionSidebarSide.Right, SidebarShellMenuOpening(assertNotNull(row))))
            scene.settle { released == 2 && !scene.hasTerminalOutput("Inspect original registration") }
            assertEquals(0, shell.closeCount)
        } finally { scene.close() }
    } }

    test("disposed shell anchor rejects a retained keyboard menu origin") { offscreenTest {
        val shell = SidebarTestShell(19, "retained anchor")
        val agent = SidebarTestAgent(MutableStateFlow(terminalMap(shell)))
        var show by mutableStateOf(true)
        var row: SidebarShellRowInteraction? = null
        val openings = mutableListOf<SidebarShellMenuOpening>()
        val scene = OffscreenScene.create(width = 320, height = 160) {
            val graphical = rememberComposeSessionSidebarRenderer(onOpenShellMenu = openings::add)
            val renderer = object : SessionSidebarRenderer by graphical {
                @Composable override fun rememberShellInteraction(side: SessionSidebarSide, session: AgentTerminal): SidebarShellRowInteraction =
                    graphical.rememberShellInteraction(side, session).also { row = it }
            }
            if (show) SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {})
        }
        try {
            scene.settle { scene.hasDescription(shell.description) }
            assertTrue(assertNotNull(scene.shellNodes(19).single().config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.key(Key.Menu)
            scene.settle { openings.size == 1 }
            show = false
            scene.settle { !scene.hasDescription(shell.description) }
            assertFalse(assertNotNull(row).isPlaced)
            assertNotNull(row).emitMenu()
            assertEquals(1, openings.size)
            assertEquals(0, shell.closeCount)
        } finally { scene.close() }
    } }

    for (side in SessionSidebarSide.entries) {
        test("sidebar header naturally tabs through exact side collapse side=$side") { offscreenTest {
            var collapsed = false
            val scene = OffscreenScene.create(width = 320, height = 120) {
                rememberComposeSessionSidebarRenderer().Header(side, SidebarContent.None, "None") { collapsed = true }
            }
            fun focused(description: String) = scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true &&
                    it.config.getOrNull(SemanticsProperties.Focused) == true
            }
            try {
                val collapse = "Collapse ${side.name.lowercase()} sidebar"
                scene.settle { scene.hasDescription(collapse) }
                scene.key(Key.Tab)
                scene.settle { focused(collapse) }
                scene.key(Key.Enter)
                assertTrue(collapsed)
            } finally { scene.close() }
        } }
    }

    test("shell summary preserves a name's own status-like character") { offscreenTest {
        val shell = SidebarTestShell(23, "private command", "● user intent")
        val agent = SidebarTestAgent(MutableStateFlow(terminalMap(shell)))
        val scene = OffscreenScene.create(width = 320, height = 160) {
            Box(Modifier.fillMaxWidth().height(120.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, rememberComposeSessionSidebarRenderer(), {})
            }
        }
        try {
            scene.settle { scene.hasText("● user intent") }
            assertEquals("running", scene.shellNodes(23).single().config.getOrNull(SemanticsProperties.StateDescription))
            assertFalse(scene.hasText("● ● user intent"))
        } finally { scene.close() }
    } }

    test("shell row primary click opens read-only output directly while menu keeps close action") { offscreenTest {
        val command = "echo first\n  echo second\n" + "complete-command ".repeat(30)
        val shell = SidebarTestShell(19, command, "Named terminal")
        val payload = "direct output line\n".encodeToByteArray()
        shell.read = { offset, limit ->
            val start = offset.toInt()
            val end = minOf(payload.size, start + limit.toInt())
            StdoutSlice(payload.copyOfRange(start, end), byteArrayOf(), 0u, offset, end.toULong(), payload.size.toULong())
        }
        val agent = SidebarTestAgent(MutableStateFlow(terminalMap(shell)))
        var overlays: ApplicationOverlayState? = null
        val scene = OffscreenScene.create(width = 320, height = 240) {
            val state = rememberApplicationOverlays(agent, SidebarContent.TerminalSessions, SidebarContent.None, ApplicationPopupState.Closed)
            overlays = state
            val renderer = rememberComposeSessionSidebarRenderer(
                onShellHoverChanged = { origin, entered -> state.hoverChanged(ApplicationOverlayHover.Shell(SessionSidebarSide.Left, origin), entered) },
                onOpenShellOutput = { opening ->
                    captureComposeShellOutputPlacement(opening)?.let { placement ->
                        state.openDirectShellOutput(ApplicationOverlayMenu.Shell(SessionSidebarSide.Left, opening), agent, placement)
                    }
                },
                onOpenShellMenu = { state.openMenu(ApplicationOverlayMenu.Shell(SessionSidebarSide.Left, it)) },
            )
            Box(Modifier.fillMaxWidth().height(120.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {})
            }
            ApplicationSidebarOverlaysContent(state, agent, renderer, rememberComposeHistoryIndexRenderer())
        }
        try {
            scene.settle { scene.hasDescription("Open menu for terminal ${shell.id.value}") }
            val row = scene.shellNodes(19).single()
            assertEquals("View output", row.config.getOrNull(SemanticsActions.OnClick)?.label)
            assertEquals("running", row.config.getOrNull(SemanticsProperties.StateDescription))
            val summary = "Named terminal"
            assertTrue(scene.hasText(summary))
            assertFalse(scene.hasText("● $summary"), "The status indicator must not be part of the command text.")
            assertTrue(row.boundsInRoot.height <= 32f)
            val unfocused = scene.frame()
            assertTrue(assertNotNull(row.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.settle { scene.shellNodes(19).single().config.getOrNull(SemanticsProperties.Focused) == true }
            assertFalse(unfocused.contentEquals(scene.frame()), "Keyboard focus must be visible on the row.")

            scene.clickDescription(shell.description)
            scene.settle("primary click opens read-only output") {
                scene.hasTerminalOutput(summary) && scene.hasText("direct output line") && scene.hasText("Dismiss")
            }
            assertEquals(false, assertIs<ApplicationOverlayMenu.ShellOutput>(overlays?.menu).returnToMenu)
            assertEquals(0, shell.closeCount)
            scene.click("Dismiss")
            scene.settle("dismiss closes direct output without opening context menu") {
                assertNotNull(overlays).menu == null && !scene.hasTerminalOutput(summary) && !scene.hasText("Kill terminal")
            }
            assertEquals(0, shell.closeCount)

            val readsBeforeMenu = shell.readCount
            assertTrue(assertNotNull(scene.shellNodes(19).single().config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.settle { scene.shellNodes(19).single().config.getOrNull(SemanticsProperties.Focused) == true }
            scene.key(Key.Menu)
            scene.settle { scene.hasText("Terminal: ${shell.id.value}") && scene.hasText("View output") && scene.hasText("Kill terminal") }
            assertTrue(scene.hasText(command))
            assertTrue(scene.text("Kill terminal").boundsInWindow.bottom <= 240)
            scene.escape()
            scene.settle { assertNotNull(overlays).menu == null && scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(shell.description) == true &&
                    it.config.getOrNull(SemanticsProperties.Focused) == true
            } }
            assertEquals(0, shell.closeCount)
            val action = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Open menu for terminal ${shell.id.value}") == true
            }
            assertTrue(assertNotNull(action.config.getOrNull(SemanticsActions.OnClick)?.action).invoke())
            scene.settle { assertNotNull(overlays).menu != null && scene.hasText("Terminal: ${shell.id.value}") }
            assertTrue(scene.hasText(command))
            scene.escape()
            scene.settle { assertNotNull(overlays).menu == null }
            scene.key(Key.F10, shift = true)
            scene.settle { assertNotNull(overlays).menu != null && scene.hasText("Terminal: ${shell.id.value}") }
            assertEquals(readsBeforeMenu, shell.readCount)
            scene.key(Key.Tab)
            scene.key(Key.Enter)
            scene.settle { shell.closeCount == 1 && assertNotNull(overlays).menu == null }
            scene.frame()
        } finally { scene.close() }
    } }

    test("both sidebars group Running and Recent, newest first, without closing borrowed terminals") { offscreenTest {
        val first = SidebarTestShell(1, "first")
        val second = SidebarTestShell(9, "second")
        val retained = SidebarTestShell(5, "retained").also { it.lifecycle.value = TerminalLifecycle.Killed }
        val registry = MutableStateFlow(terminalMap(second, retained, first))
        val agent = SidebarTestAgent(registry)
        val scene = OffscreenScene.create {
            val renderer = rememberComposeSessionSidebarRenderer()
            Row(Modifier.fillMaxWidth().height(260.dp)) {
                Box(Modifier.width(340.dp)) { SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {}) }
                Box(Modifier.width(340.dp)) { SessionSidebarContent(SessionSidebarSide.Right, SidebarContent.TerminalSessions, agent, renderer, {}) }
            }
        }
        try {
            scene.settle { scene.shellNodes(1).size == 2 && scene.shellNodes(9).size == 2 }
            assertTrue(scene.hasText("Running") && scene.hasText("Recent") && scene.hasText("killed"))
            assertEquals(2, scene.shellNodes(5).size)
            assertTrue(scene.shellNodes(9).first().boundsInWindow.top < scene.shellNodes(1).first().boundsInWindow.top)
            first.lifecycle.value = TerminalLifecycle.Exited(5)
            scene.settle { scene.shellNodes(1).size == 2 && scene.hasText("exit 5") }
            assertEquals(2, scene.shellNodes(9).size)
            assertEquals(3, registry.value.size)
            registry.value = emptyMap()
            scene.settle { scene.shellNodes(9).isEmpty() && scene.hasText("No terminal sessions") }
            assertEquals(0, first.closeCount + second.closeCount + retained.closeCount + agent.closeCount)
            scene.frame()
        } finally { scene.close() }
        assertEquals(0, first.closeCount + second.closeCount + retained.closeCount + agent.closeCount)
    } }

    test("invalidated Shell menu returns focus to its sidebar entry") { offscreenTest {
        val shell = SidebarTestShell(19, "echo focused")
        val registry = MutableStateFlow(terminalMap(shell))
        val agent = SidebarTestAgent(registry)
        var overlays: ApplicationOverlayState? = null
        val scene = OffscreenScene.create {
            val state = rememberApplicationOverlays(agent, SidebarContent.TerminalSessions, SidebarContent.None, ApplicationPopupState.Closed)
            overlays = state
            val renderer = rememberComposeSessionSidebarRenderer(
                onOpenShellMenu = { state.openMenu(ApplicationOverlayMenu.Shell(SessionSidebarSide.Left, it)) },
            )
            Box(Modifier.width(320.dp).height(160.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {})
            }
            ApplicationSidebarOverlaysContent(state, agent, renderer, rememberComposeHistoryIndexRenderer())
        }
        try {
            scene.settle { scene.hasDescription(shell.description) }
            val row = scene.shellNodes(19).single()
            assertTrue(assertNotNull(row.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.key(Key.Menu)
            scene.settle { scene.hasText("Kill terminal") }
            registry.value = emptyMap()
            scene.settle { assertNotNull(overlays).menu == null && !scene.hasDescription(shell.description) && scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Collapse left sidebar") == true &&
                    it.config.getOrNull(SemanticsProperties.Focused) == true
            } }
            assertEquals(0, shell.closeCount)
        } finally { scene.close() }
    } }

    test("invalidated Index menu returns focus to its sidebar entry") { offscreenTest {
        val index = IndexRenderFixture(listOf(1))
        val agent = SidebarTestAgent(MutableStateFlow(emptyMap()), index)
        var opening by mutableStateOf<HistoryIndexMenuOpening?>(null)
        val scene = OffscreenScene.create {
            val renderer = rememberComposeSessionSidebarRenderer(onOpenIndexMenu = { opening = it })
            Box(Modifier.width(320.dp).height(160.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.HistoryIndex, agent, renderer, {})
            }
            val current = opening
            val indexRenderer = rememberComposeHistoryIndexRenderer()
            HistoryIndexMenuContent(current, indexRenderer) { if (opening === current) opening = null }
        }
        try {
            scene.settle { scene.hasDescription("History index 1") }
            val row = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History index 1") == true
            }
            assertTrue(assertNotNull(row.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.key(Key.Menu)
            scene.settle { scene.hasText("Go to") }
            index.window.value = index.window.value.copy(generation = 8, entries = emptyList())
            scene.settle { opening == null && !scene.hasDescription("History index 1") && scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Collapse left sidebar") == true &&
                    it.config.getOrNull(SemanticsProperties.Focused) == true
            } }
            assertTrue(index.scrolled.isEmpty())
        } finally { scene.close(); index.close() }
    } }

    test("sidebar switches exact borrowed Index and None and emits collapse only") { offscreenTest {
        val shell = SidebarTestShell(1, "command")
        val index = IndexRenderFixture(listOf(3))
        val agent = SidebarTestAgent(MutableStateFlow(terminalMap(shell)), index)
        var content by mutableStateOf(SidebarContent.TerminalSessions)
        var collapses = 0
        val scene = OffscreenScene.create {
            val renderer = rememberComposeSessionSidebarRenderer()
            Box(Modifier.width(340.dp).height(260.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, content, agent, renderer, { collapses++ })
            }
        }
        try {
            scene.settle { scene.hasDescription(shell.description) }
            content = SidebarContent.HistoryIndex
            scene.settle { scene.hasText("Row 3") && scene.shellNodes(1).isEmpty() }
            content = SidebarContent.None
            scene.settle { !scene.hasText("Row 3") }
            scene.clickDescription("Collapse left sidebar")
            assertEquals(1, collapses)
            assertEquals(0, shell.closeCount + agent.closeCount)
            assertTrue(index.isActive)
            scene.frame()
        } finally { scene.close(); index.close() }
    } }

    test("terminal hover retains metadata and drained output after exit until directory removal") { offscreenTest {
        val command = "echo first\n  echo second\n" + "x".repeat(300)
        val shell = SidebarTestShell(42, command, "Live terminal", "/tmp/example", "/bin/bash")
        val registry = MutableStateFlow(terminalMap(shell))
        val agent = SidebarTestAgent(registry)
        var overlays: ApplicationOverlayState? = null
        val scene = OffscreenScene.create {
            val state = rememberApplicationOverlays(agent, SidebarContent.TerminalSessions, SidebarContent.None, ApplicationPopupState.Closed)
            overlays = state
            val renderer = rememberComposeSessionSidebarRenderer(
                onShellHoverChanged = { origin, entered -> state.hoverChanged(ApplicationOverlayHover.Shell(SessionSidebarSide.Left, origin), entered) },
            )
            Box(Modifier.width(320.dp).height(120.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {})
            }
            ApplicationSidebarOverlaysContent(state, agent, renderer, rememberComposeHistoryIndexRenderer())
        }
        try {
            scene.settle { scene.hasDescription(shell.description) }
            scene.scene.sendPointerEvent(PointerEventType.Move, scene.shellNodes(42).single().boundsInWindow.center)
            scene.advance()
            assertEquals(0, shell.readCount)
            assertFalse(scene.hasText(command))
            scene.settle { scene.hasText(command) && scene.hasText("Terminal: ${shell.id.value}") && scene.hasText("Waiting for output…") }
            assertTrue(scene.hasText("Environment: ${shell.environmentName}"))
            assertTrue(scene.hasText("Workdir: /tmp/example"))
            assertTrue(scene.hasText("Shell: /bin/bash"))
            val hover = assertIs<ApplicationOverlayHover.Shell>(assertNotNull(overlays).hover)
            assertSame(shell, hover.interaction.session)
            overlays.popupHoverChanged(hover, true)
            shell.output.value = "new line\n".encodeToByteArray()
            scene.settle { scene.hasText("new line") }
            shell.lifecycle.value = TerminalLifecycle.Exited(0)
            scene.settle { scene.hasText("Status: exit 0") && scene.hasText("new line") && overlays.hover === hover }
            registry.value = emptyMap()
            scene.settle { overlays.hover == null && !scene.hasText(command) }
            assertEquals(0, shell.closeCount)
        } finally { scene.close() }
    } }

    test("terminal hover releases its reader on pointer exit and same-id replacement") { offscreenTest {
        val shell = SidebarTestShell(42, "captured command", workdir = "")
        val replacement = SidebarTestShell(42, "replacement command")
        var cancelled = 0
        shell.read = { _, _ ->
            try { awaitCancellation() } finally { cancelled++ }
        }
        val registry = MutableStateFlow(terminalMap(shell))
        val agent = SidebarTestAgent(registry)
        var overlays: ApplicationOverlayState? = null
        val scene = OffscreenScene.create {
            val state = rememberApplicationOverlays(agent, SidebarContent.TerminalSessions, SidebarContent.None, ApplicationPopupState.Closed)
            overlays = state
            val renderer = rememberComposeSessionSidebarRenderer(
                onShellHoverChanged = { origin, entered -> state.hoverChanged(ApplicationOverlayHover.Shell(SessionSidebarSide.Left, origin), entered) },
            )
            Box(Modifier.width(320.dp).height(120.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {})
            }
            ApplicationSidebarOverlaysContent(state, agent, renderer, rememberComposeHistoryIndexRenderer())
        }
        try {
            scene.settle { scene.hasDescription(shell.description) }
            fun enter() = scene.scene.sendPointerEvent(PointerEventType.Move, scene.shellNodes(42).single().boundsInWindow.center)
            enter()
            scene.settle { scene.hasText("captured command") && shell.readCount == 1 }
            assertTrue(scene.hasText("Workdir: "))
            assertFalse(scene.hasText("Shell: "))
            scene.scene.sendPointerEvent(PointerEventType.Move, Offset(0f, 0f))
            scene.settle { cancelled == 1 && overlays?.hover == null && !scene.hasText("captured command") }
            enter()
            scene.settle { scene.hasText("captured command") && shell.readCount == 2 }
            registry.value = terminalMap(replacement)
            scene.settle { cancelled == 2 && overlays?.hover == null && !scene.hasText("captured command") }
            assertEquals(0, replacement.readCount)
            assertEquals(0, shell.closeCount + replacement.closeCount)
        } finally { scene.close() }
    } }

    test("a retained menu exposes View output only and rejects an old Kill callback") { offscreenTest {
        val captured = SidebarTestShell(7, "old", "Same intent")
        val replacement = SidebarTestShell(8, "new", "Same intent")
        val registry = MutableStateFlow(terminalMap(captured, replacement))
        val ownerAgent = SidebarTestAgent(registry)
        var overlays: ApplicationOverlayState? = null
        var close: (() -> Unit)? = null
        val scene = OffscreenScene.create {
            val state = rememberApplicationOverlays(ownerAgent, SidebarContent.TerminalSessions, SidebarContent.None, ApplicationPopupState.Closed)
            overlays = state
            val graphical = rememberComposeSessionSidebarRenderer(
                onOpenShellMenu = { state.openMenu(ApplicationOverlayMenu.Shell(SessionSidebarSide.Left, it)) },
            )
            val renderer = object : SessionSidebarRenderer by graphical {
                @Composable override fun ShellMenu(
                    opening: SidebarShellMenuOpening, preview: SidebarTerminalPreview, onDismiss: () -> Unit, onKill: (() -> Unit)?,
                    onViewOutput: (() -> Unit)?,
                ) { close = onKill; graphical.ShellMenu(opening, preview, onDismiss, onKill, onViewOutput) }
            }
            Box(Modifier.width(320.dp).height(120.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, ownerAgent, renderer, {})
            }
            ApplicationSidebarOverlaysContent(state, ownerAgent, renderer, rememberComposeHistoryIndexRenderer())
        }
        try {
            scene.settle { scene.hasDescription(captured.description) }
            scene.secondaryShell(7)
            scene.settle { scene.hasText("Kill terminal") }
            scene.click("Kill terminal")
            scene.settle { assertNotNull(overlays).menu == null }
            assertEquals(1, captured.closeCount)
            assertEquals(0, replacement.closeCount)
            scene.secondaryShell(7)
            scene.settle { scene.hasText("Kill terminal") }
            val staleClose = assertNotNull(close)
            captured.lifecycle.value = TerminalLifecycle.Killed
            scene.settle {
                overlays?.menu is ApplicationOverlayMenu.Shell && scene.hasText("Status: killed") &&
                    scene.hasText("View output") && !scene.hasText("Kill terminal")
            }
            staleClose()
            assertEquals(1, captured.closeCount)
            assertEquals(0, replacement.closeCount)
            registry.value = terminalMap(replacement)
            scene.settle { overlays?.menu == null }
            scene.frame()
        } finally { scene.close() }
    } }
}

private fun OffscreenScene.hasTerminalOutput(title: String): Boolean =
    nodes().any { it.config.getOrNull(SemanticsProperties.PaneTitle) == title }

internal class SidebarTestShell(
    index: Int, override val command: String, override val name: String = "Run terminal fixture",
    workdir: String? = null, override val shell: String? = null,
) : AgentTerminal {
    override val id = fixtureTerminalRef(index)
    override val createdAt = Instant.fromEpochMilliseconds(index.toLong())
    override val hardDeadlineAt: Instant? = null
    override val environmentId = "fixture"
    override val environmentName = "Fixture environment"
    override val cwd = workdir ?: "/work"
    override val lifecycle = MutableStateFlow<TerminalLifecycle>(TerminalLifecycle.Running)
    val description: String get() = "Terminal: ${id.value}, Environment: $environmentName"
    val output = MutableStateFlow(ByteArray(0))
    var read: (suspend (ULong, UInt) -> StdoutSlice)? = null
    var readCount = 0
        private set
    override fun followOutput(offset: ULong) = flow {
        readCount++
        val custom = read
        if (custom != null) {
            emit(EnvironmentTerminalOutputFrame(id, lifecycle.value, custom(offset, Int.MAX_VALUE.toUInt())))
        } else {
            var cursor = offset
            combine(output, lifecycle, ::Pair).transformWhile { (bytes, phase) ->
                val end = bytes.size.toULong()
                val slice = StdoutSlice(bytes.copyOfRange(cursor.toInt(), bytes.size), ByteArray(0), 0uL, cursor, end, end)
                cursor = end
                emit(EnvironmentTerminalOutputFrame(id, phase, slice))
                phase == TerminalLifecycle.Running
            }.collect { emit(it) }
        }
    }
    var closeCount = 0
    override fun kill() { closeCount++ }
}

private fun fixtureTerminalRef(index: Int): EnvironmentTerminalRef {
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    return EnvironmentTerminalRef("${alphabet[index / 4]}${alphabet[(index % 4) * 16]}${"A".repeat(20)}")
}

internal fun terminalMap(vararg terminals: AgentTerminal): Map<EnvironmentTerminalRef, AgentTerminal> =
    terminals.associateBy(AgentTerminal::id)

/** Test-only borrowed owner; missing observations fail rather than fabricating product state. */
internal open class SidebarTestAgent(
    sessions: StateFlow<Map<EnvironmentTerminalRef, AgentTerminal>> = MutableStateFlow(emptyMap()),
    override val historyIndex: HistoryIndexViewModel = IndexRenderFixture(emptyList()),
) : AgentViewModel {
    override val terminals = object : AgentTerminalRegistry { override val terminals = sessions }
    var closeCount = 0
    override fun close() { closeCount++ }
    override val composer: ComposerViewModel get() = unused()
    override val history: AgentHistoryViewModel get() = unused()
    override val runtimeConfiguration: RuntimeConfigurationViewModel get() = unused()
    override val requestUserInput: RequestUserInputViewModel = IdleSidebarRequestUserInputViewModel
    override val state: StateFlow<AgentStateSnapshot> = MutableStateFlow(AgentStateSnapshot.Empty)
    override val turnState: StateFlow<TurnState> = MutableStateFlow(TurnState.NotActive)
    override val head: StateFlow<TimelineHead> = MutableStateFlow(TimelineHead(RevertClock(0), -1))
    override val timelineCommandInProgress: StateFlow<Boolean> = MutableStateFlow(false)
    override val tokenCount: StateFlow<Long?> get() = unused()
    override val pendingSteer: StateFlow<List<AgentCommit.Steerable>> get() = unused()
    override val historyAction: StateFlow<AgentHistoryActionState> get() = unused()
    override val lifecycle: StateFlow<AgentLifecycleState> = MutableStateFlow(AgentLifecycleState.Open)
    override val settings: StateFlow<KodexAgentSettings> get() = unused()
    override val models: StateFlow<List<ModelInfo>> get() = unused()
    override suspend fun updateModel(model: OpenAiModelId): Unit = unused()
    override suspend fun updateWorkingDirectory(workingDirectory: String): Unit = unused()
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort): Unit = unused()
    override suspend fun updateServiceTier(serviceTier: ServiceTier): Unit = unused()
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode): Unit = unused()
    override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier): Unit = unused()
    override fun resume(): Unit = unused()
    override fun cancel(): Unit = unused()
    override fun clearPending(): Unit = unused()
    override fun forceCompact(): Unit = unused()
    override fun requestHistoryRevert(untilExclusive: Int, expectedGeneration: Long): Long = unused()
    override suspend fun forkHistory(untilExclusive: Int, expectedGeneration: Long): io.github.stream29.kodex.agentstorage.cleanmodels.AgentId = unused()
    override suspend fun revertHistory(untilExclusive: Int, expectedGeneration: Long): Unit = unused()
    override fun dismissHistoryRevert(requestId: Long): Unit = unused()
    override fun confirmHistoryRevert(requestId: Long): Unit = unused()
    private fun unused(): Nothing = error("Unexpected Agent API in Sidebar fixture")
}

private object IdleSidebarRequestUserInputViewModel : RequestUserInputViewModel {
    override val state: StateFlow<RequestUserInputState> = MutableStateFlow(RequestUserInputState.Idle)
    override fun selectOption(askId: io.github.stream29.kodex.agentstorage.cleanmodels.AskId, questionId: String, label: String) = false
    override fun selectOther(askId: io.github.stream29.kodex.agentstorage.cleanmodels.AskId, questionId: String) = false
    override fun updateFreeForm(askId: io.github.stream29.kodex.agentstorage.cleanmodels.AskId, questionId: String, text: String) = false
    override suspend fun submit(askId: io.github.stream29.kodex.agentstorage.cleanmodels.AskId, expectedRevision: Long) = Unit
    override fun close() = Unit
}

private fun OffscreenScene.shellNodes(index: Int) = nodes().filter {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { desc ->
        desc.startsWith("Terminal: ${fixtureTerminalRef(index).value}, Environment: ")
    } == true
}

private fun OffscreenScene.secondaryShell(index: Int) {
    val position = shellNodes(index).single().boundsInWindow.center
    scene.sendPointerEvent(PointerEventType.Press, position, buttons = PointerButtons(isSecondaryPressed = true), button = PointerButton.Secondary)
    scene.sendPointerEvent(PointerEventType.Release, position, buttons = PointerButtons(), button = PointerButton.Secondary)
}
