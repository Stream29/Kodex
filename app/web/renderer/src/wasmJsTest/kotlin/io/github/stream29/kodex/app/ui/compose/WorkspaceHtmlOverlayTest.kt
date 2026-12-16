@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.webrenderersmoke.offscreenTest
import kotlin.math.abs
import kotlin.test.*
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skiko.wasm.onWasmReady
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLIFrameElement
import org.w3c.dom.events.Event

val workspaceHtmlOverlayTest by testSuite {
    test("HTML frame stays sandboxed and preserves its document while enlarged, obscured and restored") { offscreenTest {
        val ready = CompletableDeferred<Unit>()
        onWasmReady { ready.complete(Unit) }
        withTimeout(10_000) { ready.await() }

        val host = (document.createElement("div") as HTMLElement).apply {
            style.cssText = "position:fixed;left:0;top:0;width:640px;height:360px;opacity:0;pointer-events:none"
        }
        document.body!!.appendChild(host)
        var mounted by mutableStateOf(true)
        var enlarged by mutableStateOf(false)
        var visible by mutableStateOf(true)
        val disposed = CompletableDeferred<Unit>()
        val messages = mutableListOf<String>()
        val messageListener: (Event) -> Unit = { event ->
            val message = workspaceFrameTestMessage(event)
            if (message.startsWith("workspace-overlay-test:")) messages.add(message)
        }
        window.addEventListener("message", messageListener)
        val demo = """
            <!doctype html><meta charset="utf-8">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'">
            <script>
              let counter = 0;
              function report() {
                parent.postMessage('workspace-overlay-test:' + window.origin + ':' + (++counter), '*');
              }
              addEventListener('message', (event) => { if (event.data === 'report') report(); });
              report();
            </script>
        """.trimIndent()
        try {
            ComposeViewport(host) {
                if (mounted) {
                    DisposableEffect(Unit) { onDispose { disposed.complete(Unit) } }
                    val placement = remember { WorkspaceHtmlPlacement() }
                    Box(Modifier.fillMaxSize()) {
                        if (enlarged) {
                            WorkspaceHtmlPlaceholder(placement, Modifier.fillMaxSize())
                        } else {
                            WorkspaceHtmlPlaceholder(placement, Modifier.align(Alignment.TopEnd).size(250.dp, 220.dp))
                        }
                        WorkspaceHtmlOverlay(demo, "HTML preview", placement, visible)
                    }
                }
            }

            suspend fun await(description: String, predicate: () -> Boolean) {
                val reached = withTimeoutOrNull(10_000) {
                    while (!predicate()) delay(20)
                    true
                }
                val frame = findWorkspaceFrame(host)
                assertEquals(true, reached, "$description; width=${frame?.getBoundingClientRect()?.width}, " +
                    "visibility=${frame?.style?.visibility}, messages=$messages")
            }
            suspend fun waitForWidth(width: Int) = await("visible frame at ${width}px") {
                val frame = findWorkspaceFrame(host)
                frame != null && abs(frame.getBoundingClientRect().width - width) < 1.0 &&
                    frame.style.visibility == "visible"
            }

            waitForWidth(250)
            val frame = assertNotNull(findWorkspaceFrame(host))
            val wrapper = frame.parentElement as HTMLElement
            val pointerEvents = wrapper.style.getPropertyValue("pointer-events")
            val initialSource = assertNotNull(frame.getAttribute("src"))
            assertTrue(initialSource.startsWith("data:text/html;charset=utf-8;base64,"))
            assertEquals("allow-scripts", frame.getAttribute("sandbox"))
            assertEquals("no-referrer", frame.getAttribute("referrerpolicy"))
            await("initial script message") { messages.isNotEmpty() }
            assertEquals(listOf("workspace-overlay-test:null:1"), messages)

            enlarged = true
            waitForWidth(640)
            assertSame(frame, findWorkspaceFrame(host))
            assertEquals(initialSource, frame.getAttribute("src"))
            requestWorkspaceFrameTestMessage(frame)
            await("script message after expansion") { messages.size >= 2 }
            assertEquals("workspace-overlay-test:null:2", messages.last())

            frame.focus()
            visible = false
            await("hidden frame") { frame.style.visibility == "hidden" }
            assertEquals(-1, frame.tabIndex)
            for (node in listOf(frame, wrapper)) {
                assertEquals("none", node.style.getPropertyValue("pointer-events"))
                assertEquals("true", node.getAttribute("aria-hidden"))
            }
            assertFalse(workspaceFrameFocused(frame))
            enlarged = false
            visible = true
            waitForWidth(250)
            assertSame(frame, findWorkspaceFrame(host))
            assertEquals(0, frame.tabIndex)
            assertNull(frame.getAttribute("aria-hidden"))
            assertNull(wrapper.getAttribute("aria-hidden"))
            assertEquals(pointerEvents, wrapper.style.getPropertyValue("pointer-events"))
            requestWorkspaceFrameTestMessage(frame)
            await("script message after restore") { messages.size >= 3 }
            assertEquals("workspace-overlay-test:null:3", messages.last())

            mounted = false
            withTimeout(5_000) {
                disposed.await()
                while (frame.isConnected) delay(20)
            }
            assertNull(findWorkspaceFrame(host))
        } finally {
            window.removeEventListener("message", messageListener)
            mounted = false
            try { withTimeoutOrNull(5_000) { disposed.await() } } finally { host.remove() }
        }
    } }
}

private fun findWorkspaceFrame(host: HTMLElement): HTMLIFrameElement? = js("""(() => {
    function find(root) {
        for (const element of root.querySelectorAll('*')) {
            if (element.matches('iframe[data-kodex-workspace-html]')) return element;
            if (element.shadowRoot) {
                const frame = find(element.shadowRoot);
                if (frame) return frame;
            }
        }
        return null;
    }
    return find(host);
})()""")

private fun workspaceFrameTestMessage(event: Event): String =
    js("typeof event.data === 'string' && event.origin === 'null' ? event.data : ''")

private fun requestWorkspaceFrameTestMessage(frame: HTMLIFrameElement): Unit =
    js("frame.contentWindow.postMessage('report', '*')")

private fun workspaceFrameFocused(frame: HTMLIFrameElement): Boolean =
    js("frame.getRootNode().activeElement === frame")
