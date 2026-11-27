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
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryIndexRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionSidebarRenderer
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.cli.historyindex.HistoryIndexMenuContent
import io.github.stream29.kodex.cli.historyindex.HistoryIndexMenuOpening
import io.github.stream29.kodex.cli.settings.SidebarContent
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path
import kotlin.test.*

val offscreenSidebarTest by testSuite {
    for (side in SessionSidebarSide.entries) {
        test("terminal inspector wraps and follows safe output in ${side.name.lowercase()} sidebar") { offscreenTest {
            val narrow = side == SessionSidebarSide.Left
            val width = if (narrow) 320 else 920
            val height = if (narrow) 240 else 480
            val title = "读取终端 🧪 " + "long intent ".repeat(22).trimEnd()
            val shell = SidebarTestShell(32, "long fixture command " + "word ".repeat(30), title)
            val payload = (1..100).joinToString("") { "record $it 终端\n" }.encodeToByteArray()
            var source = payload
            shell.read = { offset, limit ->
                val start = offset.toInt()
                val end = minOf(source.size, start + limit.toInt())
                StdoutSlice(source.copyOfRange(start, end), byteArrayOf(), 0u, offset, end.toULong(), source.size.toULong())
            }
            val registry = MutableStateFlow<Map<Int, AgentShellSession>>(mapOf(32 to shell))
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
                scene.settle { scene.hasDescription("Shell session 32") }
                assertTrue(scene.hasText(title))
                assertFalse(scene.hasText(shell.arguments.command))
                assertEquals(0, shell.readCount)
                scene.secondaryShell(32)
                scene.settle { scene.hasText("View output") && scene.hasText("Close session") && scene.hasText("Terminal #32") }
                assertFalse(scene.hasText(shell.arguments.command))
                assertEquals(0, shell.readCount)
                scene.click("View output")
                scene.settle { scene.hasTerminalOutput(title) && scene.hasText("record 100 终端") }
                assertTrue(scene.text("Back").boundsInWindow.bottom <= height)
                assertTrue(scene.nodes().single { it.config.getOrNull(SemanticsProperties.PaneTitle) == title }.boundsInWindow.right <= width)
                scene.key(Key.PageUp)
                scene.settle { scene.hasDescription("Scroll to latest") && !scene.hasText("record 100 终端") }
                source = payload + "new tail\n".encodeToByteArray()
                // The reader keeps collecting without moving the reader's viewport.
                val count = shell.readCount
                scene.settle { shell.readCount > count && !scene.hasText("new tail") }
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
                shell.exitCode.value = 12
                shell.completed.value = true
                scene.settle("final output remains after row exit") {
                    scene.hasTerminalOutput(title) && scene.hasText("Exit code 12") && scene.hasText("new tail") &&
                        !scene.hasDescription("Shell session 32")
                }
                assertIs<ApplicationOverlayMenu.ShellOutput>(overlays?.menu)
                scene.click("Back")
                scene.settle { overlays?.menu == null && !scene.hasText("Close session") }
                assertEquals(0, shell.closeCount)
                scene.frame()
            } finally { scene.close() }
        } }
    }

    test("an inspector survives opposite hover but stops reading when its side or root opening is replaced") { offscreenTest {
        val shell = SidebarTestShell(32, "old registration", "Inspect original registration")
        val agent = SidebarTestAgent(MutableStateFlow(mapOf(32 to shell)))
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
                @Composable override fun rememberShellInteraction(side: SessionSidebarSide, session: AgentShellSession): SidebarShellRowInteraction =
                    product.rememberShellInteraction(side, session).also { row = it }
            }
            if (visible) SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {})
            ApplicationSidebarOverlaysContent(state, agent, renderer, rememberComposeHistoryIndexRenderer(), isSideVisible = { visible })
        }
        try {
            scene.settle { scene.hasDescription("Shell session 32") }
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
            scene.settle { scene.hasDescription("Shell session 32") }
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
        val agent = SidebarTestAgent(MutableStateFlow(mapOf(19 to shell)))
        var show by mutableStateOf(true)
        var row: SidebarShellRowInteraction? = null
        val openings = mutableListOf<SidebarShellMenuOpening>()
        val scene = OffscreenScene.create(width = 320, height = 160) {
            val graphical = rememberComposeSessionSidebarRenderer(onOpenShellMenu = openings::add)
            val renderer = object : SessionSidebarRenderer by graphical {
                @Composable override fun rememberShellInteraction(side: SessionSidebarSide, session: AgentShellSession): SidebarShellRowInteraction =
                    graphical.rememberShellInteraction(side, session).also { row = it }
            }
            if (show) SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {})
        }
        try {
            scene.settle { scene.hasDescription("Shell session 19") }
            assertTrue(assertNotNull(scene.shellNodes(19).single().config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.key(Key.Menu)
            scene.settle { openings.size == 1 }
            show = false
            scene.settle { !scene.hasDescription("Shell session 19") }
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
                if (side == SessionSidebarSide.Right) {
                    scene.settle { focused("Sidebar content right") }
                    scene.key(Key.Tab)
                }
                scene.settle { focused(collapse) }
                scene.key(Key.Enter)
                assertTrue(collapsed)
            } finally { scene.close() }
        } }
    }

    test("right sidebar choice uses keyboard focus and emits only its exact side") { offscreenTest {
        val choices = mutableListOf<Pair<SessionSidebarSide, SidebarContent>>()
        val scene = OffscreenScene.create(width = 360, height = 240) {
            rememberComposeSessionSidebarRenderer(onSelectContent = { side, choice -> choices += side to choice })
                .Header(SessionSidebarSide.Right, SidebarContent.None, "None") {}
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> =
            listOf(node) + node.children.flatMap(::descendants)
        fun option(label: String) = scene.nodes().first { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                node.config.getOrNull(SemanticsProperties.Selected) != null &&
                descendants(node).any { child ->
                    child.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
                }
        }
        try {
            scene.settle { scene.hasDescription("Sidebar content right") }
            scene.clickDescription("Sidebar content right")
            scene.settle { scene.hasText("Terminal sessions") }
            scene.settle { option("None").config.getOrNull(SemanticsProperties.Focused) == true }
            scene.key(Key.DirectionDown)
            scene.settle { option("Terminal sessions").config.getOrNull(SemanticsProperties.Focused) == true }
            assertTrue(choices.isEmpty())
            scene.key(Key.Enter)
            scene.settle { choices.size == 1 && !scene.hasText("Terminal sessions") }
            assertEquals(listOf(SessionSidebarSide.Right to SidebarContent.TerminalSessions), choices)
            fun triggerFocused() = scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Sidebar content right") == true &&
                    it.config.getOrNull(SemanticsProperties.Focused) == true
            }
            scene.settle { triggerFocused() }
            scene.key(Key.Spacebar)
            scene.settle { option("None").config.getOrNull(SemanticsProperties.Focused) == true }
            scene.escape()
            scene.settle { !scene.hasText("Terminal sessions") && triggerFocused() }
            assertEquals(1, choices.size)
        } finally { scene.close() }
    } }

    test("shell summary preserves a name's own status-like character") { offscreenTest {
        val shell = SidebarTestShell(23, "private command", "● user intent")
        val agent = SidebarTestAgent(MutableStateFlow(mapOf(23 to shell)))
        val scene = OffscreenScene.create(width = 320, height = 160) {
            Box(Modifier.fillMaxWidth().height(120.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, rememberComposeSessionSidebarRenderer(), {})
            }
        }
        try {
            scene.settle { scene.hasText("● user intent") }
            assertEquals("Running", scene.shellNodes(23).single().config.getOrNull(SemanticsProperties.StateDescription))
            assertFalse(scene.hasText("● ● user intent"))
        } finally { scene.close() }
    } }

    test("shell row has no primary action and keyboard and semantic menus show only compact metadata and actions") { offscreenTest {
        val command = "echo first\n  echo second\n" + "complete-command ".repeat(30)
        val shell = SidebarTestShell(19, command, "Named terminal")
        val agent = SidebarTestAgent(MutableStateFlow(mapOf(19 to shell)))
        var overlays: ApplicationOverlayState? = null
        val scene = OffscreenScene.create(width = 320, height = 240) {
            val state = rememberApplicationOverlays(agent, SidebarContent.TerminalSessions, SidebarContent.None, ApplicationPopupState.Closed)
            overlays = state
            val renderer = rememberComposeSessionSidebarRenderer(
                onShellHoverChanged = { origin, entered -> state.hoverChanged(ApplicationOverlayHover.Shell(SessionSidebarSide.Left, origin), entered) },
                onOpenShellMenu = { state.openMenu(ApplicationOverlayMenu.Shell(SessionSidebarSide.Left, it)) },
            )
            Box(Modifier.fillMaxWidth().height(120.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {})
            }
            ApplicationSidebarOverlaysContent(state, agent, renderer, rememberComposeHistoryIndexRenderer())
        }
        try {
            scene.settle { scene.hasDescription("Open menu for shell session 19") }
            assertFalse(scene.hasDescription("Actions for shell session 19"))
            val row = scene.shellNodes(19).single()
            assertNull(row.config.getOrNull(SemanticsActions.OnClick))
            assertEquals("Running", row.config.getOrNull(SemanticsProperties.StateDescription))
            val summary = "Named terminal"
            assertTrue(scene.hasText(summary))
            assertFalse(scene.hasText("● $summary"), "The status indicator must not be part of the command text.")
            assertTrue(row.boundsInRoot.height <= 32f)
            val unfocused = scene.frame()
            assertTrue(assertNotNull(row.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.settle { scene.shellNodes(19).single().config.getOrNull(SemanticsProperties.Focused) == true }
            assertFalse(unfocused.contentEquals(scene.frame()), "Keyboard focus must be visible on the row.")
            scene.key(Key.Menu)
            scene.settle { scene.hasText("Terminal #19") && scene.hasText("View output") && scene.hasText("Close session") }
            assertFalse(scene.hasText(command))
            assertTrue(scene.text("Close session").boundsInWindow.bottom <= 240)
            scene.escape()
            scene.settle { assertNotNull(overlays).menu == null && scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Shell session 19") == true &&
                    it.config.getOrNull(SemanticsProperties.Focused) == true
            } }
            assertEquals(0, shell.closeCount)
            val action = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Open menu for shell session 19") == true
            }
            assertTrue(assertNotNull(action.config.getOrNull(SemanticsActions.OnClick)?.action).invoke())
            scene.settle { assertNotNull(overlays).menu != null && scene.hasText("Terminal #19") }
            assertFalse(scene.hasText(command))
            scene.escape()
            scene.settle { assertNotNull(overlays).menu == null }
            scene.key(Key.F10, shift = true)
            scene.settle { assertNotNull(overlays).menu != null && scene.hasText("Terminal #19") }
            assertEquals(0, shell.readCount)
            scene.key(Key.Tab)
            scene.key(Key.Enter)
            scene.settle { shell.closeCount == 1 && assertNotNull(overlays).menu == null }
            scene.frame()
        } finally { scene.close() }
    } }

    test("both shared bodies sort and filter exact Shell handles without closing the registry or Agent") { offscreenTest {
        val first = SidebarTestShell(1, "first")
        val second = SidebarTestShell(9, "second")
        val retained = SidebarTestShell(5, "retained").also { it.completed.value = true }
        val registry = MutableStateFlow<Map<Int, AgentShellSession>>(linkedMapOf(9 to second, 5 to retained, 1 to first))
        val agent = SidebarTestAgent(registry)
        val exited = mutableListOf<SidebarShellInteraction>()
        val scene = OffscreenScene.create {
            val renderer = rememberComposeSessionSidebarRenderer(onShellHoverChanged = { origin, entered -> if (!entered) exited += origin })
            Row(Modifier.fillMaxWidth().height(260.dp)) {
                Box(Modifier.width(340.dp)) { SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {}) }
                Box(Modifier.width(340.dp)) { SessionSidebarContent(SessionSidebarSide.Right, SidebarContent.TerminalSessions, agent, renderer, {}) }
            }
        }
        try {
            scene.settle { scene.shellNodes(1).size == 2 && scene.shellNodes(9).size == 2 }
            assertTrue(scene.shellNodes(5).isEmpty())
            assertTrue(scene.shellNodes(1).first().boundsInWindow.top < scene.shellNodes(9).first().boundsInWindow.top)
            first.completed.value = true
            scene.settle { scene.shellNodes(1).isEmpty() && exited.count { it.session === first } == 2 }
            assertEquals(2, scene.shellNodes(9).size)
            assertEquals(3, registry.value.size)
            second.completed.value = true
            scene.settle { scene.shellNodes(9).isEmpty() && scene.hasText("No running terminal sessions") }
            assertEquals(0, first.closeCount + second.closeCount + retained.closeCount + agent.closeCount)
            scene.frame()
        } finally { scene.close() }
        assertEquals(0, first.closeCount + second.closeCount + retained.closeCount + agent.closeCount)
    } }

    test("invalidated Shell menu returns focus to its sidebar entry") { offscreenTest {
        val shell = SidebarTestShell(19, "echo focused")
        val agent = SidebarTestAgent(MutableStateFlow(mapOf(19 to shell)))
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
            scene.settle { scene.hasDescription("Shell session 19") }
            val row = scene.shellNodes(19).single()
            assertTrue(assertNotNull(row.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.key(Key.Menu)
            scene.settle { scene.hasText("Close session") }
            shell.completed.value = true
            scene.settle { assertNotNull(overlays).menu == null && !scene.hasDescription("Shell session 19") && scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Sidebar content left") == true &&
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
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Sidebar content left") == true &&
                    it.config.getOrNull(SemanticsProperties.Focused) == true
            } }
            assertTrue(index.scrolled.isEmpty())
        } finally { scene.close(); index.close() }
    } }

    test("controlled content menu switches exact borrowed Index and None and emits collapse only") { offscreenTest {
        val shell = SidebarTestShell(1, "command")
        val index = IndexRenderFixture(listOf(3))
        val agent = SidebarTestAgent(MutableStateFlow(mapOf(1 to shell)), index)
        var content by mutableStateOf(SidebarContent.TerminalSessions)
        val choices = mutableListOf<Pair<SessionSidebarSide, SidebarContent>>()
        var collapses = 0
        val scene = OffscreenScene.create {
            val renderer = rememberComposeSessionSidebarRenderer(onSelectContent = { side, chosen ->
                choices += side to chosen
                content = chosen
            })
            Box(Modifier.width(340.dp).height(260.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, content, agent, renderer, { collapses++ })
            }
        }
        try {
            scene.settle { scene.hasDescription("Shell session 1") }
            scene.clickDescription("Sidebar content left")
            scene.settle { scene.hasText("History Index") }
            fun descendants(node: SemanticsNode): List<SemanticsNode> =
                listOf(node) + node.children.flatMap(::descendants)
            val option = scene.nodes().first { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    descendants(node).any { child ->
                        child.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "History Index" } == true
                    }
            }
            assertTrue(option.boundsInWindow.height in 32f..40f, "Sidebar choice must use compact row geometry.")
            assertEquals(false, option.config.getOrNull(SemanticsProperties.Selected))
            scene.click("History Index")
            scene.settle { scene.hasText("Row 3") && scene.shellNodes(1).isEmpty() }
            assertEquals(listOf(SessionSidebarSide.Left to SidebarContent.HistoryIndex), choices)
            scene.clickDescription("Sidebar content left")
            scene.settle { scene.hasText("None") }
            scene.click("None")
            scene.settle { !scene.hasText("Row 3") }
            assertEquals(SessionSidebarSide.Left to SidebarContent.None, choices.last())
            scene.clickDescription("Collapse left sidebar")
            assertEquals(1, collapses)
            assertEquals(0, shell.closeCount + agent.closeCount)
            assertTrue(index.isActive)
            scene.frame()
        } finally { scene.close(); index.close() }
    } }

    test("terminal hover renders full command, metadata and live output; exit cancels the suspended read") { offscreenTest {
        val command = "echo first\n  echo second\n" + "x".repeat(300)
        val shell = SidebarTestShell(42, command, "Live terminal", "/tmp/example", Shell(ShellType.Bash, Path("/bin/bash")))
        var source = byteArrayOf()
        var blocked = false
        var cancelled = false
        val newest = "new line\n".encodeToByteArray()
        shell.read = { offset, limit ->
            if (source.size == newest.size && offset == newest.size.toULong()) {
                blocked = true
                try { awaitCancellation() } finally { cancelled = true }
            }
            val start = offset.toInt()
            val end = minOf(start + limit.toInt(), source.size)
            StdoutSlice(source.copyOfRange(start, end), byteArrayOf(), 0u, offset, end.toULong(), source.size.toULong())
        }
        val agent = SidebarTestAgent(MutableStateFlow(mapOf(42 to shell)))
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
            scene.settle { scene.hasDescription("Shell session 42") }
            scene.scene.sendPointerEvent(PointerEventType.Move, scene.shellNodes(42).single().boundsInWindow.center)
            scene.advance()
            assertEquals(0, shell.readCount)
            assertFalse(scene.hasText(command))
            scene.settle { scene.hasText(command) && scene.hasText("Terminal #42") && scene.hasText("Waiting for output…") }
            assertTrue(scene.hasText("Workdir: /tmp/example"))
            assertTrue(scene.hasText("Shell: /bin/bash"))
            assertSame(shell, assertIs<ApplicationOverlayHover.Shell>(assertNotNull(overlays).hover).interaction.session)
            source = newest
            scene.settle { scene.hasText("new line") && scene.hasText("Reading output…") && blocked }
            shell.exitCode.value = 0
            shell.completed.value = true
            scene.settle { cancelled && assertNotNull(overlays).hover == null && !scene.hasText(command) }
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
        val registry = MutableStateFlow<Map<Int, AgentShellSession>>(mapOf(42 to shell))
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
            scene.settle { scene.hasDescription("Shell session 42") }
            fun enter() = scene.scene.sendPointerEvent(PointerEventType.Move, scene.shellNodes(42).single().boundsInWindow.center)
            enter()
            scene.settle { scene.hasText("captured command") && shell.readCount == 1 }
            assertFalse(scene.hasText("Workdir: "))
            assertFalse(scene.hasText("Shell: "))
            scene.scene.sendPointerEvent(PointerEventType.Move, Offset(0f, 0f))
            scene.settle { cancelled == 1 && overlays?.hover == null && !scene.hasText("captured command") }
            enter()
            scene.settle { scene.hasText("captured command") && shell.readCount == 2 }
            registry.value = mapOf(42 to replacement)
            scene.settle { cancelled == 2 && overlays?.hover == null && !scene.hasText("captured command") }
            assertEquals(0, replacement.readCount)
            assertEquals(0, shell.closeCount + replacement.closeCount)
        } finally { scene.close() }
    } }

    test("menu closes its captured handle rather than an equal-id replacement and stale completion rejects Close") { offscreenTest {
        val captured = SidebarTestShell(7, "old", "Same intent")
        val replacement = SidebarTestShell(7, "new", "Same intent")
        val registry = MutableStateFlow<Map<Int, AgentShellSession>>(mapOf(7 to captured))
        val ownerAgent = SidebarTestAgent(MutableStateFlow(mapOf(7 to captured)))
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
                    opening: SidebarShellMenuOpening, sessionId: Int, label: String, onDismiss: () -> Unit, onClose: () -> Unit,
                    onViewOutput: (() -> Unit)?,
                ) { close = onClose; graphical.ShellMenu(opening, sessionId, label, onDismiss, onClose, onViewOutput) }
            }
            Box(Modifier.width(320.dp).height(120.dp)) {
                SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, ownerAgent, renderer, {})
            }
            ApplicationSidebarOverlaysContent(state, ownerAgent, renderer, rememberComposeHistoryIndexRenderer())
        }
        try {
            scene.settle { scene.hasDescription("Shell session 7") }
            scene.secondaryShell(7)
            scene.settle { scene.hasText("Close session") }
            registry.value = mapOf(7 to replacement)
            assertSame(replacement, registry.value[7])
            scene.click("Close session")
            scene.settle { assertNotNull(overlays).menu == null }
            assertEquals(1, captured.closeCount)
            assertEquals(0, replacement.closeCount)
            scene.secondaryShell(7)
            scene.settle { scene.hasText("Close session") }
            val staleClose = assertNotNull(close)
            captured.completed.value = true
            scene.settle { assertNotNull(overlays).menu == null && !scene.hasText("Close session") }
            staleClose()
            assertEquals(1, captured.closeCount)
            assertEquals(0, replacement.closeCount)
            scene.frame()
        } finally { scene.close() }
    } }
}

private fun OffscreenScene.hasTerminalOutput(title: String): Boolean =
    nodes().any { it.config.getOrNull(SemanticsProperties.PaneTitle) == title }

internal class SidebarTestShell(
    override val sessionId: Int, command: String, name: String = "Run terminal fixture", workdir: String? = null, shell: Shell? = null,
) : AgentShellSession {
    override val arguments = ExecCommandArguments(command, name = name, workdir = workdir, shell = shell, yieldTimeMillis = 10_000)
    override val completed = MutableStateFlow(false)
    override val exitCode = MutableStateFlow<Int?>(null)
    var read: suspend (ULong, UInt) -> StdoutSlice = { _, _ -> error("Unexpected shell read") }
    var readCount = 0
        private set
    override suspend fun readOutput(offset: ULong, limit: UInt): StdoutSlice {
        readCount++
        return read(offset, limit)
    }
    var closeCount = 0
    override fun close() { closeCount++ }
}

/** Test-only borrowed owner; missing observations fail rather than fabricating product state. */
internal open class SidebarTestAgent(
    sessions: StateFlow<Map<Int, AgentShellSession>> = MutableStateFlow(emptyMap()),
    override val historyIndex: HistoryIndexViewModel = IndexRenderFixture(emptyList()),
) : AgentViewModel {
    override val shellSessions = object : AgentShellSessionRegistry { override val activeSessions = sessions }
    var closeCount = 0
    override fun close() { closeCount++ }
    override val composer: ComposerViewModel get() = unused()
    override val history: AgentHistoryViewModel get() = unused()
    override val runtimeConfiguration: RuntimeConfigurationViewModel get() = unused()
    override val requestUserInput: RequestUserInputViewModel get() = unused()
    override val state: StateFlow<AgentStateValue> get() = unused()
    override val running: StateFlow<Boolean> get() = unused()
    override val latestIndex: StateFlow<Int> get() = unused()
    override val tokenCount: StateFlow<Long?> get() = unused()
    override val pendingSteer: StateFlow<List<AgentCommit.Steerable>> get() = unused()
    override val historyAction: StateFlow<AgentHistoryActionState> get() = unused()
    override val lifecycle: StateFlow<AgentLifecycleState> = MutableStateFlow(AgentLifecycleState.Open)
    override val settings: StateFlow<KodexAgentSettings> get() = unused()
    override val models: StateFlow<List<ModelInfo>> get() = unused()
    override suspend fun updateModel(model: OpenAiModelId): Unit = unused()
    override suspend fun updateWorkingDirectory(workingDirectory: Path): Unit = unused()
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort): Unit = unused()
    override suspend fun updateServiceTier(serviceTier: ServiceTier): Unit = unused()
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode): Unit = unused()
    override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier): Unit = unused()
    override suspend fun submit(content: List<ContentItem>): Unit = unused()
    override fun resume(): Unit = unused()
    override fun cancel(): Unit = unused()
    override fun clearPending(): Unit = unused()
    override fun forceCompact(): Unit = unused()
    override suspend fun rename(name: String): Unit = unused()
    override fun requestHistoryRevert(untilExclusive: Int, expectedGeneration: Long): Long = unused()
    override suspend fun forkHistory(untilExclusive: Int, expectedGeneration: Long): io.github.stream29.kodex.agentstorage.cleanmodels.AgentId = unused()
    override suspend fun revertHistory(untilExclusive: Int, expectedGeneration: Long): Unit = unused()
    override fun dismissHistoryRevert(requestId: Long): Unit = unused()
    override fun confirmHistoryRevert(requestId: Long): Unit = unused()
    private fun unused(): Nothing = error("Unexpected Agent API in Sidebar fixture")
}

private fun OffscreenScene.shellNodes(index: Int) = nodes().filter {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Shell session $index") == true
}

private fun OffscreenScene.secondaryShell(index: Int) {
    val position = shellNodes(index).single().boundsInWindow.center
    scene.sendPointerEvent(PointerEventType.Press, position, buttons = PointerButtons(isSecondaryPressed = true), button = PointerButton.Secondary)
    scene.sendPointerEvent(PointerEventType.Release, position, buttons = PointerButtons(), button = PointerButton.Secondary)
}
