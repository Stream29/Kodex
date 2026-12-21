@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.window.ComposeViewport
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
import io.github.stream29.kodex.app.agent.contract.AgentTerminal
import io.github.stream29.kodex.app.agent.contract.AgentTerminalRegistry
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexWindow
import io.github.stream29.kodex.app.agent.contract.RequestUserInputState
import io.github.stream29.kodex.app.agent.contract.RequestUserInputViewModel
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.ChildNavigationOrigin
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.app.application.contract.EnvironmentFileKind
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLoadState
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentFilePayload
import io.github.stream29.kodex.app.application.contract.EnvironmentFileRead
import io.github.stream29.kodex.app.application.contract.EnvironmentFileReader
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesState
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesViewModel
import io.github.stream29.kodex.app.application.contract.EnvironmentHtmlBundleState
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewState
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewViewModel
import io.github.stream29.kodex.app.application.contract.EnvironmentReviewPatch
import io.github.stream29.kodex.app.application.contract.FileIdentity
import io.github.stream29.kodex.app.application.contract.FileReadCondition
import io.github.stream29.kodex.app.application.contract.HtmlPreviewBundle
import io.github.stream29.kodex.app.application.contract.SettingsPopupTarget
import io.github.stream29.kodex.app.application.contract.SidebarLocalSeed
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.application.contract.SidebarWidthRequests
import io.github.stream29.kodex.app.application.contract.WorkingDirectoryTarget
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryMessageEvent
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.session.contract.AgentParentAnchor
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.DraftProviderSelection
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.ui.WithBrowserComponentRenderers
import io.github.stream29.kodex.app.ui.WithBrowserFocusHost
import io.github.stream29.kodex.cli.settings.MinimumSidebarWidthColumns
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SettingsHostCapabilities
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.wasm.onWasmReady
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLDivElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLIFrameElement
import kotlin.coroutines.resume
import kotlin.io.encoding.Base64
import kotlin.js.js
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

private val ViewportPngBytes: ByteArray = Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAADUlEQVR4nGP4zwAE/wEHAAH/4iOeWQAAAABJRU5ErkJggg==",
)

private fun viewportImagePayload(path: String): EnvironmentFilePayload =
    EnvironmentFilePayload(
        canonicalPath = path,
        mimeType = "image/png",
        kind = EnvironmentFileKind.Image,
        sizeBytes = ViewportPngBytes.size.toLong(),
        binaryContent = ViewportPngBytes,
        imageWidth = 2,
        imageHeight = 1,
    )

private fun viewportHtmlFile(
    location: EnvironmentFileLocation = EnvironmentFileLocation("env-linux", "/repo/report.html"),
    expandedInApp: Boolean = false,
): EnvironmentPreviewState.File =
    EnvironmentPreviewState.File(
        location = location,
        htmlBundleRoot = "/repo",
        documentMode = DocumentPreviewMode.Render,
        loadState = EnvironmentFileLoadState.Loaded(
            EnvironmentFilePayload(
                canonicalPath = location.path,
                mimeType = "text/html",
                kind = EnvironmentFileKind.Html,
                sizeBytes = 32L,
                textContent = "<html><body>Hello</body></html>",
            ),
        ),
        htmlBundleState = EnvironmentHtmlBundleState.Loaded(
            HtmlPreviewBundle(srcdoc = "<html><body>Hello</body></html>", warnings = emptyList()),
        ),
        expandedInApp = expandedInApp,
    )

private fun viewportDirectImageFile(
    location: EnvironmentFileLocation = EnvironmentFileLocation("env-linux", "/repo/assets/direct.png"),
): EnvironmentPreviewState.File =
    EnvironmentPreviewState.File(
        location = location,
        htmlBundleRoot = "/repo",
        documentMode = DocumentPreviewMode.Render,
        loadState = EnvironmentFileLoadState.Loaded(viewportImagePayload(location.path)),
    )

private suspend fun awaitViewportWasmReady() {
    suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
}

private suspend fun nextBrowserFrame() {
    val frame = CompletableDeferred<Unit>()
    val id = window.requestAnimationFrame { frame.complete(Unit) }
    try {
        withTimeout(5_000) { frame.await() }
    } finally {
        window.cancelAnimationFrame(id)
    }
}

private suspend fun pumpBrowserFrames(count: Int = 4) {
    repeat(count) { nextBrowserFrame() }
}

private suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean): Boolean {
    val deadline = currentTimeMs() + timeoutMs
    while (currentTimeMs() < deadline) {
        if (predicate()) return true
        nextBrowserFrame()
    }
    return predicate()
}

private fun currentTimeMs(): Double = js("performance.now()")

private fun diagnoseViewport(host: HTMLElement): String = js("""{
    const c = host.shadowRoot?.querySelector('canvas') ||
        [...host.querySelectorAll('div')].map(d => d.shadowRoot?.querySelector('canvas')).find(Boolean) ||
        host.querySelector('canvas');
    const cr = c ? c.getBoundingClientRect() : null;
    const hr = host.getBoundingClientRect();
    const sr = c?.getRootNode();
    const srHtml = sr && sr.innerHTML ? sr.innerHTML.slice(0, 800) : 'none';
    return 'win=' + window.innerWidth + 'x' + window.innerHeight +
        ' host=' + hr.width + 'x' + hr.height +
        ' canvas=' + (c ? (c.width + 'x' + c.height + ' css=' + cr.width + 'x' + cr.height) : 'null') +
        ' iframes=' + host.querySelectorAll('iframe').length +
        ' sr=' + srHtml;
}""")

private fun findViewportCanvas(host: HTMLElement): HTMLCanvasElement? = js("""{
    if (host.shadowRoot) {
        const direct = host.shadowRoot.querySelector('canvas');
        if (direct) return direct;
    }
    for (const node of host.querySelectorAll('div')) {
        if (!node.shadowRoot) continue;
        const c = node.shadowRoot.querySelector('canvas');
        if (c) return c;
    }
    return host.querySelector('canvas');
}""")

private fun activateComposeA11y(host: HTMLElement): Boolean = js("""{
    const roots = [host];
    if (host.shadowRoot) roots.push(host.shadowRoot);
    for (const node of host.querySelectorAll('div')) {
        if (node.shadowRoot) roots.push(node.shadowRoot);
    }
    for (const root of roots) {
        const trigger = root.querySelector('input[aria-label], button[aria-label], [role="button"]');
        if (trigger && /accessibility/i.test((trigger.getAttribute('aria-label') || '') + ' ' + (trigger.textContent || ''))) {
            trigger.click();
            return true;
        }
    }
    return false;
}""")

private fun findA11yControl(host: HTMLElement, query: String): HTMLElement? = js("""{
    const roots = [host];
    if (host.shadowRoot) roots.push(host.shadowRoot);
    for (const node of host.querySelectorAll('div')) {
        if (node.shadowRoot) roots.push(node.shadowRoot);
    }
    for (const root of roots) {
        const all = root.querySelectorAll('[role="button"], button');
        for (const el of all) {
            const label = (el.getAttribute('aria-label') || '').trim();
            const text = (el.textContent || '').trim();
            if (label === query || text === query) return el;
        }
    }
    return null;
}""")

private fun findViewerToolbarControl(host: HTMLElement, query: String): HTMLElement? = js("""{
    const roots = [host];
    if (host.shadowRoot) roots.push(host.shadowRoot);
    for (const node of host.querySelectorAll('div')) {
        if (node.shadowRoot) roots.push(node.shadowRoot);
    }
    for (const root of roots) {
        let afterViewerMarker = false;
        const all = root.querySelectorAll('[role="button"], button');
        for (const el of all) {
            const label = (el.getAttribute('aria-label') || '').trim();
            const text = (el.textContent || '').trim();
            if (text === '100%' || label === '100%') {
                afterViewerMarker = true;
                if (query === '100%') return el;
                continue;
            }
            if (afterViewerMarker && (label === query || text === query)) return el;
        }
    }
    return null;
}""")

private fun dumpA11yControls(host: HTMLElement): String = js("""{
    const roots = [host];
    if (host.shadowRoot) roots.push(host.shadowRoot);
    for (const node of host.querySelectorAll('div')) {
        if (node.shadowRoot) roots.push(node.shadowRoot);
    }
    const items = [];
    for (const root of roots) {
        for (const el of root.querySelectorAll('[role="button"], button, [aria-label]')) {
            const label = (el.getAttribute('aria-label') || '').trim();
            const text = (el.textContent || '').trim();
            items.push(el.tagName + '[role=' + (el.getAttribute('role') || '') + ',label=' + label + ',text=' + text + ']');
        }
    }
    return items.join(' | ');
}""")

private fun dispatchCanvasWheel(
    canvas: HTMLCanvasElement,
    deltaX: Double,
    deltaY: Double,
    deltaMode: Int,
    ctrlKey: Boolean,
): Boolean = js("""{
    const rect = canvas.getBoundingClientRect();
    const ev = new WheelEvent('wheel', {
        clientX: rect.left + rect.width * 0.5,
        clientY: rect.top + rect.height * 0.6,
        deltaX,
        deltaY,
        deltaMode,
        ctrlKey,
        bubbles: true,
        cancelable: true,
    });
    canvas.dispatchEvent(ev);
    return ev.defaultPrevented;
}""")

private fun dispatchCanvasKey(canvas: HTMLCanvasElement, key: String, code: String): Unit = js("""{
    canvas.dispatchEvent(new KeyboardEvent('keydown', { key, code, bubbles: true, cancelable: true }));
    canvas.dispatchEvent(new KeyboardEvent('keyup', { key, code, bubbles: true, cancelable: true }));
}""")

private fun queryHtmlPreviewFrame(host: HTMLElement): HTMLIFrameElement? =
    host.querySelector("iframe[data-kodex-environment-html]") as? HTMLIFrameElement

private fun queryMermaidViewerFrame(host: HTMLElement): HTMLIFrameElement? =
    host.querySelector("iframe[data-kodex-mermaid='viewer']") as? HTMLIFrameElement

private suspend fun withBrowserViewport(
    content: @Composable () -> Unit,
    verify: suspend (host: HTMLDivElement, canvas: HTMLCanvasElement) -> Unit,
) {
    withContext(Dispatchers.Default) {
        awaitViewportWasmReady()
        val host = (document.createElement("div") as HTMLDivElement).apply {
            style.cssText = "position:fixed;left:0;top:0;width:1040px;height:680px;overflow:auto;z-index:9999;background:#fff"
        }
        document.body!!.appendChild(host)
        var mounted by mutableStateOf(true)
        try {
            ComposeViewport(host) {
                if (mounted) {
                    WithBrowserFocusHost(host) {
                        WithBrowserComponentRenderers {
                            MaterialTheme { content() }
                        }
                    }
                }
            }
            assertTrue(waitUntil(5_000L) { findViewportCanvas(host) != null }, "ComposeViewport canvas did not mount")
            val canvas = assertNotNull(findViewportCanvas(host))
            canvas.focus()
            pumpBrowserFrames(4)
            activateComposeA11y(host)
            pumpBrowserFrames(6)
            verify(host, canvas)
        } finally {
            mounted = false
            pumpBrowserFrames(4)
            host.remove()
        }
    }
}

val composeApplicationScreenEnlargedPreviewTest by testSuite {
    test("real WheelEvent on ComposeViewport ImageViewer zooms across Pixel/Line/Page and consumes zero-delta and ctrlKey without scroll penetration") {
        withContext(Dispatchers.Default) {
            awaitViewportWasmReady()
            val viewer = EnlargedImage(
                bitmap = ImageBitmap(800, 600),
                title = "wheel-dom-image",
                actions = emptyList(),
                triggerFocus = FocusRequester(),
                origin = EnlargedPreviewOrigin.Conversation(GraphicalRootOwnerKey(Any())),
            )
            withBrowserViewport(
                content = {
                    ImageViewer(viewer = viewer, enabled = true, onClose = {})
                },
            ) { host, canvas ->
                assertTrue(
                    waitUntil { viewer.viewport.usable },
                    "ImageViewer viewport did not become usable: state=${viewer.viewport.state} size=${viewer.viewport.lastValidViewportCssSize} diag=${diagnoseViewport(host)}",
                )
                val initialScale = assertNotNull(viewer.viewport.currentTransform()).scale

                // Pixel mode zoom in consumes WheelEvent (preventDefault() == true) and increases scale
                assertTrue(
                    dispatchCanvasWheel(canvas, deltaX = 0.0, deltaY = -120.0, deltaMode = 0, ctrlKey = false),
                    "Pixel wheel must call preventDefault() to stop page scroll penetration",
                )
                pumpBrowserFrames(2)
                val afterPixel = assertNotNull(viewer.viewport.currentTransform()).scale
                assertTrue(afterPixel > initialScale, "Expected scale increase after pixel wheel: $initialScale -> $afterPixel")

                // Line mode zoom in consumes WheelEvent and increases scale further
                assertTrue(
                    dispatchCanvasWheel(canvas, deltaX = 0.0, deltaY = -3.0, deltaMode = 1, ctrlKey = false),
                    "Line wheel must call preventDefault()",
                )
                pumpBrowserFrames(2)
                val afterLine = assertNotNull(viewer.viewport.currentTransform()).scale
                assertTrue(afterLine > afterPixel, "Expected scale increase after line wheel")

                // Horizontal deltaY == 0 still consumes WheelEvent without changing scale
                assertTrue(
                    dispatchCanvasWheel(canvas, deltaX = 40.0, deltaY = 0.0, deltaMode = 0, ctrlKey = false),
                    "Horizontal deltaY=0 wheel must call preventDefault()",
                )
                pumpBrowserFrames(2)
                assertTrue(abs(assertNotNull(viewer.viewport.currentTransform()).scale - afterLine) < 1e-9)

                // Trackpad pinch (ctrlKey = true) consumes WheelEvent so browser page zoom cannot hijack it
                assertTrue(
                    dispatchCanvasWheel(canvas, deltaX = 0.0, deltaY = -40.0, deltaMode = 0, ctrlKey = true),
                    "ctrlKey pinch wheel must call preventDefault()",
                )
                pumpBrowserFrames(2)
                assertTrue(assertNotNull(viewer.viewport.currentTransform()).scale > afterLine)
            }
        }
    }

    test("ComposeApplicationScreen in ComposeViewport integrates HTML preemption & iframe hiding, Mermaid mutual exclusion, tab rules, WheelEvent consumption, OpenFile focus suppression, and single-layer Escape stack") {
        withContext(Dispatchers.Default) {
            awaitViewportWasmReady()
            val convMarkdown = """
                [![thumb-html](assets/thumb.png)](report.html)

                ```mermaid
                flowchart LR
                  A --> B
                ```
            """.trimIndent()
            val previewVm = ViewportFakePreviewViewModel(initial = viewportHtmlFile(expandedInApp = false))
            val sidebarVm = ViewportFakeSidebarSettingsViewModel(initialRight = ToolWindowId.Preview)
            val appVm = ViewportFakeApplicationViewModel(
                preview = previewVm,
                markdownMessage = convMarkdown,
            )

            withBrowserViewport(
                content = {
                    ComposeApplicationScreen(
                        viewModel = appVm,
                        newLineKey = MutableStateFlow(NewLineKey.ShiftEnter),
                        sidebarSettings = sidebarVm,
                        onOperationFailure = {},
                        openExternalUrl = { true },
                        capabilities = SettingsHostCapabilities(),
                        browserSession = null,
                    )
                },
            ) { host, canvas ->
                // 1. HTML preview iframe mounts visibly in the right sidebar
                assertTrue(
                    waitUntil(5_000L) {
                        val frame = queryHtmlPreviewFrame(host)
                        frame != null && frame.style.visibility == "visible"
                    },
                    "Expected visible HTML preview iframe; diag=${diagnoseViewport(host)} controls=${dumpA11yControls(host)}",
                )
                val htmlFrame = assertNotNull(queryHtmlPreviewFrame(host))

                // Wait for conversation image to decode and expose its clickable image surface
                assertTrue(
                    waitUntil(5_000L) { findA11yControl(host, "thumb-html") != null },
                    "Conversation image did not become enlargeable; controls=${dumpA11yControls(host)}",
                )
                val imageEnlargeTrigger = assertNotNull(findA11yControl(host, "thumb-html"))
                imageEnlargeTrigger.click()
                assertTrue(
                    waitUntil(5_000L) { findA11yControl(host, "Close") != null && findA11yControl(host, "100%") != null },
                    "ImageViewer did not open; controls=${dumpA11yControls(host)}",
                )

                // While EnlargedImage is open: HTML iframe is HIDDEN (not detached), and NO MermaidViewerFrame is mounted!
                assertTrue(
                    waitUntil(3_000L) { htmlFrame.style.visibility == "hidden" },
                    "HTML iframe must hide under EnlargedImage",
                )
                assertTrue(htmlFrame.isConnected, "HTML iframe must stay connected without reloading")
                assertEquals("none", htmlFrame.style.getPropertyValue("pointer-events"))
                assertEquals("true", htmlFrame.getAttribute("aria-hidden"))
                assertNull(queryMermaidViewerFrame(host), "MermaidViewerFrame must not mount for EnlargedImage")

                // Real DOM WheelEvent on canvas while EnlargedImage is open is consumed (no page scroll penetration)
                assertTrue(
                    dispatchCanvasWheel(canvas, deltaX = 0.0, deltaY = -120.0, deltaMode = 0, ctrlKey = false),
                    "WheelEvent on ComposeApplicationScreen ImageViewer must call preventDefault()",
                )

                // 2. External HTML expansion preempts EnlargedImage and permanently clears M (no resurrection after closing HTML)
                previewVm.setFile(viewportHtmlFile(expandedInApp = true))
                assertTrue(
                    waitUntil(5_000L) {
                        findA11yControl(host, "100%") == null &&
                            htmlFrame.style.visibility == "visible" &&
                            findA11yControl(host, "Restore preview to sidebar") != null
                    },
                    "HTML expansion must preempt EnlargedImage and show HTML iframe; controls=${dumpA11yControls(host)}",
                )
                previewVm.setFile(viewportHtmlFile(expandedInApp = false))
                assertTrue(
                    waitUntil(5_000L) {
                        findA11yControl(host, "Restore preview to sidebar") == null &&
                            findA11yControl(host, "Enlarge preview") != null
                    },
                    "Step 2: HTML preview did not collapse back to sidebar; controls=${dumpA11yControls(host)}",
                )
                pumpBrowserFrames(6)
                assertNull(
                    findA11yControl(host, "100%"),
                    "Step 2: Old EnlargedImage must NOT resurrect after HTML closes; controls=${dumpA11yControls(host)}",
                )
                assertNull(
                    findA11yControl(host, "Close"),
                    "Step 2: Unexpected Close button after HTML closes; controls=${dumpA11yControls(host)}",
                )

                // 3. Switch to Preview DirectImage -> wait for image surface to sync -> top bar & body dual triggers work,
                //    Preview DirectImage survives tab switch, and Escape restores focus to the triggering control!
                previewVm.setFile(viewportDirectImageFile())
                assertTrue(
                    waitUntil(5_000L) {
                        findA11yControl(host, "direct.png") != null &&
                            findA11yControl(host, "Enlarge preview") != null
                    },
                    "Preview direct image triggers did not sync; controls=${dumpA11yControls(host)}",
                )
                assertNotNull(findA11yControl(host, "Enlarge preview")).click()
                assertTrue(
                    waitUntil(5_000L) { findA11yControl(host, "Close") != null && findA11yControl(host, "100%") != null },
                    "Direct image viewer did not open from top bar; controls=${dumpA11yControls(host)}",
                )
                // Switch tab 1 -> tab 2: Preview DirectImage SURVIVES tab switch!
                appVm.selectSecondTab()
                assertTrue(
                    waitUntil(5_000L) { findA11yControl(host, "thumb-html") == null },
                    "Tab switch to tab 2 did not settle; controls=${dumpA11yControls(host)}",
                )
                assertNotNull(findA11yControl(host, "100%"), "Preview DirectImage must survive tab switch")

                // Single Escape closes viewer and restores focus to top-bar Enlarge preview trigger
                canvas.focus()
                dispatchCanvasKey(canvas, "Escape", "Escape")
                assertTrue(
                    waitUntil(5_000L) { findA11yControl(host, "Close") == null && findA11yControl(host, "100%") == null },
                    "Escape did not close ImageViewer",
                )
                pumpBrowserFrames(4)
                // Pressing Enter on canvas reactivates focused Enlarge preview trigger!
                canvas.focus()
                dispatchCanvasKey(canvas, "Enter", "Enter")
                assertTrue(
                    waitUntil(5_000L) { findA11yControl(host, "100%") != null },
                    "Focus was not restored to Enlarge preview trigger after Escape; controls=${dumpA11yControls(host)}",
                )
                canvas.focus()
                dispatchCanvasKey(canvas, "Escape", "Escape")
                assertTrue(waitUntil(5_000L) { findA11yControl(host, "Close") == null && findA11yControl(host, "100%") == null })

                // Also verify the second DirectImage entry point (clicking the centered image surface itself)
                assertNotNull(findA11yControl(host, "direct.png")).click()
                assertTrue(
                    waitUntil(5_000L) { findA11yControl(host, "100%") != null },
                    "Direct image viewer did not open from body surface; controls=${dumpA11yControls(host)}",
                )
                canvas.focus()
                dispatchCanvasKey(canvas, "Escape", "Escape")
                assertTrue(waitUntil(5_000L) { findA11yControl(host, "100%") == null })
                pumpBrowserFrames(4)
                canvas.focus()
                dispatchCanvasKey(canvas, "Enter", "Enter")
                assertTrue(
                    waitUntil(5_000L) { findA11yControl(host, "100%") != null },
                    "Focus was not restored to body direct.png trigger after Escape; controls=${dumpA11yControls(host)}",
                )
                canvas.focus()
                dispatchCanvasKey(canvas, "Escape", "Escape")
                assertTrue(waitUntil(5_000L) { findA11yControl(host, "100%") == null })

                // 4. Switch back to tab 1, open conversation EnlargedImage, click toolbar Open link (no draft):
                //    closes viewer, calls preview.openFile(report.html, "/repo"), and does NOT refocus old trigger!
                appVm.selectFirstTab()
                pumpBrowserFrames(6)
                previewVm.openedFiles.clear()
                assertTrue(waitUntil(5_000L) { findA11yControl(host, "thumb-html") != null })
                assertNotNull(findA11yControl(host, "thumb-html")).click()
                assertTrue(
                    waitUntil(5_000L) { findViewerToolbarControl(host, "Open link") != null },
                    "Step 4: ImageViewer toolbar Open link missing; controls=${dumpA11yControls(host)}",
                )
                assertNotNull(findViewerToolbarControl(host, "Open link")).click()
                assertTrue(
                    waitUntil(5_000L) { findA11yControl(host, "100%") == null && previewVm.openedFiles.isNotEmpty() },
                    "Open link in ImageViewer did not close viewer and open file",
                )
                assertEquals<List<Pair<EnvironmentFileLocation, String?>>>(
                    listOf(EnvironmentFileLocation("env-linux", "/repo/report.html") to "/repo"),
                    previewVm.openedFiles,
                )
                pumpBrowserFrames(4)
                // Pressing Enter must NOT re-open the old conversation EnlargedImage (refocus was suppressed)!
                dispatchCanvasKey(canvas, "Enter", "Enter")
                pumpBrowserFrames(4)
                assertNull(findA11yControl(host, "100%"), "OpenFile close must suppress refocusing old conversation trigger")

                // 5. OpenFile WITH unsaved draft confirmation: closes viewer, opens EnvironmentDraftConfirmation,
                //    confirmation keeps focus (old trigger never steals it), and Escape dismisses confirmation!
                previewVm.requireConfirmationOnOpen = true
                previewVm.resolvedReplacements.clear()
                previewVm.openedFiles.clear()
                assertNotNull(findA11yControl(host, "thumb-html")).click()
                assertTrue(
                    waitUntil(5_000L) { findViewerToolbarControl(host, "Open file preview") != null },
                    "Step 5: ImageViewer toolbar Open file preview missing; controls=${dumpA11yControls(host)}",
                )
                assertNotNull(findViewerToolbarControl(host, "Open file preview")).click()
                assertTrue(
                    waitUntil(5_000L) {
                        findA11yControl(host, "100%") == null &&
                            findA11yControl(host, "Keep editing") != null
                    },
                    "Draft confirmation did not open after Open file preview; controls=${dumpA11yControls(host)}",
                )
                assertEquals<List<Pair<EnvironmentFileLocation, String?>>>(
                    listOf(EnvironmentFileLocation("env-linux", "/repo/assets/thumb.png") to "/repo"),
                    previewVm.openedFiles,
                )
                pumpBrowserFrames(6)
                // Single Escape dismisses the confirmation dialog cleanly without re-opening ImageViewer
                canvas.focus()
                dispatchCanvasKey(canvas, "Escape", "Escape")
                assertTrue(
                    waitUntil(5_000L) { findA11yControl(host, "Keep editing") == null },
                    "Escape did not dismiss draft confirmation dialog",
                )
                assertEquals(listOf(false), previewVm.resolvedReplacements)
                assertNull(
                    findA11yControl(host, "100%"),
                    "Step 5: ImageViewer must remain closed after dismissing draft confirmation; controls=${dumpA11yControls(host)}",
                )

                // 6. Single-layer Escape stack: when pendingReplacement dialog stacks OVER an open EnlargedImage,
                //    first Escape dismisses ONLY the dialog while EnlargedImage stays open; second Escape closes EnlargedImage!
                previewVm.requireConfirmationOnOpen = false
                assertNotNull(findA11yControl(host, "thumb-html")).click()
                assertTrue(waitUntil(5_000L) { findA11yControl(host, "100%") != null })
                previewVm.setPendingReplacement(true)
                assertTrue(waitUntil(5_000L) { findA11yControl(host, "Keep editing") != null })

                canvas.focus()
                dispatchCanvasKey(canvas, "Escape", "Escape")
                assertTrue(waitUntil(5_000L) { findA11yControl(host, "Keep editing") == null })
                assertNotNull(findA11yControl(host, "100%"), "First Escape must only pop confirmation dialog, keeping ImageViewer open")

                canvas.focus()
                dispatchCanvasKey(canvas, "Escape", "Escape")
                assertTrue(waitUntil(5_000L) { findA11yControl(host, "100%") == null }, "Second Escape must close ImageViewer")

                // 7. Mutual exclusion with MermaidViewerFrame: opening Mermaid mounts its iframe, Escape unmounts it,
                //    and reopening ImageViewer never mounts MermaidViewerFrame.
                val mermaidBtn = assertNotNull(
                    findA11yControl(host, "Enlarge"),
                    "Step 7: Mermaid Enlarge button missing; controls=${dumpA11yControls(host)}",
                )
                mermaidBtn.click()
                assertTrue(
                    waitUntil(5_000L) { queryMermaidViewerFrame(host) != null && findA11yControl(host, "Copy source") != null },
                    "MermaidViewerFrame did not mount; controls=${dumpA11yControls(host)}",
                )
                canvas.focus()
                dispatchCanvasKey(canvas, "Escape", "Escape")
                assertTrue(
                    waitUntil(5_000L) { queryMermaidViewerFrame(host) == null && findA11yControl(host, "Copy source") == null },
                    "Escape did not unmount MermaidViewerFrame; controls=${dumpA11yControls(host)}",
                )
                assertNotNull(findA11yControl(host, "thumb-html")).click()
                assertTrue(waitUntil(5_000L) { findA11yControl(host, "100%") != null })
                assertNull(queryMermaidViewerFrame(host), "Reopening ImageViewer must not mount MermaidViewerFrame")
                dispatchCanvasKey(canvas, "Escape", "Escape")
                assertTrue(waitUntil(5_000L) { findA11yControl(host, "100%") == null })
            }
        }
    }
}

private class ViewportFakeSidebarSettingsViewModel(
    initialRight: ToolWindowId? = null,
) : SidebarSettingsViewModel {
    private val mutableState = MutableStateFlow(SidebarSettings(activeRight = initialRight))
    override val state: StateFlow<SidebarSettings> = mutableState.asStateFlow()
    private val mutableWidths = MutableStateFlow(SidebarWidthRequests(30.0, 34.0))
    override val requestedWidths: StateFlow<SidebarWidthRequests> = mutableWidths.asStateFlow()

    override fun resizeRequestedWidth(side: ToolWindowSide, columns: Double) {
        val clamped = columns.coerceAtLeast(MinimumSidebarWidthColumns.toDouble())
        when (side) {
            ToolWindowSide.Left -> mutableWidths.update { it.copy(left = clamped) }
            ToolWindowSide.Right -> mutableWidths.update { it.copy(right = clamped) }
        }
    }

    override fun initializeViewport(columns: Int) = Unit
    override fun restoreLocalState(seed: SidebarLocalSeed, onlyIfUntouched: Boolean) = Unit

    override suspend fun toggle(id: ToolWindowId) {
        mutableState.update { current ->
            when (id.side) {
                ToolWindowSide.Left -> current.copy(activeLeft = id.toggle(current.activeLeft))
                ToolWindowSide.Right -> current.copy(activeRight = id.toggle(current.activeRight))
            }
        }
    }

    override suspend fun collapse(side: ToolWindowSide) {
        mutableState.update { current ->
            when (side) {
                ToolWindowSide.Left -> current.copy(activeLeft = null)
                ToolWindowSide.Right -> current.copy(activeRight = null)
            }
        }
    }

    override suspend fun resizeLeft(columns: Int) = resizeRequestedWidth(ToolWindowSide.Left, columns.toDouble())
    override suspend fun resizeRight(columns: Int) = resizeRequestedWidth(ToolWindowSide.Right, columns.toDouble())
}

private class ViewportFakePreviewViewModel(
    initial: EnvironmentPreviewState,
) : EnvironmentPreviewViewModel {
    private val mutableState = MutableStateFlow(initial)
    override val state: StateFlow<EnvironmentPreviewState> = mutableState.asStateFlow()
    private val mutableActivations = MutableStateFlow(1L)
    override val activationRequests: StateFlow<Long> = mutableActivations.asStateFlow()
    private val mutablePendingReplacement = MutableStateFlow(false)
    override val pendingReplacement: StateFlow<Boolean> = mutablePendingReplacement.asStateFlow()

    val openedFiles = mutableListOf<Pair<EnvironmentFileLocation, String?>>()
    val resolvedReplacements = mutableListOf<Boolean>()
    var requireConfirmationOnOpen: Boolean = false

    fun setFile(file: EnvironmentPreviewState.File) {
        mutableState.value = file
    }

    fun setPendingReplacement(pending: Boolean) {
        mutablePendingReplacement.value = pending
    }

    override fun openFile(location: EnvironmentFileLocation, htmlBundleRoot: String?) {
        openedFiles += location to htmlBundleRoot
        mutableActivations.value += 1L
        if (requireConfirmationOnOpen) {
            mutablePendingReplacement.value = true
        }
    }

    override fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<EnvironmentReviewPatch>,
    ) = Unit

    override fun selectReviewPatch(index: Int) = Unit
    override fun setMode(mode: DocumentPreviewMode) {
        val current = mutableState.value as? EnvironmentPreviewState.File ?: return
        mutableState.value = current.copy(documentMode = mode)
    }

    override fun toggleExpanded() {
        val current = mutableState.value as? EnvironmentPreviewState.File ?: return
        mutableState.value = current.copy(expandedInApp = !current.expandedInApp)
    }

    override fun openHtmlLocally() = Unit
    override fun retryFile() = Unit
    override fun beginEdit() = Unit
    override fun updateDraft(identity: FileIdentity, text: String) = Unit
    override fun saveText(identity: FileIdentity, text: String) = Unit
    override fun exitEdit() = Unit
    override fun resolveReplacement(discard: Boolean) {
        resolvedReplacements += discard
        mutablePendingReplacement.value = false
    }

    override fun reconcileSave() = Unit
    override fun reloadDiskVersion() = Unit
}

private class ViewportFakeApplicationViewModel(
    preview: ViewportFakePreviewViewModel,
    markdownMessage: String,
) : ApplicationViewModel {
    private val tab1 = ViewportFakeAgentTabViewModel(AgentId(101), ViewportFakeAgentViewModel(markdownMessage))
    private val tab2 = ViewportFakeAgentTabViewModel(AgentId(102), ViewportFakeAgentViewModel("Second tab text"))
    private val mutableNavigation = MutableStateFlow(
        ApplicationNavigationState(listOf(tab1, tab2), ApplicationTabSelection.SelectedTab(0)),
    )
    override val summaries: StateFlow<Map<AgentId, AgentSummary>> = MutableStateFlow(emptyMap())
    override val navigation: StateFlow<ApplicationNavigationState> = mutableNavigation.asStateFlow()
    override val newSession: NewSessionViewModel = ViewportFakeNewSessionViewModel()
    override val popup: StateFlow<ApplicationPopupState> = MutableStateFlow(ApplicationPopupState.Closed)
    override val environmentFiles: EnvironmentFilesViewModel = object : EnvironmentFilesViewModel {
        override val state: StateFlow<EnvironmentFilesState> = MutableStateFlow(EnvironmentFilesState())
        override fun toggleDirectory(path: String) = Unit
        override fun refreshDirectory(path: String) = Unit
    }
    override val environmentPreview: EnvironmentPreviewViewModel = preview
    override val environmentFileReader: EnvironmentFileReader = object : EnvironmentFileReader {
        override suspend fun read(
            location: EnvironmentFileLocation,
            maxBytes: Long?,
            condition: FileReadCondition,
        ): EnvironmentFileRead = EnvironmentFileRead.Content(viewportImagePayload(location.path), version = null)
    }

    fun selectFirstTab() {
        mutableNavigation.update { it.copy(selection = ApplicationTabSelection.SelectedTab(0)) }
    }

    fun selectSecondTab() {
        mutableNavigation.update { it.copy(selection = ApplicationTabSelection.SelectedTab(1)) }
    }

    override fun subscribeSummaries(observer: (Map<AgentId, AgentSummary>) -> Unit): AutoCloseable = AutoCloseable {}
    override suspend fun openSession(rootAgentId: AgentId): AgentTabViewModel = tab1
    override suspend fun restoreTabs(expected: ApplicationNavigationState, agentIds: List<AgentId>, selected: AgentId?) = Unit
    override suspend fun enterChild(source: AgentPageActionTarget, childAgentId: AgentId, origin: ChildNavigationOrigin) = Unit
    override suspend fun returnToParent(source: AgentPageActionTarget, anchor: AgentParentAnchor?) = Unit
    override suspend fun selectTab(target: AgentTabViewModel): Boolean {
        val idx = mutableNavigation.value.tabs.indexOfFirst { it === target }
        if (idx < 0) return false
        mutableNavigation.update { it.copy(selection = ApplicationTabSelection.SelectedTab(idx)) }
        return true
    }

    override suspend fun openNewSession(environmentId: String?, cwd: String?) = Unit
    override suspend fun closeTab(target: AgentTabViewModel): Boolean = false
    override suspend fun closeOtherTabs(target: AgentTabViewModel): Boolean = false
    override suspend fun closeTabsToRight(target: AgentTabViewModel): Boolean = false
    override suspend fun closeAllTabs(): Boolean = false
    override suspend fun archiveSession(target: AgentTabViewModel, closeTab: Boolean): Boolean = false
    override suspend fun unarchiveSession(target: AgentTabViewModel): Boolean = false
    override suspend fun resumeAgent(target: AgentTabViewModel): Boolean = false
    override suspend fun submitNewSession(expectedRevision: Long): AgentTabViewModel? = null
    override suspend fun openSettings(target: SettingsPopupTarget, initialPage: SettingsPage): ApplicationPopupState.Settings? = null
    override suspend fun openWorkingDirectory(target: WorkingDirectoryTarget): ApplicationPopupState.WorkingDirectory? = null
    override suspend fun openRename(rootAgentId: AgentId, ownerTab: AgentTabViewModel?): ApplicationPopupState.RenameSession = error("Unused")
    override fun canDeleteOpenRoot(rootAgentId: AgentId): Boolean = false
    override suspend fun openDelete(rootAgentId: AgentId, ownerTab: AgentTabViewModel?): ApplicationPopupState.DeleteSession? = null
    override suspend fun openLogin(returnTo: ApplicationPopupState.Settings, target: OpenAiOAuthTarget): ApplicationPopupState.Login = error("Unused")
    override fun dismissPopup(expected: ApplicationPopupState.Open): Boolean = false
    override suspend fun shutdown() = close()
    override fun close() = Unit
}

private class ViewportFakeAgentTabViewModel(
    override val agentId: AgentId,
    agentVm: AgentViewModel,
) : AgentTabViewModel {
    override val agent: StateFlow<AgentViewModel?> = MutableStateFlow(agentVm)
    override val lifecycle: StateFlow<PersistedSessionLifecycleState> = MutableStateFlow(PersistedSessionLifecycleState.Open)
    override val activated: Boolean = true
    override fun activate() = Unit
    override fun close() = Unit
    override suspend fun shutdown() = Unit
}

private class ViewportFakeComposerViewModel(owner: String) : ComposerViewModel {
    private val mutableState = MutableStateFlow(ComposerState(ComposerOwnerId(owner)))
    override val state: StateFlow<ComposerState> = mutableState.asStateFlow()
    override fun update(text: String, cursorOffset: Int): Long {
        val next = mutableState.value.revision + 1L
        mutableState.value = mutableState.value.copy(text = text, cursorOffset = cursorOffset, revision = next)
        return next
    }

    override fun clear(expectedRevision: Long): Boolean = true
    override suspend fun submit(expectedRevision: Long) = Unit
    override fun close() = Unit
}

private object ViewportFakeRuntimeConfig : RuntimeConfigurationViewModel {
    override val state: StateFlow<RuntimeConfigurationState> = MutableStateFlow(
        RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Responses(
                providerId = "p1",
                model = OpenAiModelId("gpt-5.4"),
                reasoning = ReasoningEffort.Medium,
                tier = ServiceTier.Default,
            ),
        ),
    )
    override val controls: StateFlow<List<RuntimeMenuControl>> = MutableStateFlow(emptyList())
    override fun submit(selection: RuntimeMenuSelection, resume: Boolean) = Unit
    override suspend fun select(selection: RuntimeMenuSelection): RuntimeConfigurationResult = RuntimeConfigurationResult.Closed
    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
    ): RuntimeConfigurationResult = RuntimeConfigurationResult.Closed

    override suspend fun updateAcpConfigOption(configId: String, value: String) = Unit
    override fun close() = Unit
}

private class ViewportFakeNewSessionViewModel : NewSessionViewModel {
    override val composer: ComposerViewModel = ViewportFakeComposerViewModel("new-session")
    override val runtimeConfiguration: RuntimeConfigurationViewModel = ViewportFakeRuntimeConfig
    override val models: StateFlow<List<ModelInfo>> = MutableStateFlow(emptyList())
    override val settings: StateFlow<NewSessionDraftSettings> = MutableStateFlow(
        NewSessionDraftSettings(cwd = AgentCwd("env-linux", "/repo"), providerSelection = DraftProviderSelection.Unselected),
    )
    override val submissionBlock: StateFlow<String?> = MutableStateFlow(null)
    override val environments: StateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(
        listOf(
            EnvironmentDescriptor(
                environmentId = EnvironmentId("env-linux"),
                displayName = "linux-box",
                osPlatform = OsPlatform.Linux,
                hostname = "linux-box",
                status = EnvironmentStatus.Online,
            ),
        ),
    )
    override suspend fun updateModel(model: OpenAiModelId) = Unit
    override suspend fun updateWorkingDirectory(workingDirectory: String) = Unit
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = Unit
    override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier) = Unit
    override suspend fun submit(expectedRevision: Long): AgentTabViewModel? = null
    override fun close() = Unit
}

private class ViewportFakeAgentViewModel(
    markdownMessage: String,
) : AgentViewModel, AgentSettingsViewModel by ViewportFakeAgentSettings {
    override val composer: ComposerViewModel = ViewportFakeComposerViewModel("agent")
    override val history: AgentHistoryViewModel = ViewportFakeHistoryViewModel(markdownMessage)
    override val historyIndex: HistoryIndexViewModel = object : HistoryIndexViewModel {
        override val window: StateFlow<HistoryIndexWindow> = MutableStateFlow(HistoryIndexWindow(1L, emptyList()))
        override val isActive: Boolean = true
        override fun contains(generation: Long, index: Long): Boolean = false
        override fun checkOut(generation: Long, index: Long): Boolean = false
        override fun close() = Unit
    }
    override val runtimeConfiguration: RuntimeConfigurationViewModel = ViewportFakeRuntimeConfig
    override val requestUserInput: RequestUserInputViewModel = object : RequestUserInputViewModel {
        override val state: StateFlow<RequestUserInputState> = MutableStateFlow(RequestUserInputState.Idle)
        override fun selectOption(askId: io.github.stream29.kodex.agentstorage.cleanmodels.AskId, questionId: String, label: String): Boolean = false
        override fun selectOther(askId: io.github.stream29.kodex.agentstorage.cleanmodels.AskId, questionId: String): Boolean = false
        override fun updateFreeForm(askId: io.github.stream29.kodex.agentstorage.cleanmodels.AskId, questionId: String, text: String): Boolean = false
        override suspend fun submit(askId: io.github.stream29.kodex.agentstorage.cleanmodels.AskId, expectedRevision: Long) = Unit
        override fun close() = Unit
    }
    override val terminals: AgentTerminalRegistry = object : AgentTerminalRegistry {
        override val terminals: StateFlow<Map<EnvironmentTerminalRef, AgentTerminal>> = MutableStateFlow(emptyMap())
    }
    override val state: StateFlow<AgentStateSnapshot> = MutableStateFlow(AgentStateSnapshot(AgentStateValue.AssistantMessage))
    override val turnState: StateFlow<TurnState> = MutableStateFlow(TurnState.NotActive)
    override val head: StateFlow<TimelineHead> = MutableStateFlow(TimelineHead(RevertClock(0L), 1L))
    override val tokenCount: StateFlow<Long?> = MutableStateFlow(null)
    override val pendingSteer: StateFlow<List<AgentCommit.Steerable>> = MutableStateFlow(emptyList())
    override val historyAction: StateFlow<AgentHistoryActionState> = MutableStateFlow(AgentHistoryActionState.None)
    override val lifecycle: StateFlow<AgentLifecycleState> = MutableStateFlow(AgentLifecycleState.Open)
    override fun resume() = Unit
    override fun cancel() = Unit
    override fun forceCompact(resume: Boolean) = Unit
    override fun requestHistoryRevert(untilExclusive: Long, expectedGeneration: Long): Long = 0L
    override suspend fun forkHistory(untilExclusive: Long, expectedGeneration: Long): AgentId = AgentId(1)
    override suspend fun revertHistory(untilExclusive: Long, expectedGeneration: Long, resume: Boolean) = Unit
    override fun dismissHistoryRevert(requestId: Long) = Unit
    override fun confirmHistoryRevert(requestId: Long, resume: Boolean) = Unit
    override fun close() = Unit
}

private object ViewportFakeAgentSettings : AgentSettingsViewModel {
    override val models: StateFlow<List<ModelInfo>> = MutableStateFlow(emptyList())
    override val settings: StateFlow<KodexAgentSettings> = MutableStateFlow(
        KodexAgentSettings(
            cwd = AgentCwd("env-linux", "/repo"),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("p1", OpenAiModelId("gpt-5.4"))),
        ),
    )
    override suspend fun updateModel(model: OpenAiModelId) = Unit
    override suspend fun updateWorkingDirectory(workingDirectory: String) = Unit
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = Unit
    override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier) = Unit
}

private class ViewportFakeHistoryViewModel(markdownMessage: String) : AgentHistoryViewModel {
    private val item: MessageHistoryItemViewModel = object : MessageHistoryItemViewModel {
        override val index: Long = 1L
        override val rowKey: HistoryRowKey = HistoryRowKey(1L, 0)
        override val message: HistoryMessageEvent = HistoryMessageEvent.Assistant(
            AssistantMessage.Final(listOf(ContentItem.OutputText(markdownMessage))),
        )
        override val elapsed: Duration = Duration.ZERO
        override suspend fun readTimestamp(): Instant? = null
    }
    private val window = object : HistoryItemWindow {
        override val generation: Long = 1L
        override val size: Int = 1
        override val hasOlder: Boolean = false
        override val hasNewer: Boolean = false
        override fun peek(index: Int): HistoryItemViewModel = item
        override fun get(index: Int): HistoryItemViewModel = item
    }
    override val historyItems: StateFlow<HistoryItemWindow> = MutableStateFlow(window)
    override val loadState: StateFlow<AgentHistoryLoadState> = MutableStateFlow(AgentHistoryLoadState.Ready)
    override val pendingTools: StateFlow<List<PendingRecord>> = MutableStateFlow(emptyList())
    override val streamingItem: StateFlow<HistoryStreamingItem?> = MutableStateFlow(null)
    override val activeTurnDuration: StateFlow<Duration?> = MutableStateFlow(null)
    override val followsLatest: StateFlow<Boolean> = MutableStateFlow(true)
    override val pendingScrollEffect: StateFlow<HistoryScrollEffect?> = MutableStateFlow(null)
    override fun reportViewport(window: HistoryItemWindow, visibleItems: List<HistoryItemViewModel>) = Unit
    override fun setFollowsLatest(window: HistoryItemWindow, followsLatest: Boolean) = Unit
    override fun acknowledgeScrollEffect(effect: HistoryScrollEffect) = Unit
    override fun contains(generation: Long, storageIndex: Long): Boolean = generation == 1L && storageIndex == 1L
    override fun requestScrollToLatest() = Unit
    override fun requestScrollToStorageIndex(storageIndex: Long) = Unit
    override fun close() = Unit
}
