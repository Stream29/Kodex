@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.ui.focus.FocusRequester
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.app.application.contract.WorkspaceFileTarget
import io.github.stream29.kodex.app.application.contract.WorkspacePreviewState
import io.github.stream29.kodex.app.webrenderersmoke.offscreenTest
import kotlin.test.*
import kotlinx.browser.document
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.w3c.dom.HTMLElement

private const val vector = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 60" width="100" height="60">
    <foreignObject width="100" height="60"><div xmlns="http://www.w3.org/1999/xhtml">
    <strong>Review</strong><br/><em>审阅</em></div></foreignObject></svg>"""

@JsFun("""() => {
    for (const type of ['pagehide','pageshow']) dispatchEvent(new PageTransitionEvent(type, {persisted:true}));
}""")
private external fun restoreCachedPage()

val mermaidViewerTest by testSuite {
    test("preview return excludes replacement files, new activations and raw mode") {
        val target = WorkspaceFileTarget("local", null, "/project", "notes.md")
        val origin = MermaidPreviewOrigin(target, 1L)
        val file = WorkspacePreviewState.File(target)
        assertTrue(origin.isCurrent(file, 1L))
        assertFalse(origin.isCurrent(file.copy(target = target.copy(path = "other.md")), 1L))
        assertFalse(origin.isCurrent(file, 2L))
        assertFalse(origin.isCurrent(file.copy(documentMode = DocumentPreviewMode.Raw), 1L))
        assertFalse(origin.isCurrent(null, 1L))
    }
    test("opaque vector handoff skips stale renders and refuses malformed XML after a successful display") { offscreenTest {
        val results = mutableListOf<String?>()
        val port = createMermaidViewerPort(MermaidViewerDocument, "#ffffff", {}, { results.add(it) })
        val frame = port.frame
        try {
            val first = port.begin("#ffffff")
            val current = port.begin("#282828")
            port.setVisible(true)
            port.display(current, vector)
            port.display(first, "<svg")
            document.body!!.appendChild(frame)
            withTimeout(5_000) { while (results.isEmpty()) delay(10) }
            assertNull(results.single())
            assertEquals("allow-scripts", frame.getAttribute("sandbox"))
            assertEquals("no-referrer", frame.getAttribute("referrerpolicy"))
            assertFalse(frame.srcdoc.contains("Review"))
            assertFalse(frame.srcdoc.contains("innerHTML"))
            assertTrue(frame.srcdoc.contains("img-src 'none'"))
            assertFalse(frame.srcdoc.contains("__NONCE__"))
            assertNull(frame.contentDocument)
            port.display(port.begin("#ffffff"), "<svg")
            withTimeout(5_000) { while (results.size < 2) delay(10) }
            assertEquals("INVALID_OUTPUT", results.last())
        } finally {
            port.close()
            frame.remove()
        }
    } }
    test("cached viewer keeps zoom through a hidden theme change and only plain Escape requests close") { offscreenTest {
        // Inspect the production document from inside its opaque context; never relax its sandbox.
        val observed = MermaidViewerDocument.replace("send('displayed');", """
            if (window.mermaid || window.DOMPurify || !stage.querySelector('foreignObject strong') ||
                stage.querySelector('meta,script,a,[onload]')) throw Error();
            if (shown === 2 && (scale !== 1 || visible)) throw Error();
            send('displayed');
        """).replace("if (v.action === 'fit')", """
            if (v.action === 'fit') {
                for (const init of [{repeat:true},{shiftKey:true},{ctrlKey:true},{altKey:true},{metaKey:true},
                        {isComposing:true},{keyCode:229},{}]) {
                    dispatchEvent(new KeyboardEvent('keydown',{key:'Escape', ...init}));
                }
            }
            if (v.action === 'fit')
        """)
        val results = mutableListOf<String?>()
        var closes = 0
        val viewer = EnlargedMermaid("graph TD", FocusRequester(), null)
        val port = createMermaidViewerPort(observed, "#ffffff", { closes++ }, {
            viewer.rendered(it)
            results.add(it)
        })
        val host = document.createElement("div") as HTMLElement
        host.style.cssText = "position:fixed;left:-1000px;width:400px;height:300px"
        document.body!!.appendChild(host)
        try {
            val frame = port.frame
            host.appendChild(frame)
            frame.style.visibility = "visible"
            port.setVisible(true)
            port.display(viewer.begin(port, "#ffffff"), vector.replace("<strong>", """<meta/><strong onload="">"""))
            withTimeout(5_000) { while (results.isEmpty()) delay(10) }
            assertNull(results.single())
            assertTrue(viewer.actionsReady)
            restoreCachedPage()
            port.view("actual")
            port.setVisible(false)
            val next = viewer.begin(port, "#282828")
            assertTrue(viewer.displayed)
            assertFalse(viewer.actionsReady)
            port.display(next, vector)
            withTimeout(5_000) { while (results.size < 2) delay(10) }
            assertNull(results.last())
            assertTrue(viewer.actionsReady)
            port.setVisible(true)
            frame.focus()
            port.view("fit")
            // The following display receipt is a barrier on the same port for all preceding Escape events.
            port.display(viewer.begin(port, "#ffffff"), vector)
            withTimeout(5_000) { while (results.size < 3) delay(10) }
            assertNull(results.last())
            assertEquals(1, closes)
        } finally {
            port.close()
            host.remove()
        }
    } }
}
