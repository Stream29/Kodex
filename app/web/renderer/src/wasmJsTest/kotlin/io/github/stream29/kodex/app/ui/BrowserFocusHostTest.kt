@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class)

package io.github.stream29.kodex.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.window.ComposeViewport
import androidx.compose.ui.window.LocalActiveClipEventsTarget
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.ui.compose.*
import kotlinx.browser.document
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skiko.wasm.onWasmReady
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.KeyboardEvent
import kotlin.js.js
import kotlin.test.*

val browserFocusHostTest by testSuite {
    test("viewport capture respects external owners and reconnects the canvas after private input and frame removal") {
        withContext(Dispatchers.Default) {
            val ready = CompletableDeferred<Unit>()
            onWasmReady { ready.complete(Unit) }
            withTimeout(10_000) { ready.await() }
            val container = document.createElement("div") as HTMLElement
            container.style.cssText = "position:fixed;left:0;top:0;width:440px;height:460px"
            val veil = document.createElement("div") as HTMLElement
            veil.id = "kodex-bfcache-veil"
            veil.hidden = true
            val banner = document.createElement("button") as HTMLElement
            banner.id = "kodex-update-banner"
            val body = checkNotNull(document.body)
            body.appendChild(container)
            body.appendChild(veil)
            body.appendChild(banner)
            val anchor = FocusRequester()
            val placement = WorkspaceHtmlPlacement().apply {
                attach(WorkspaceHtmlAnchor().apply { bounds = IntRect(0, 230, 320, 400) })
            }
            var mounted by mutableStateOf(true)
            var frameVisible by mutableStateOf(true)
            var safe = false
            var host: BrowserFocusHost? = null
            lateinit var manager: FocusManager
            lateinit var clip: () -> HTMLElement?
            lateinit var scope: SceneFocusScope
            suspend fun waitFor(stage: String, condition: () -> Boolean) {
                withTimeoutOrNull(10_000) {
                    while (!condition()) delay(16)
                    true
                } ?: fail(
                    "Timed out waiting for $stage: active=${deepActiveElement()?.tagName}, " +
                        "documentFocused=${document.hasFocus()}, safe=$safe, " +
                        "projection=${host?.hostAllowsProjection}, recovery=${host?.allowsRecovery}",
                )
            }
            try {
                // Enter Karma's test document, then leave focus on the page for host admission.
                banner.focus()
                banner.blur()
                ComposeViewport(container) {
                    if (mounted) WithBrowserFocusHost(container) {
                        WithBrowserComponentRenderers {
                            val current = checkNotNull(LocalBrowserFocusHost.current)
                            manager = LocalFocusManager.current
                            scope = checkNotNull(LocalSceneFocusScope.current)
                            clip = LocalActiveClipEventsTarget.current
                            DisposableEffect(current) {
                                host = current
                                onDispose { host = null }
                            }
                            MaterialTheme {
                                Column {
                                    BrowserPasswordField("Password", "", autoFocus = false, readOnly = false) {}
                                    CompactTextButton({}, Modifier.focusRequester(anchor)
                                        .sceneFocusAnchor().onFocusChanged { safe = it.isFocused }) { Text("Safe") }
                                }
                                WorkspaceHtmlOverlay("<p>Frame</p>", "Example", placement, frameVisible)
                            }
                        }
                    }
                }
                waitFor("initial safe anchor") { host != null && safe }
                val browser = checkNotNull(host)
                val canvas = assertNotNull(deepActiveElement())
                assertEquals("CANVAS", canvas.tagName)
                for (key in listOf("Tab", "ArrowDown")) {
                    manager.clearFocus()
                    assertFalse(scope.hasFocus)
                    val navigation = hostNavigationKey(key)
                    canvas.dispatchEvent(navigation)
                    assertTrue(navigation.defaultPrevented)
                    assertTrue(safe)
                    assertTrue(deepActiveElement() === canvas)
                }
                manager.clearFocus()
                canvas.blur()
                val escaped = hostNavigationKey("Tab")
                body.dispatchEvent(escaped)
                assertTrue(escaped.defaultPrevented && safe)
                assertTrue(deepActiveElement() === canvas)
                banner.focus()
                assertFalse(browser.hostAllowsProjection)
                val external = hostNavigationKey("Tab")
                banner.dispatchEvent(external)
                assertFalse(external.defaultPrevented)
                assertTrue(deepActiveElement() === banner)
                canvas.focus()
                veil.hidden = false
                waitFor("veil to block projection") { !browser.hostAllowsProjection }
                canvas.blur()
                val blocked = hostNavigationKey("ArrowDown")
                body.dispatchEvent(blocked)
                assertFalse(blocked.defaultPrevented)
                veil.hidden = true
                signalAdmission()
                waitFor("canvas readmission") { browser.allowsRecovery && deepActiveElement() === canvas }

                assertTrue(manager.moveFocus(androidx.compose.ui.focus.FocusDirection.Previous))
                waitFor("private input focus") { clip()?.let { it.isConnected && it === deepActiveElement() } == true }
                val backing = assertNotNull(clip())
                assertTrue(browser.hostAllowsProjection)
                assertFalse(browser.allowsRecovery)
                assertTrue(anchor.requestFocus())
                waitFor("private input removal") { !backing.isConnected && safe && deepActiveElement() === canvas }
                assertTrue(browser.allowsRecovery)

                waitFor("visible workspace frame") { hostFrame(container)?.style?.visibility == "visible" }
                val frame = assertNotNull(hostFrame(container))
                frame.focus()
                waitFor("workspace frame focus") { deepActiveElement() === frame && !browser.hostAllowsProjection }
                frameVisible = false
                waitFor("hidden frame to return focus") { frame.style.visibility == "hidden" && deepActiveElement() === canvas }
                assertTrue(frame === hostFrame(container))
            } finally {
                mounted = false
                try { waitFor("host disposal") { host == null } } finally {
                    banner.remove()
                    veil.remove()
                    container.remove()
                }
            }
        }
    }
}

private fun hostNavigationKey(key: String): KeyboardEvent = js("""new KeyboardEvent("keydown", {
    key: key, code: key, bubbles: true, cancelable: true, composed: true
})""")

private fun signalAdmission(): Unit = js("window.dispatchEvent(new Event('kodex-app-admitted'))")

private fun hostFrame(container: HTMLElement): HTMLElement? = js("""{
    function find(root) {
        const frame = root.querySelector('iframe[data-kodex-workspace-html]');
        if (frame) return frame;
        for (const node of root.querySelectorAll('*')) {
            if (!node.shadowRoot) continue;
            const nested = find(node.shadowRoot);
            if (nested) return nested;
        }
        return null;
    }
    return find(container.shadowRoot || container);
}""")
