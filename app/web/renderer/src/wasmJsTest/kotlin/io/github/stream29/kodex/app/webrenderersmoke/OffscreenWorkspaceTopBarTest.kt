@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.acp.AcpHistoryItem
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.sessiontabbar.contract.*
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.app.ui.compose.BrowserSessionDisplay
import io.github.stream29.kodex.app.ui.compose.BrowserSignOutAction
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.WorkspaceTopBar
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionTabBarRenderer
import io.github.stream29.kodex.cli.settings.*
import kotlin.time.Instant
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.wasm.onWasmReady
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import kotlin.test.*

val offscreenWorkspaceTopBarTest by testSuite {
    test("real ComposeViewport keeps a single toolbar row when resized to 320 CSS pixels") { offscreenTest {
        val ready = CompletableDeferred<Unit>()
        onWasmReady { ready.complete(Unit) }
        withTimeout(10_000) { ready.await() }
        val host = document.createElement("div") as HTMLElement
        host.style.cssText = "position:fixed;left:0;top:0;width:960px;height:400px;opacity:0;pointer-events:none"
        document.body!!.appendChild(host)
        var mounted by mutableStateOf(true)
        val disposed = CompletableDeferred<Unit>()
        var measuredWidth = 0.dp
        var measuredHeight = 0.dp
        val tabs = List(20) { SessionTabPresentation(SessionTabIdentity("viewport-$it"), "Long title ".repeat(20) + it) }
        val state = SessionTabBarState(tabs, tabs.last().identity)
        suspend fun awaitSize(width: Int) {
            try {
                withTimeout(10_000) {
                    while (measuredWidth.value !in (width - 1f)..(width + 1f) || measuredHeight <= 0.dp) delay(20)
                }
            } catch (failure: TimeoutCancellationException) {
                throw AssertionError("CSS host ${host.getBoundingClientRect().width}px; expected $width, measured $measuredWidth × $measuredHeight", failure)
            }
        }
        try {
            ComposeViewport(host) {
                if (mounted) MaterialTheme {
                    DisposableEffect(Unit) { onDispose { disposed.complete(Unit) } }
                    val density = LocalDensity.current
                    Box(Modifier.onSizeChanged { size ->
                        with(density) {
                            measuredWidth = size.width.toDp()
                            measuredHeight = size.height.toDp()
                        }
                    }) {
                        WorkspaceTopBar(onOpenSettings = {}) { maxTab ->
                            SessionTabBarContent(state, object : SessionTabBarCallbacks {
                                override fun select(identity: SessionTabIdentity) = Unit
                            }, rememberComposeSessionTabBarRenderer(maxTab))
                        }
                    }
                }
            }
            awaitSize(960)
            val height = measuredHeight
            assertTrue(height.value in 39f..44f)
            host.style.width = "320px"
            window.dispatchEvent(Event("resize"))
            awaitSize(320)
            assertEquals(320.0, host.getBoundingClientRect().width)
            assertEquals(height.value, measuredHeight.value, 1f)
        } finally {
            mounted = false
            try { withTimeout(5_000) { disposed.await() } } finally { host.remove() }
        }
    } }

    for (dark in listOf(false, true)) {
        test("workspace stays one row at 320 pixels and reveals selection without chasing wheel input, dark=$dark") { offscreenTest {
            val tabs = List(20) { loadingTopBarSession(it + 1, "Tab $it · " + "long session title ".repeat(12)) }
            val app = TopBarApplication(tabs)
            val sidebars = TestSidebarPreferences(SidebarSettings())
            val newLine = MutableStateFlow(NewLineKey.Enter)
            var width by mutableIntStateOf(960)
            val scene = OffscreenScene.create(width = 960, height = 540) {
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    Box(Modifier.width(width.dp)) {
                        ComposeApplicationScreen(app, newLine, sidebars, { throw it }, { false },
                            browserSession = BrowserSessionDisplay("Fixture credential", BrowserSignOutAction(false, null) {}))
                    }
                }
            }
            fun selected() = scene.nodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("Session tab: ") } == true &&
                    it.config.getOrNull(SemanticsProperties.Selected) == true && it.boundsInWindow.width > 0f
            }
            fun tabViewport() = scene.nodes().single { it.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange) != null }
            fun scrollValue() = tabViewport().config[SemanticsProperties.HorizontalScrollAxisRange].value()
            fun checkGeometry() {
                val bar = scene.described("Workspace top bar").boundsInWindow
                val settings = scene.described("Global settings").boundsInWindow
                val tab = assertNotNull(selected()).boundsInWindow
                assertTrue(bar.height in 39f..44f, "one compact row: $bar")
                assertEquals(tab.center.y, settings.center.y, 1f)
                assertTrue(tab.left >= tabViewport().boundsInWindow.left && tab.right < settings.left)
                assertTrue(settings.right <= width.toFloat())
                assertFalse(scene.hasText("Connected"))
                assertFalse(scene.hasText("Sign out"))
                assertFalse(scene.hasText("Fixture credential"))
            }
            try {
                app.selectTab(tabs[2])
                scene.settle { scene.hasText("Kodex") && selected() != null }
                checkGeometry()
                assertEquals(scene.text("Kodex").boundsInWindow.center.y, assertNotNull(selected()).boundsInWindow.center.y, 1f)
                width = 320
                scene.settle("long selected tab is revealed after narrowing") {
                    !scene.hasText("Kodex") && (selected()?.boundsInWindow?.width ?: 0f) >= tabViewport().boundsInWindow.width - 1f
                }
                checkGeometry()
                val fixedSettings = scene.described("Global settings").boundsInWindow
                val scrollBefore = scrollValue()
                scene.wheelAt(tabViewport().boundsInWindow.center, 800f)
                scene.settle("wheel scroll moves to later tabs") {
                    scrollValue() > scrollBefore && scene.hasDescription(tabs[5].name.value)
                }
                // Lazy item semantics may keep an offscreen selection cached; test the viewport offset.
                val scrolled = scrollValue()
                repeat(3) { scene.advance() }
                assertEquals(scrolled, scrollValue())
                assertSame(tabs[2], app.navigation.value.selectedTab)
                assertEquals(fixedSettings, scene.described("Global settings").boundsInWindow)
                app.selectTab(tabs.last())
                scene.settle("new selected tail is revealed") {
                    selected()?.config?.getOrNull(SemanticsProperties.ContentDescription)?.contains(tabs.last().name.value) == true
                }
                checkGeometry()
                scene.focus(scene.described("Global settings"))
                scene.settle { scene.described("Global settings").isFocused }
                scene.frame()
            } finally { scene.close() }
        } }
    }

    test("combined Agent and ACP tabs retain drafts and history and return Settings focus to the actual opener") {
        runtimeScene { _, runtime, owner ->
            val fixture = RootSettingsFixture(owner)
            val agent = pageAgent("builtin draft", runtime, owner)
            val builtIn = object : NavigationSession(71, "Built-in", agent) {
                override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
            }
            val spare = loadingTopBarSession(72, "Spare Agent")
            val acp = AcpTabProbe().apply {
                val draft = "unsent ACP draft"
                composer.update(draft, draft.length)
                history.window.value = AcpWebWindow((47 downTo 0).map {
                    AcpHistoryItem.Assistant(it, Instant.fromEpochSeconds(it.toLong()), "ACP row $it", null)
                })
            }
            val app = TopBarApplication(listOf(builtIn, spare), fixture, acp)
            val sidebars = TestSidebarPreferences(SidebarSettings())
            val newLine = MutableStateFlow(NewLineKey.Enter)
            val scene = OffscreenScene.create(width = 960, height = 700) {
                WithUiRenderer(TopBarEditorProbe) {
                    ComposeApplicationScreen(app, newLine, sidebars, { throw it }, { false })
                }
            }
            fun sessionSettings() = scene.described("Session settings")
            suspend fun settingsContent(page: SettingsPage) {
                scene.settle { scene.hasDescription("Settings content ${page.name}") }
                assertEquals(page, app.openings.last().second)
            }
            try {
                scene.settle { scene.hasText("retained builtin draft") && scene.hasText("Settings") }
                scene.focus(scene.described("Global settings"))
                scene.key(Key.Enter)
                settingsContent(SettingsPage.General)
                assertNull(app.openings.last().first)
                scene.escape()
                scene.settle { app.popup.value == ApplicationPopupState.Closed && scene.described("Global settings").isFocused }

                scene.focus(sessionSettings())
                scene.key(Key.Enter)
                settingsContent(SettingsPage.CurrentSession)
                assertSame(builtIn, app.openings.last().first)
                scene.clickDescription("Dismiss settings")
                scene.settle { app.popup.value == ApplicationPopupState.Closed && sessionSettings().isFocused }

                scene.click("ACP · Example")
                scene.settle { scene.hasText("ACP row 47") && scene.hasText("unsent ACP draft") }
                scene.wheelAt(scene.text("ACP row 47").boundsInWindow.center, -50_000f)
                scene.settle { !scene.hasText("ACP row 47") }
                val anchor = (0..46).map { "ACP row $it" }.first { scene.hasText(it) && scene.text(it).boundsInWindow.height > 0f }
                val anchorY = scene.text(anchor).boundsInWindow.top
                scene.click("Built-in")
                scene.settle { scene.hasText("retained builtin draft") && !scene.hasText("unsent ACP draft") }
                scene.click("ACP · Example")
                scene.settle { scene.hasText("unsent ACP draft") && scene.hasText(anchor) }
                assertEquals(anchorY, scene.text(anchor).boundsInWindow.top, 1f)

                scene.focus(sessionSettings())
                scene.key(Key.Enter)
                settingsContent(SettingsPage.Acp)
                assertNull(app.openings.last().first)
                // An opener that disappeared while the modal was open must not steal focus.
                app.selectTab(builtIn)
                scene.settle { scene.hasText("retained builtin draft") }
                scene.escape()
                scene.settle { app.popup.value == ApplicationPopupState.Closed }
                assertFalse(sessionSettings().isFocused)

                scene.contextText("Spare Agent")
                scene.settle { scene.hasText("Close Agent tab") }
                scene.click("Close Agent tab")
                scene.settle { !scene.hasText("Spare Agent") }
                assertSame(spare, app.closed.single())
                scene.contextText("ACP · Example")
                scene.settle { scene.hasText("Close ACP tab") }
                scene.click("Close ACP tab")
                scene.settle { !scene.hasText("ACP · Example") }
                assertSame(acp, app.closed.last())
                assertSame(builtIn, app.navigation.value.selectedTab)
            } finally {
                scene.close()
                agent.closeFixture()
                fixture.root.close()
            }
        }
    }

    test("browser session is independent of Access management and never appears on provider pages") { settingsRootScene { fixture ->
        val app = TopBarApplication(listOf(loadingTopBarSession(19, "Loading")), fixture)
        var requests = 0
        var display by mutableStateOf(BrowserSessionDisplay("Browser credential", BrowserSignOutAction(false, null) { requests++ }))
        val sidebars = TestSidebarPreferences(SidebarSettings())
        val newLine = MutableStateFlow(NewLineKey.Enter)
        val scene = OffscreenScene.create(width = 960, height = 690) {
            ComposeApplicationScreen(app, newLine, sidebars, { throw it }, { false }, browserSession = display)
        }
        suspend fun page(page: SettingsPage) {
            scene.clickDescription("Settings page ${page.name}")
            scene.settle { scene.hasDescription("Settings content ${page.name}") }
        }
        try {
            scene.settle { scene.hasDescription("Global settings") }
            assertFalse(scene.hasText("Sign out"))
            scene.clickDescription("Global settings")
            scene.settle { scene.hasDescription("Settings content General") }
            assertFalse(scene.hasText("Sign out"))
            page(SettingsPage.Access)
            assertTrue(scene.hasText("Access management is unavailable in this host."))
            assertTrue(scene.hasText("Browser credential"))
            assertNull(scene.text("Browser credential").config.getOrNull(SemanticsActions.SetText))
            scene.click("Sign out")
            assertEquals(1, requests)
            display = display.copy(signOut = assertNotNull(display.signOut).copy(pending = true))
            scene.settle { scene.hasText("Signing out…") }
            assertTrue(scene.nodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Disabled) != null &&
                    node.children.any { child -> child.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Signing out…" } == true }
            })
            scene.click("Signing out…")
            assertEquals(1, requests)
            page(SettingsPage.Mcp)
            assertFalse(scene.hasText("Signing out…"))
            scene.escape()
            scene.settle { app.popup.value == ApplicationPopupState.Closed }
            display = display.copy(signOut = assertNotNull(display.signOut).copy(pending = false, failure = "Sign-out request failed."))
            scene.clickDescription("Global settings")
            scene.settle { scene.hasDescription("Settings content General") }
            assertFalse(scene.hasText("Sign-out request failed."))
            page(SettingsPage.OpenAi)
            assertFalse(scene.hasText("Browser session"))
            page(SettingsPage.Access)
            assertTrue(scene.hasText("Sign-out request failed."))
            scene.click("Sign out")
            assertEquals(2, requests)
            display = BrowserSessionDisplay("Desktop host label", null)
            scene.settle { scene.hasText("Desktop host label") }
            assertTrue(scene.hasText("Host session"))
            assertFalse(scene.hasText("Sign out"))
            assertFalse(scene.hasText("Browser credential"))
            display = BrowserSessionDisplay(" \t", null)
            scene.settle { !scene.hasText("Host session") }
        } finally { scene.close() }
    } }
}

private fun loadingTopBarSession(id: Int, label: String) = object : NavigationSession(id, label, NavigationAgent()) {
    override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Loading)
}.also { it.rootAgent.value = null }

private class TopBarApplication(
    tabs: List<NavigationSession>,
    private val settings: RootSettingsFixture? = null,
    acp: AcpTabProbe? = null,
) : NavigationApplication(tabs) {
    override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
    val openings = mutableListOf<Pair<PersistedSessionViewModel?, SettingsPage>>()
    val closed = mutableListOf<Any>()

    init {
        navigation.value = ApplicationNavigationState(
            tabs.map { ApplicationTab.BuiltInAgent(it) } + listOfNotNull(acp?.let { ApplicationTab.AcpSession(it) }),
            ApplicationTabSelection.SelectedTab(0),
        )
    }

    override suspend fun openSettingsPopup(target: PersistedSessionViewModel?, initialPage: SettingsPage): ApplicationPopupState.Settings {
        openings += target to initialPage
        val root = checkNotNull(settings).root
        root.selectPage(initialPage)
        return ApplicationPopupState.Settings(target, root).also { popup.value = it }
    }
    override suspend fun openAgentSettingsPopup(target: AgentPageActionTarget): ApplicationPopupState.Settings =
        openSettingsPopup(target.tab as PersistedSessionViewModel, SettingsPage.CurrentSession)

    override fun dismissPopup(expected: ApplicationPopupState.Open) =
        popup.compareAndSet(expected, ApplicationPopupState.Closed)

    override suspend fun selectAcpTab(target: AcpSessionTabViewModel): Boolean {
        val snapshot = navigation.value
        val index = snapshot.tabs.indexOfFirst { (it as? ApplicationTab.AcpSession)?.tab === target }
        check(index >= 0)
        navigation.value = snapshot.copy(selection = ApplicationTabSelection.SelectedTab(index))
        return true
    }

    override suspend fun closeAcpTab(target: AcpSessionTabViewModel) =
        remove(target) { (it as? ApplicationTab.AcpSession)?.tab === target }

    override suspend fun closeTab(target: AgentTabViewModel) =
        remove(target) { (it as? ApplicationTab.BuiltInAgent)?.tab === target }

    private fun remove(target: Any, matches: (ApplicationTab) -> Boolean): Boolean {
        closed += target
        navigation.value = navigation.value.copy(
            tabs = navigation.value.tabs.filterNot(matches), selection = ApplicationTabSelection.SelectedTab(0),
        )
        return true
    }
}

private object TopBarEditorProbe : UiRenderer by BrowserUiRenderer {
    @Composable
    override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?, onSubmit: (String, Int) -> Unit,
        label: String, enabled: Boolean, readOnly: Boolean, autoFocus: Boolean, multiline: Boolean,
        maximumLines: Int, submitKey: SubmitKey, revision: Long?,
    ) { Text(text) }
}

private val androidx.compose.ui.semantics.SemanticsNode.isFocused
    get() = config.getOrNull(SemanticsProperties.Focused) == true

private fun OffscreenScene.described(description: String) = nodes().single {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
}

private fun OffscreenScene.focus(node: androidx.compose.ui.semantics.SemanticsNode) {
    assertTrue(assertNotNull(node.config.getOrNull(SemanticsActions.RequestFocus)?.action)())
    advance()
}

private fun OffscreenScene.wheelAt(point: Offset, delta: Float) {
    scene.sendPointerEvent(PointerEventType.Move, point)
    scene.sendPointerEvent(PointerEventType.Scroll, point, scrollDelta = Offset(0f, delta))
}
