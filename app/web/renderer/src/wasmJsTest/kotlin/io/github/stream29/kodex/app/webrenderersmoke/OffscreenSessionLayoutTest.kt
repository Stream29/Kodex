@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.app.acp.AcpComposerState
import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.ui.BrowserUiRenderer
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.WithBrowserComponentRenderers
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.ComposeAcpSession
import io.github.stream29.kodex.app.ui.compose.ComposeAcpSessionState
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.StatusItemPosition
import io.github.stream29.kodex.app.ui.compose.statusItemPositions
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.browser.document
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement
import kotlin.math.roundToInt
import kotlin.test.*

val offscreenSessionLayoutTest by testSuite {
    test("ACP browser editor admits offline submissions only when the composer can submit") { offscreenTest {
        val acp = AcpTabProbe()
        val session = checkNotNull(acp.state.value.session)
        acp.state.value = acp.state.value.copy(session = session.copy(state = AcpSessionStateValue.Detached(), online = false))
        val draft = "Queue this offline"
        acp.composer.state.value = AcpComposerState(draft, cursorOffset = draft.length, revision = 7)
        val host = document.createElement("div") as HTMLElement
        host.style.cssText = "position:fixed;left:0;top:0;width:640px;height:600px;opacity:0;pointer-events:none"
        document.body!!.appendChild(host)
        var mounted by mutableStateOf(true)
        try {
            ComposeViewport(host) {
                WithBrowserComponentRenderers {
                    MaterialTheme {
                        if (mounted) ComposeAcpSession(acp, remember { ComposeAcpSessionState() }, NewLineKey.Enter) {}
                    }
                }
            }
            withTimeout(10_000) { while (sessionLayoutInput(host)?.value != draft) delay(20) }
            val input = assertNotNull(sessionLayoutInput(host))
            assertFalse(input.readOnly)
            pressAcpSubmitKey(input)
            assertTrue(acp.composer.submissions.isEmpty())

            acp.composer.state.value = acp.composer.state.value.copy(canSubmit = true)
            pressAcpSubmitKey(input)
            assertEquals(listOf(7L), acp.composer.submissions)
        } finally {
            mounted = false
            try { withTimeout(5_000) { while (sessionLayoutInput(host) != null) delay(20) } }
            finally { host.remove() }
        }
    } }

    test("Composer keeps Model and Questions together when only Model fits beside the actions") {
        assertEquals(
            listOf(StatusItemPosition(0, 0), StatusItemPosition(0, 1), StatusItemPosition(92, 1)),
            statusItemPositions(listOf(120, 84, 80), canvasWidth = 304, settingsWidth = 80, gap = 8, runtimePairStart = 1),
        )
    }

    test("600dp drawers, 900dp Composer rows and 1440dp docked splitters keep content readable") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("project", runtime, owner)
        agent.tokenCount.value = 123L
        val tab = NavigationAgentTab(1, "Layout test", agent)
        val catalog = createSessionGroupsViewModel(owner, LayoutCatalog, LayoutCatalog)
        val app = object : NavigationApplication(listOf(tab)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            override val sessionCatalog = catalog
        }
        app.selectTab(tab)
        val initial = SidebarSettings(
            activeLeft = ToolWindowId.Sessions, activeRight = ToolWindowId.HistoryIndex,
            leftWidth = MinimumSidebarWidthColumns, rightWidth = MinimumSidebarWidthColumns,
        )
        val preferences = TestSidebarPreferences(initial)
        val newLineKey = MutableStateFlow(NewLineKey.ShiftEnter)
        val failures = mutableListOf<Throwable>()
        var viewport by mutableStateOf(600.dp)
        val scene = OffscreenScene.create(width = 1440, height = 800) {
            Box(Modifier.width(viewport)) {
                WithUiRenderer(LayoutRasterRenderer) {
                    ComposeApplicationScreen(app, newLineKey, preferences, failures::add, { false })
                }
            }
        }
        fun assertDocked() {
            val left = scene.layoutDescription("Left sidebar").boundsInWindow
            val body = scene.layoutDescription("Session surface").boundsInWindow
            val right = scene.layoutDescription("Right sidebar").boundsInWindow
            assertTrue(left.width >= 220f && body.width >= 320f && right.width >= 220f)
            assertTrue(left.right < body.left && body.right < right.left)
            assertFalse(scene.hasDescription("Dismiss sidebar"))
        }
        try {
            scene.settle { scene.hasText("project") && scene.hasDescription("Dismiss sidebar") }
            val narrowBody = scene.layoutDescription("Session surface").boundsInWindow
            val leftDrawer = scene.layoutDescription("Left sidebar").boundsInWindow
            assertEquals(520f, narrowBody.width)
            assertEquals(narrowBody.left, leftDrawer.left)
            assertEquals(220f, leftDrawer.width)
            assertTrue(leftDrawer.right < narrowBody.right)
            assertFalse(scene.hasDescription("Resize left sidebar"))
            assertFalse(scene.hasDescription("Right sidebar"))
            scene.assertReadable("Sessions")
            scene.assertReadable("project")

            scene.clickDescription("History Index")
            scene.settle { !scene.hasDescription("Left sidebar") && scene.hasDescription("Right sidebar") }
            val rightDrawer = scene.layoutDescription("Right sidebar").boundsInWindow
            assertEquals(narrowBody, scene.layoutDescription("Session surface").boundsInWindow)
            assertEquals(narrowBody.right, rightDrawer.right)
            assertEquals(220f, rightDrawer.width)
            assertTrue(rightDrawer.left > narrowBody.left)
            assertFalse(scene.hasDescription("Resize right sidebar"))
            scene.assertReadable("History Index")
            assertEquals(initial, preferences.state.value, "Switching drawers does not rewrite sidebar preferences")

            scene.clickDescription("Collapse right sidebar")
            scene.settle { !scene.hasDescription("Dismiss sidebar") }
            assertFalse(scene.hasDescription("Left sidebar"), "Closing the drawer must uncover the session")
            scene.clickDescription("History Index")
            scene.settle { scene.hasDescription("Right sidebar") }
            assertEquals(initial, preferences.state.value)

            viewport = 800.dp
            scene.settle("800dp single right splitter") { scene.hasDescription("Resize right sidebar") }
            assertFalse(scene.hasDescription("Left sidebar"))
            val singleBody = scene.layoutDescription("Session surface").boundsInWindow
            assertTrue(singleBody.width >= 320f && singleBody.right < scene.layoutDescription("Right sidebar").boundsInWindow.left)

            viewport = 900.dp
            val docked = initial.copy(leftWidth = 40, rightWidth = 40)
            preferences.resizeRequestedWidth(ToolWindowSide.Left, docked.leftWidth.toDouble())
            preferences.resizeRequestedWidth(ToolWindowSide.Right, docked.rightWidth.toDouble())
            preferences.resized.clear()
            scene.settle("900dp dual splitters") { scene.hasDescription("Resize left sidebar") && scene.hasDescription("Resize right sidebar") }
            assertDocked()
            val body = scene.layoutDescription("Session surface").boundsInWindow
            val tokens = scene.text("123t").boundsInWindow
            val resume = scene.text("Resume").boundsInWindow
            val settings = scene.layoutDescription("Session settings").boundsInWindow
            val model = scene.layoutDescription("Runtime model: test-model max fast").boundsInWindow
            val questions = scene.layoutDescription("Questions: ask user").boundsInWindow
            val directory = scene.layoutDescription("Working directory: /opaque/project").boundsInWindow
            assertEquals(resume.center.y, tokens.center.y, 1f)
            assertEquals(resume.center.y, settings.center.y, 1f)
            assertTrue(resume.right < settings.left && resume.bottom < model.top)
            assertEquals(model.center.y, questions.center.y, 1f)
            assertEquals(tokens.left, model.left)
            assertTrue(model.right < questions.left)
            assertTrue(directory.top >= questions.bottom || directory.left >= questions.right)
            assertTrue(listOf(tokens, resume, settings, model, questions, directory).all {
                it.width > 0f && it.height > 0f && it.left >= body.left && it.right <= body.right
            })

            viewport = 1440.dp
            scene.settle("1440dp viewport") { scene.layoutDescription("Session surface").boundsInWindow.width > body.width }
            assertDocked()
            val dockedWidth = scene.layoutDescription("Left sidebar").boundsInWindow.width
            val start = scene.layoutDescription("Resize left sidebar").boundsInWindow.center
            val end = start + Offset(48f, 0f)
            scene.scene.sendPointerEvent(PointerEventType.Press, start,
                buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            scene.advance()
            scene.scene.sendPointerEvent(PointerEventType.Move, end, buttons = PointerButtons(isPrimaryPressed = true))
            scene.settle("live left resize") { scene.layoutDescription("Left sidebar").boundsInWindow.width > dockedWidth }
            val previewWidth = scene.layoutDescription("Left sidebar").boundsInWindow.width
            val otherWidth = scene.layoutDescription("Right sidebar").boundsInWindow.width
            assertEquals(dockedWidth + 48, previewWidth)
            assertEquals(docked, preferences.state.value, "Drag preview must not commit")
            scene.scene.sendPointerEvent(PointerEventType.Release, end, buttons = PointerButtons(), button = PointerButton.Primary)
            scene.settle("exact release width") { preferences.state.value.leftWidth > docked.leftWidth }
            assertEquals(previewWidth, scene.layoutDescription("Left sidebar").boundsInWindow.width)
            assertEquals(otherWidth, scene.layoutDescription("Right sidebar").boundsInWindow.width)
            assertEquals(ToolWindowSide.Left, preferences.resized.single().first)
            assertEquals(docked.rightWidth, preferences.state.value.rightWidth)

            val committed = preferences.requestedWidths.value
            val rightHandle = scene.layoutDescription("Resize right sidebar").boundsInWindow
            assertEquals(20f, rightHandle.width)
            val rightStart = rightHandle.center + Offset(9f, 0f)
            val idleBody = scene.layoutDescription("Session surface").boundsInWindow.width
            fun move(dx: Float) = scene.scene.sendPointerEvent(
                PointerEventType.Move, rightStart + Offset(dx, 0f), buttons = PointerButtons(isPrimaryPressed = true),
            )
            scene.scene.sendPointerEvent(PointerEventType.Press, rightStart,
                buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            move(-(idleBody + 100f))
            scene.settle("right resize clamps to 320dp body") { scene.layoutDescription("Session surface").boundsInWindow.width == 320f }
            val atMax = scene.layoutDescription("Right sidebar").boundsInWindow.width
            move(-idleBody)
            scene.advance()
            assertEquals(atMax, scene.layoutDescription("Right sidebar").boundsInWindow.width, "Reversal outside the limit")
            move(-(idleBody - 330f))
            scene.settle("right resize re-enters bounds") { scene.layoutDescription("Right sidebar").boundsInWindow.width == atMax - 10 }
            scene.key(androidx.compose.ui.input.key.Key.Escape)
            scene.settle("Escape rolls back the right preview") { scene.layoutDescription("Right sidebar").boundsInWindow.width == otherWidth }
            scene.scene.sendPointerEvent(PointerEventType.Release, rightStart, buttons = PointerButtons(), button = PointerButton.Primary)
            scene.advance()
            assertEquals(committed, preferences.requestedWidths.value)
            assertEquals(1, preferences.resized.size)
            assertDocked()
            assertTrue(failures.isEmpty(), failures.toString())
        } finally {
            scene.close()
            catalog.close()
            agent.closeFixture()
        }
    } }

    test("browser draft grows and shrinks, and hides the editor while no daemon is online or selected") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("soft-wrap-draft", runtime, owner)
        val daemon = EnvironmentDescriptor(
            EnvironmentId("layout-daemon"), "Layout daemon", OsPlatform.Linux, "layout-box",
            EnvironmentCapabilities(), EnvironmentStatus.Online,
        )
        val inventory = MutableStateFlow(listOf(daemon))
        val selection = MutableStateFlow(daemon.environmentId.value)
        val draft = object : NewSessionViewModel, AgentSettingsViewModel by agent {
            override val composer = agent.composer
            override val runtimeConfiguration = runtime
            override val environments = inventory
            override val environmentId = selection
            override val workspaceTargets = MutableStateFlow(emptyList<io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTargetOption>())
            override val acpConfiguration = MutableStateFlow<AcpNewSessionConfiguration?>(null)
            override fun refreshWorkspaceTargets() = Unit
            override fun setAcpConfigOverride(target: io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget.AcpClient,
                configId: String, value: String?) = error("Unexpected override")
            override suspend fun selectWorkspace(target: io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget,
                directory: String?) = error("Unexpected workspace change")
            override suspend fun submit(expectedRevision: Long): CreatedSession? = error("Unexpected submission")
            override fun close() = Unit
        }
        val app = object : NavigationApplication(emptyList()) {
            override val newSession = draft
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
        }
        val preferences = TestSidebarPreferences(SidebarSettings())
        val host = document.createElement("div") as HTMLElement
        host.style.cssText = "position:fixed;left:0;top:0;width:640px;height:900px;opacity:0;pointer-events:none"
        document.body!!.appendChild(host)
        var mounted by mutableStateOf(true)
        val failures = mutableListOf<Throwable>()
        try {
            ComposeViewport(host) {
                WithBrowserComponentRenderers {
                    MaterialTheme {
                        if (mounted) ComposeApplicationScreen(app, MutableStateFlow(NewLineKey.ShiftEnter), preferences, failures::add, { false })
                    }
                }
            }
            suspend fun await(condition: () -> Boolean) {
                withTimeout(15_000) { while (!condition()) { assertTrue(failures.isEmpty(), failures.toString()); delay(20) } }
            }
            await { sessionLayoutInput(host) != null }
            val input = assertNotNull(sessionLayoutInput(host))
            for (lines in listOf(1, 2, 5, 6, 7, 10, 6, 3, 1)) {
                val text = List(lines) { "line" }.joinToString("\n")
                draft.composer.update(text, text.length)
                val height = minOf(lines, 6) * 24.0
                await { input.value == text && kotlin.math.abs(input.getBoundingClientRect().height - height) < 1.0 &&
                    input.style.getPropertyValue("overflow-y") == if (lines > 6) "auto" else "hidden" }
                assertTrue(input.scrollWidth <= input.clientWidth)
                assertEquals("soft", input.wrap)
            }
            val token = "https://example.test/" + "x".repeat(300)
            draft.composer.update(token, token.length)
            await { input.value == token && input.getBoundingClientRect().height > 24.0 }
            assertTrue(input.scrollWidth <= input.clientWidth)
            assertEquals(token, input.value)
            draft.composer.update("", 0)
            await { input.value.isEmpty() && input.getBoundingClientRect().height == 24.0 }
            assertEquals("hidden", input.style.getPropertyValue("overflow-y"))
            draft.composer.update("retained draft", 14)
            inventory.value = listOf(daemon.copy(status = EnvironmentStatus.Revoked))
            await { sessionLayoutInput(host) == null }
            assertEquals("retained draft", draft.composer.state.value.text)
            inventory.value = listOf(daemon.copy(status = EnvironmentStatus.Online))
            await { sessionLayoutInput(host)?.value == "retained draft" }
            selection.value = ""
            await { sessionLayoutInput(host) == null }
            assertTrue(failures.isEmpty())
        } finally {
            mounted = false
            try { withTimeout(5_000) { while (sessionLayoutInput(host) != null) delay(20) } }
            finally { host.remove(); agent.closeFixture() }
        }
    } }
}

private fun OffscreenScene.layoutDescription(value: String) = nodes().first {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true
}

private fun OffscreenScene.assertReadable(value: String) {
    val node = text(value)
    assertTrue(node.boundsInWindow.width > 0f)
    val layouts = mutableListOf<TextLayoutResult>()
    assertTrue(assertNotNull(node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
    val layout = layouts.single()
    assertFalse(
        layout.hasVisualOverflow || layout.isLineEllipsized(0),
        "$value must fit without truncation (bounds=${node.boundsInWindow}, size=${layout.size}, " +
            "overflowW=${layout.didOverflowWidth}, overflowH=${layout.didOverflowHeight}, ellipsized=${layout.isLineEllipsized(0)})",
    )
}

// Only the DOM editor leaf is replaced; the shell, groups and status bar use their production renderers.
private object LayoutRasterRenderer : UiRenderer by BrowserUiRenderer {
    @Composable
    override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
        onSubmit: (String, Int) -> Unit, label: String, enabled: Boolean, readOnly: Boolean,
        autoFocus: Boolean, multiline: Boolean, maximumLines: Int, submitKey: SubmitKey, revision: Long?,
    ) { Text(label) }
}

private val LayoutCatalog = UnifiedCatalogFixture(listOf(unifiedFixtureEntry(
    SessionRef.BuiltIn(io.github.stream29.kodex.agentstorage.cleanmodels.AgentId(1)),
    "Saved session", cwd = "/opaque/project", environmentId = "",
)))

internal class TestSidebarPreferences(initial: SidebarSettings) : SidebarSettingsViewModel {
    override val state = MutableStateFlow(initial)
    override val requestedWidths = MutableStateFlow(SidebarWidthRequests(initial.leftWidth.toDouble(), initial.rightWidth.toDouble()))
    val resized = mutableListOf<Pair<ToolWindowSide, Double>>()
    var initialViewport: Int? = null
    override fun initializeViewport(columns: Int) { if (initialViewport == null) initialViewport = columns }
    override suspend fun toggle(id: ToolWindowId) {
        val current = state.value
        state.value = when (id.side) {
            ToolWindowSide.Left -> current.copy(activeLeft = id.takeUnless { it == current.activeLeft })
            ToolWindowSide.Right -> current.copy(activeRight = id.takeUnless { it == current.activeRight })
        }
    }
    override suspend fun collapse(side: ToolWindowSide) {
        state.value = when (side) {
            ToolWindowSide.Left -> state.value.copy(activeLeft = null)
            ToolWindowSide.Right -> state.value.copy(activeRight = null)
        }
    }
    override fun resizeRequestedWidth(side: ToolWindowSide, columns: Double) {
        resized += side to columns
        when (side) {
            ToolWindowSide.Left -> {
                requestedWidths.value = requestedWidths.value.copy(left = columns)
                state.value = state.value.copy(leftWidth = columns.roundToInt())
            }
            ToolWindowSide.Right -> {
                requestedWidths.value = requestedWidths.value.copy(right = columns)
                state.value = state.value.copy(rightWidth = columns.roundToInt())
            }
        }
    }
    override suspend fun resizeLeft(columns: Int) = resizeRequestedWidth(ToolWindowSide.Left, columns.toDouble())
    override suspend fun resizeRight(columns: Int) = resizeRequestedWidth(ToolWindowSide.Right, columns.toDouble())
}

private fun sessionLayoutInput(host: HTMLElement): HTMLTextAreaElement? = js("""{
    const find = root => {
        const input = root.querySelector('textarea');
        if (input) return input;
        for (const node of root.querySelectorAll('*')) {
            if (node.shadowRoot) { const found = find(node.shadowRoot); if (found) return found; }
        }
        return null;
    };
    return find(host);
}""")

private fun pressAcpSubmitKey(input: HTMLTextAreaElement): Boolean = js("""
    input.dispatchEvent(new KeyboardEvent("keydown", {key: "Enter", ctrlKey: true, bubbles: true, cancelable: true}))
""")
