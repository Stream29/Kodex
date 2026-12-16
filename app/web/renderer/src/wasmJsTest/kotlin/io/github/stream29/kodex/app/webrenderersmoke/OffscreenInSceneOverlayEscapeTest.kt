@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionGroup
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.app.ui.BrowserUiEditor
import io.github.stream29.kodex.app.ui.BrowserUiRenderer
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.WithBrowserComponentRenderers
import io.github.stream29.kodex.app.ui.WithUiEditorSurface
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.GraphicalSidebarSplitter
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withTimeout
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.pointerevents.PointerEvent
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.*

val offscreenInSceneOverlayEscapeTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("Workspace draft replacement asks at the root while Preview is closed") {
        runtimeScene { _, runtime, owner ->
            val agent = pageAgent("Hidden draft", runtime, owner)
            val tab = NavigationAgentTab(24, "Hidden draft", agent)
            val preview = object : EscapePreview() {
                override val pendingReplacement = MutableStateFlow(false)
                val decisions = mutableListOf<Boolean>()

                override fun resolveReplacement(discard: Boolean) {
                    decisions += discard
                    pendingReplacement.value = false
                }
            }
            val app = object : OverlayApplication(tab) {
                override val workspacePreview = preview
            }
            app.selectTab(tab)
            val sidebars = TestSidebarPreferences(SidebarSettings(activeLeft = null, activeRight = null))
            val host = document.createElement("div") as HTMLElement
            host.style.cssText = "position:fixed;left:0;top:0;width:600px;height:480px;opacity:0;pointer-events:none"
            document.body!!.appendChild(host)
            var mounted by mutableStateOf(true)
            try {
                ComposeViewport(host) {
                    if (mounted) WithUiRenderer(OverlayRasterRenderer) {
                        MaterialTheme { WithUiEditorSurface { OverlayApplicationContent(app, sidebars) } }
                    }
                }
                fun element(label: String) = overlayDomElement(host, "[aria-label='$label']")
                awaitOverlay("workspace root", host) { overlayDomElement(host, "canvas") != null }
                preview.pendingReplacement.value = true
                awaitOverlay("keep draft action", host) { element("Keep editing") != null }
                assertNull(element("Right sidebar"))
                assertNotNull(element("Keep editing")).click()
                awaitOverlay("keep draft recorded", host) { preview.decisions == listOf(false) }
                preview.pendingReplacement.value = true
                awaitOverlay("discard draft action", host) { element("Discard changes") != null }
                assertNotNull(element("Discard changes")).click()
                awaitOverlay("discard recorded", host) { preview.decisions == listOf(false, true) }
                assertNull(sidebars.state.value.activeRight)
            } finally {
                mounted = false
                host.remove()
                agent.closeFixture()
            }
        }
    }

    test("Drawer consumes modified keys, closes once by either channel and restores the rail") {
        runtimeScene { _, runtime, owner ->
            val agent = pageAgent("Drawer Escape", runtime, owner)
            val tab = NavigationAgentTab(19, "Drawer Escape", agent)
            val app = OverlayApplication(tab)
            app.selectTab(tab)
            val sidebars = TestSidebarPreferences(SidebarSettings(activeLeft = null, activeRight = ToolWindowId.Subagents))
            try {
                OffscreenScene.create(width = 600, height = 650) {
                    WithUiRenderer(OverlayRasterRenderer) {
                        WithUiEditorSurface { OverlayApplicationContent(app, sidebars) }
                    }
                }.use { scene ->
                    scene.settle { scene.hasDescription("Dismiss sidebar") && scene.hasText("Escape child") }
                    scene.requestOverlayFocus("Collapse right sidebar")
                    assertTrue(scene.key(Key.Escape, shift = true))
                    assertTrue(scene.key(Key.Escape, ctrl = true))
                    assertTrue(scene.key(Key.Escape, alt = true))
                    assertTrue(scene.key(Key.Escape, meta = true))
                    scene.advance()
                    assertTrue(scene.hasDescription("Dismiss sidebar"))

                    assertTrue(scene.key(Key.Escape))
                    scene.settle { !scene.hasDescription("Dismiss sidebar") && scene.overlayDescriptionFocused("Subagents") }
                    assertNull(sidebars.state.value.activeRight)
                    scene.clickDescription("Subagents")
                    scene.settle { scene.hasDescription("Dismiss sidebar") }
                    scene.escape()
                    scene.settle { !scene.hasDescription("Dismiss sidebar") && scene.overlayDescriptionFocused("Subagents") }
                    assertNull(sidebars.state.value.activeRight)

                    scene.clickDescription("Session Config")
                    scene.settle { scene.hasDescription("Runtime: test-model max fast") }
                    scene.clickDescription("Runtime: test-model max fast")
                    scene.settle { scene.hasDescription("Runtime menu") }
                    scene.escape()
                    scene.settle { !scene.hasDescription("Runtime menu") && scene.hasDescription("Dismiss sidebar") }
                    assertEquals(ToolWindowId.SessionConfig, sidebars.state.value.activeRight)
                }
            } finally { agent.closeFixture() }
        }
    }

    test("Docked Subagents and the workspace leave Escape unconsumed") {
        runtimeScene { _, runtime, owner ->
            val agent = pageAgent("Docked Escape", runtime, owner)
            val tab = NavigationAgentTab(20, "Docked Escape", agent)
            val app = OverlayApplication(tab)
            app.selectTab(tab)
            val initial = SidebarSettings(activeLeft = ToolWindowId.Sessions, activeRight = ToolWindowId.Subagents)
            val sidebars = TestSidebarPreferences(initial)
            try {
                OffscreenScene.create(width = 1440, height = 650) {
                    WithUiRenderer(OverlayRasterRenderer) {
                        WithUiEditorSurface { OverlayApplicationContent(app, sidebars) }
                    }
                }.use { scene ->
                    scene.settle { scene.hasText("Escape child") && scene.hasDescription("Resize right sidebar") }
                    for (description in listOf("Collapse right sidebar", "New session")) {
                        scene.requestOverlayFocus(description)
                        assertFalse(scene.key(Key.Escape))
                        scene.escape()
                        scene.advance()
                        assertTrue(scene.hasText("Escape child"))
                        assertTrue(scene.overlayDescriptionFocused(description))
                        assertEquals(initial, sidebars.state.value)
                    }
                }
            } finally { agent.closeFixture() }
        }
    }

    test("The window capture listener only cancels splitter drag on plain Escape") { offscreenTest {
        val preview = mutableStateOf<Int?>(null)
        val commits = mutableListOf<Int>()
        val target = document.createElement("div") as HTMLElement
        stubOverlayPointerCapture(target)
        OffscreenScene.create(width = 300, height = 200) {
            GraphicalSidebarSplitter(
                ToolWindowSide.Left, 100, 50, 250, 10f, preview, true, { true }, { commits += it },
            )
        }.use { scene ->
            scene.settle { scene.hasDescription("Resize left sidebar") }
            val press = overlaySplitterPress()
            target.dispatchEvent(press)
            scene.scene.sendPointerEvent(
                PointerEventType.Press, Offset(10f, 40f),
                buttons = PointerButtons(isPrimaryPressed = true), nativeEvent = press, button = PointerButton.Primary,
            )
            scene.settle { target.hasAttribute("data-kodex-sidebar-resize-capture") && preview.value == 100 }
            for (modifier in listOf("Shift", "Control", "Alt", "Meta")) {
                val escape = overlayWindowEscape(modifier)
                window.dispatchEvent(escape)
                assertFalse(escape.defaultPrevented, "$modifier+Escape must bypass the capture listener")
                assertEquals(100, preview.value)
                assertTrue(target.hasAttribute("data-kodex-sidebar-resize-capture"))
            }
            val escape = overlayWindowEscape("")
            window.dispatchEvent(escape)
            assertTrue(escape.defaultPrevented)
            assertNull(preview.value)
            assertFalse(target.hasAttribute("data-kodex-sidebar-resize-capture"))
            assertTrue(commits.isEmpty())
        }
    } }

    test("HTML preview and Drawer arbitrate Canvas keys and native Back with modal and local popups") {
        runtimeScene { _, runtime, owner ->
            val agent = pageAgent("HTML Escape", runtime, owner)
            val tab = NavigationAgentTab(21, "HTML Escape", agent)
            val preview = EscapePreview()
            val draft = object : NewSessionViewModel, ExecutionSettingsEditor by agent {
                override val settings = MutableStateFlow(NewSessionDraftSettings(agent.settings.value.cwd, DraftProviderSelection.Unselected))
                override val composer = agent.composer
                override val runtimeConfiguration = runtime
                override val environments = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
                override val environmentId = MutableStateFlow("")
                override val submissionBlock = MutableStateFlow<String?>(null)
                override suspend fun submit(expectedRevision: Long): AgentTabViewModel? = error("Unexpected submission")
                override fun close() = Unit
            }
            val app = object : OverlayApplication(tab) {
                override val newSession = draft
                override val workspacePreview = preview
                override val workspaceFiles = object : WorkspaceFilesViewModel {
                    override val state = MutableStateFlow(WorkspaceFilesState())
                    override fun toggleDirectory(path: String) = error("Unexpected directory expansion")
                    override fun refreshDirectory(path: String) = error("Unexpected directory refresh")
                }
            }
            app.selectTab(tab)
            val sidebars = TestSidebarPreferences(SidebarSettings(activeLeft = null, activeRight = ToolWindowId.Preview))
            val rename = createSessionRenameViewModel("Escape modal") { error("Unexpected rename") }
            val modal = ApplicationPopupState.RenameSession(object : RenameSessionPopupViewModel, SessionRenameViewModel by rename {
                override val target = tab
            })
            val host = document.createElement("div") as HTMLElement
            host.style.cssText = "position:fixed;left:0;top:0;width:600px;height:650px;opacity:0;pointer-events:none"
            document.body!!.appendChild(host)
            var mounted by mutableStateOf(true)
            lateinit var clearFocus: () -> Unit
            try {
                ComposeViewport(host) {
                    if (mounted) WithBrowserComponentRenderers {
                        MaterialTheme {
                            val focus = LocalFocusManager.current
                            SideEffect { clearFocus = { focus.clearFocus(force = true) } }
                            Box(Modifier.fillMaxSize()) {
                                WithUiEditorSurface { OverlayApplicationContent(app, sidebars) }
                                // A native leaf with the same dispatcher, outside the application layer stack.
                                // Production Composer is intentionally obscured while these overlays are open.
                                Box(Modifier.align(Alignment.BottomStart).width(160.dp)) {
                                    BrowserUiEditor(
                                        "", 0, { _, _ -> null }, { _, _ -> }, "Back probe",
                                        enabled = true, readOnly = false, autoFocus = false, multiline = true,
                                        maximumLines = 1, submitKey = SubmitKey.Enter, revision = null,
                                    )
                                }
                            }
                        }
                    }
                }
                fun element(label: String) = overlayDomElement(host, "[aria-label='$label']")
                fun frame() = overlayDomElement(host, "iframe[data-kodex-workspace-html]")
                fun input() = assertIs<HTMLTextAreaElement>(overlayDomElement(host, "textarea[aria-label='Back probe']"))
                fun canvas() = assertNotNull(overlayDomElement(host, "canvas"))
                fun click(label: String) = assertNotNull(element(label), "Missing $label").click()
                fun nativeEscape() { input().focus(); assertTrue(overlayDomKey(input(), "Escape")) }
                suspend fun enlarged(value: Boolean, step: String) = awaitOverlay(
                    "$step(expected=$value, actual=${preview.file.expandedInApp}, right=${sidebars.state.value.activeRight})",
                    host,
                ) {
                    preview.file.expandedInApp == value &&
                        element(if (value) "Restore preview to sidebar" else "Enlarge preview") != null
                }

                enlarged(false, "initial")
                click("Enlarge preview")
                enlarged(true, "after-click-enlarge")
                assertNotNull(element("Dismiss sidebar"))
                assertTrue(overlayDomKey(canvas(), "Escape", shift = true))
                assertTrue(overlayDomKey(canvas(), "Escape", ctrl = true))
                assertTrue(preview.file.expandedInApp)
                assertEquals(ToolWindowId.Preview, sidebars.state.value.activeRight)

                click("Preview details")
                awaitOverlay("details hides iframe", host) { frame()?.style?.visibility == "hidden" }
                nativeEscape()
                awaitOverlay("native Escape closes details", host) {
                    frame()?.style?.visibility == "visible" && element("Restore preview to sidebar") != null
                }
                assertTrue(preview.file.expandedInApp)
                assertEquals(ToolWindowId.Preview, sidebars.state.value.activeRight)

                click("Open menu for HTML Escape")
                awaitOverlay("tab menu open", host) { element("Application menu action: rename") != null }
                nativeEscape()
                awaitOverlay("native Escape closes tab menu", host) {
                    element("Application menu action: rename") == null && element("Restore preview to sidebar") != null
                }
                assertTrue(preview.file.expandedInApp)
                assertEquals(ToolWindowId.Preview, sidebars.state.value.activeRight)

                app.popup.value = modal
                awaitOverlay("modal hides iframe", host) {
                    frame()?.style?.visibility == "hidden" && element("Rename dialog content") != null
                }
                assertTrue(overlayDomKey(canvas(), "Escape"))
                awaitOverlay("canvas Escape closes modal", host) { app.popup.value == ApplicationPopupState.Closed }
                enlarged(true, "after-modal-close")
                assertEquals(ToolWindowId.Preview, sidebars.state.value.activeRight)

                // With no focused child the window can still fall back to its Back adapter.
                clearFocus()
                awaitOverlayFrames()
                assertTrue(overlayDomKey(canvas(), "Escape", ctrl = true))
                assertTrue(preview.file.expandedInApp)
                assertTrue(overlayDomKey(canvas(), "Escape"))
                enlarged(false, "after-canvas-escape")
                awaitOverlayFrames()
                assertEquals(ToolWindowId.Preview, sidebars.state.value.activeRight)
                // The next activation must come from the newly mounted Enlarge button.
                overlayDomKey(canvas(), " ", code = "Space")
                enlarged(true, "after-space-re-enlarge")

                nativeEscape()
                enlarged(false, "after-native-escape-restore")
                nativeEscape()
                awaitOverlay("native Escape closes drawer", host) {
                    sidebars.state.value.activeRight == null && element("Dismiss sidebar") == null
                }
                awaitOverlayFrames()
                overlayDomKey(canvas(), " ", code = "Space")
                enlarged(false, "after-space-reopen-drawer") // The Preview rail receives focus when the Drawer closes.

                preview.state.value = WorkspacePreviewState.Review(
                    tab.agentId, "HTML Escape", null, "Review fixture",
                    listOf(WorkspaceReviewPatch("a.txt", emptyList()), WorkspaceReviewPatch("b.txt", emptyList())), 0,
                )
                awaitOverlay("review picker button", host) { element("Changed files: a.txt") != null }
                click("Changed files: a.txt")
                awaitOverlay("review picker opened", host) { element("Changed files: a.txt") == null }
                nativeEscape()
                awaitOverlay("native Escape closes review picker", host) { element("Changed files: a.txt") != null }
                assertEquals(ToolWindowId.Preview, sidebars.state.value.activeRight)
            } finally {
                mounted = false
                try { awaitOverlay("unmount cleanup", host) { overlayDomElement(host, "textarea[aria-label='Back probe']") == null } }
                finally { host.remove(); rename.close(); agent.closeFixture() }
            }
        }
    }
}

@Composable
private fun OverlayApplicationContent(app: ApplicationViewModel, sidebars: TestSidebarPreferences) {
    val newLineKey = remember { MutableStateFlow(NewLineKey.ShiftEnter) }
    ComposeApplicationScreen(app, newLineKey, sidebars, { throw it }, { false })
}

private open class OverlayApplication(tab: NavigationAgentTab) : NavigationApplication(listOf(tab)) {
    override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
    override fun dismissPopup(expected: ApplicationPopupState.Open) = popup.compareAndSet(expected, ApplicationPopupState.Closed)
    override val subagentsSidebar = object : SubagentsSidebarViewModel {
        override val state = MutableStateFlow<SubagentsSidebarState>(SubagentsSidebarState.Ready(
            tab.agentId, null, listOf(TaskSessionGroup(TaskSessionStatus.Idle,
                listOf(catalogFixtureRow(AgentId(500), "Escape child", isChild = true)))),
        ))
        override val environments = emptyFlow<List<EnvironmentDescriptor>>()
        override val includeCompleted = MutableStateFlow(false)
        override fun setVisible(visible: Boolean) = Unit
        override fun retry() = error("Unexpected retry")
        override fun setIncludeCompleted(enabled: Boolean) = error("Unexpected includeCompleted change")
        override fun showMoreIdle() = error("Unexpected show more")
        override fun showLessIdle() = error("Unexpected show less")
        override fun toggleEnvironment(key: TaskEnvironmentKey) = error("Unexpected group change")
        override suspend fun setCompletion(from: SubagentsSidebarState.Ready, target: AgentId, outcome: AgentCompletionOutcome?) =
            error("Unexpected completion")
        override suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean =
            error("Unexpected row activation")
    }
}

private open class EscapePreview : WorkspacePreviewFixture() {
    override val state = MutableStateFlow<WorkspacePreviewState>(WorkspacePreviewState.File(
        target = WorkspaceFileTarget("scene", "Scene", "/", "/escape.html"),
        loadState = WorkspaceFileLoadState.Loaded(WorkspaceFilePayload(
            "/escape.html", "text/html", WorkspaceFileKind.Html, 16, textContent = "<p>Escape</p>",
        )),
        htmlBundleState = WorkspaceHtmlBundleState.Loaded(HtmlPreviewBundle("<p>Escape</p>", emptyList())),
    ))
    val file get() = state.value as WorkspacePreviewState.File
    override val activationRequests = MutableStateFlow(0L)
    override fun toggleExpanded() { state.value = file.copy(expandedInApp = !file.expandedInApp) }
    override fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String) =
        error("Unexpected file open")
    override fun openReview(
        sourceAgentId: AgentId, sourceTitle: String, environmentName: String?, turnLabel: String,
        patches: List<WorkspaceReviewPatch>,
    ) = error("Unexpected Review open")
    override fun selectReviewPatch(index: Int) = error("Unexpected Review selection")
    override fun setMode(mode: DocumentPreviewMode) = error("Unexpected mode change")
    override fun openHtmlLocally() = error("Unexpected HTML open")
    override fun retryFile() = error("Unexpected retry")
}

private fun OffscreenScene.overlayDescriptionFocused(label: String) = nodes().any {
    it.config.getOrNull(SemanticsProperties.Focused) == true &&
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
}

private suspend fun OffscreenScene.requestOverlayFocus(label: String) {
    val action = nodes().firstNotNullOf {
        if (it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true)
            it.config.getOrNull(SemanticsActions.RequestFocus)?.action else null
    }
    assertTrue(action())
    settle("$label focused") { overlayDescriptionFocused(label) }
}

private object OverlayRasterRenderer : UiRenderer by BrowserUiRenderer {
    @Composable
    override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
        onSubmit: (String, Int) -> Unit, label: String, enabled: Boolean, readOnly: Boolean,
        autoFocus: Boolean, multiline: Boolean, maximumLines: Int, submitKey: SubmitKey, revision: Long?,
    ) { Text(label) }
}

private suspend fun awaitOverlay(label: String, host: HTMLElement, condition: () -> Boolean) {
    try {
        withTimeout(12_000) { while (!condition()) delay(16) }
    } catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
        val f = overlayDomElement(host, "iframe[data-kodex-workspace-html]")
        throw AssertionError(
            "awaitOverlay($label) timed out; frameNull=${f == null} frameVis=${f?.style?.visibility}; " +
                "labels: ${overlayDomLabels(host)}; dom: ${overlayDomSummary(host)}",
            failure,
        )
    }
}

private fun overlayDomSummary(host: HTMLElement): String = js("""{
    function walk(root) {
        return Array.from(root.querySelectorAll("*")).map(n => {
            const role = n.getAttribute("role") || "";
            const label = n.getAttribute("aria-label") || "";
            const hidden = n.getAttribute("aria-hidden") || "";
            const txt = (n.childNodes.length === 1 && n.firstChild.nodeType === 3) ? n.textContent.trim().slice(0, 30) : "";
            const sub = n.shadowRoot ? "[SHADOW:" + walk(n.shadowRoot) + "]" : "";
            return n.tagName + (role ? "(" + role + ")" : "") + (label ? "[" + label + "]" : "") + (hidden ? "{ah=" + hidden + "}" : "") + (txt ? "='" + txt + "'" : "") + sub;
        }).join(", ");
    }
    return walk(host).slice(0, 900);
}""")

private suspend fun awaitOverlayFrames() = repeat(3) {
    suspendCoroutine<Unit> { continuation -> window.requestAnimationFrame { continuation.resume(Unit) } }
}

private fun overlayDomKey(
    target: HTMLElement, key: String, shift: Boolean = false, ctrl: Boolean = false, code: String = key,
): Boolean {
    val keyCode = when (key) {
        "Escape" -> 27
        " " -> 32
        "Enter" -> 13
        else -> 0
    }
    val down = overlayKeyboardEvent("keydown", key, code, keyCode, shift, ctrl)
    target.dispatchEvent(down)
    target.dispatchEvent(overlayKeyboardEvent("keyup", key, code, keyCode, shift, ctrl))
    return down.defaultPrevented
}

private fun overlayKeyboardEvent(
    type: String, key: String, code: String, keyCode: Int, shift: Boolean, ctrl: Boolean,
): KeyboardEvent =
    js("new KeyboardEvent(type, {key, code, keyCode, which: keyCode, shiftKey: shift, ctrlKey: ctrl, bubbles: true, composed: true, cancelable: true})")

private fun overlayDomLabels(host: HTMLElement): String = js("""{
    function labels(root) {
        return Array.from(root.querySelectorAll("*")).flatMap(n =>
            [n.getAttribute("aria-label"), ...(n.shadowRoot ? labels(n.shadowRoot) : [])]).filter(Boolean);
    }
    return labels(host).join(" | ");
}""")

// Synthetic browser pointer events cannot acquire real pointer capture; stub it for this target only.
private fun stubOverlayPointerCapture(target: HTMLElement): Unit = js("""{
    let captured = null;
    target.setPointerCapture = id => { captured = id; };
    target.hasPointerCapture = id => captured === id;
    target.releasePointerCapture = () => { captured = null; };
}""")

private fun overlaySplitterPress(): PointerEvent =
    js("new PointerEvent('pointerdown', {pointerId: 1, pointerType: 'mouse', button: 0, buttons: 1, clientX: 10})")

private fun overlayWindowEscape(modifier: String): KeyboardEvent = js("""new KeyboardEvent('keydown', {
    key: 'Escape', code: 'Escape', cancelable: true, shiftKey: modifier === 'Shift',
    ctrlKey: modifier === 'Control', altKey: modifier === 'Alt', metaKey: modifier === 'Meta'
})""")

private fun overlayDomElement(host: HTMLElement, selector: String): HTMLElement? = js("""{
    function find(root) {
        const direct = root.querySelector(selector);
        if (direct) return direct;
        for (const node of root.querySelectorAll("*")) if (node.shadowRoot) {
            const found = find(node.shadowRoot);
            if (found) return found;
        }
        return null;
    }
    return find(host);
}""")
