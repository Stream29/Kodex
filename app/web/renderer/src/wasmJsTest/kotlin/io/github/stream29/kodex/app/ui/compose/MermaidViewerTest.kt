@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.ui.focus.FocusRequester
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.browser.document
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.w3c.dom.HTMLElement

private const val passiveVector = """<svg xmlns="http://www.w3.org/2000/svg" id="v1" viewBox="0 0 120 70" width="120" height="70">
    <style>svg{background-color:rgb(51, 51, 51)}#v1{--accent:rgb(18, 52, 86);font-family:Georgia, serif}#v1 .edge{stroke:var(--accent);marker-end:url("#arrow")}#v1 .rtl{direction:rtl}</style>
    <defs><marker id="arrow" markerWidth="10" markerHeight="10"><path d="M0,0L10,5L0,10z"/></marker></defs>
    <path class="edge" d="M10,10L100,10" marker-end="url(#arrow)"/>
    <foreignObject width="100" height="60"><div xmlns="http://www.w3.org/1999/xhtml" class="rtl" dir="rtl">
    <strong>Review</strong><br/><bdi>שלום</bdi><em>审阅</em></div></foreignObject></svg>"""

private const val secondVector = """<svg xmlns="http://www.w3.org/2000/svg" id="v2" viewBox="0 0 80 40" width="80" height="40">
    <rect x="0" y="0" width="80" height="40" fill="rgb(200, 220, 240)"/></svg>"""

@JsFun("""() => {
    for (const type of ['pagehide','pageshow']) dispatchEvent(new PageTransitionEvent(type, {persisted:true}));
}""")
private external fun restoreCachedPage()

val mermaidViewerTest by testSuite {
    test("preview return excludes replacement files, new activations and raw mode") {
        val location = EnvironmentFileLocation("local", "/project/notes.md")
        val origin = MermaidPreviewOrigin(location, 1L)
        val file = EnvironmentPreviewState.File(location)
        assertTrue(origin.isCurrent(file, 1L))
        assertFalse(origin.isCurrent(file.copy(location = location.copy(path = "/project/other.md")), 1L))
        assertFalse(origin.isCurrent(file, 2L))
        assertFalse(origin.isCurrent(file.copy(documentMode = DocumentPreviewMode.Raw), 1L))
        assertFalse(origin.isCurrent(null, 1L))
    }

    test("viewer mounts SVG in a replaced slotless shadow layer, preserves passive styles, and isolates host controls") {
        withContext(Dispatchers.Default) {
            val observed = MermaidViewerDocument.replace(
                "let surfaceLayer = null, surfaceShadow = null;",
                "let surfaceLayer = null, surfaceShadow = null, firstLayer = null;",
            ).replace(
                "send('displayed');",
                """
                if (window.mermaid || window.DOMPurify) throw Error('engine');
                if (stage.querySelector('svg')) throw Error('direct-svg');
                if (!surfaceLayer || !surfaceShadow || stage.children.length !== 1 || stage.firstElementChild !== surfaceLayer) throw Error('layer');
                if (surfaceShadow.querySelector('slot')) throw Error('slot');
                if (getComputedStyle(surfaceLayer).pointerEvents !== 'none') throw Error('pointer');
                if (getComputedStyle(document.body).cursor !== 'grab') throw Error('cursor');
                if (shown === 1) {
                    firstLayer = surfaceLayer;
                    const div = surfaceShadow.querySelector('foreignObject div');
                    const edge = surfaceShadow.querySelector('path.edge');
                    if (!div || div.getAttribute('dir') !== 'rtl' || getComputedStyle(div).direction !== 'rtl') throw Error('dir');
                    if (!surfaceShadow.querySelector('foreignObject bdi')) throw Error('bdi');
                    if (!edge || !edge.getAttribute('marker-end')?.includes('#arrow')) throw Error('marker');
                    const styleText = surfaceShadow.querySelector('style')?.textContent || '';
                    if (!styleText.includes('--accent') || !styleText.includes('Georgia')) throw Error('style');
                    const svgEl = surfaceShadow.querySelector('svg');
                    if (!svgEl || getComputedStyle(svgEl).backgroundColor !== 'rgb(51, 51, 51)') throw Error('surface-bg');
                    if (document.documentElement.style.backgroundColor !== 'rgb(255, 255, 255)') throw Error('host-bg');
                }
                if (shown === 2) {
                    if (surfaceLayer === firstLayer || firstLayer.isConnected) throw Error('not-replaced');
                    if (!surfaceShadow.querySelector('svg#v2')) throw Error('second');
                }
                send('displayed');
                """,
            )
            val results = mutableListOf<String?>()
            val port = createMermaidViewerPort(observed, "#ffffff", {}, { results.add(it) })
            val host = document.createElement("div") as HTMLElement
            host.style.cssText = "position:fixed;left:-1000px;width:400px;height:300px"
            document.body!!.appendChild(host)
            try {
                val frame = port.frame
                host.appendChild(frame)
                frame.style.visibility = "visible"
                port.setVisible(true)
                port.display(port.begin("#ffffff"), passiveVector)
                withTimeout(5_000) { while (results.isEmpty()) delay(10) }
                assertNull(results.single())
                assertEquals("allow-scripts", frame.getAttribute("sandbox"))
                assertEquals("no-referrer", frame.getAttribute("referrerpolicy"))
                assertFalse(frame.srcdoc.contains("Review"))
                assertTrue(frame.srcdoc.contains("img-src 'none'"))
                assertFalse(frame.srcdoc.contains("__NONCE__"))
                assertNull(frame.contentDocument)

                port.display(port.begin("#ffffff"), secondVector)
                withTimeout(5_000) { while (results.size < 2) delay(10) }
                assertNull(results.last())
            } finally {
                port.close()
                host.remove()
            }
        }
    }

    test("viewer independently rejects malformed XML, active nodes, host selectors, external URLs, missing refs and interactive CSS") {
        withContext(Dispatchers.Default) {
            val hostileSvgs = listOf(
                "<svg",
                """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 50 50"><script/></svg>""",
                """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 50 50"><foreignObject width="40" height="40"><div xmlns="http://www.w3.org/1999/xhtml"><meta http-equiv="refresh"/>ok</div></foreignObject></svg>""",
                """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 50 50"><a href="javascript:"><text>nav</text></a></svg>""",
                """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 50 50"><rect onload="" width="10" height="10"/></svg>""",
                """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 50 50"><style>:host{width:9999px}</style><rect width="10" height="10"/></svg>""",
                """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 50 50"><style>@import url(https://example.invalid/x.css);</style><rect width="10" height="10"/></svg>""",
                """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 50 50"><path style="fill:url(https://example.invalid/x)" d="M0,0L10,10"/></svg>""",
                """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 50 50"><path marker-end="url(#missing)" d="M0,0L10,10"/></svg>""",
                """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 50 50"><rect style="pointer-events:auto" width="10" height="10"/></svg>""",
                """<?xml-stylesheet type="text/css" href="https://example.invalid/x.css"?><svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 50 50"><rect width="10" height="10"/></svg>""",
            )
            for (bad in hostileSvgs) {
                val results = mutableListOf<String?>()
                val port = createMermaidViewerPort(MermaidViewerDocument, "#ffffff", {}, { results.add(it) })
                val frame = port.frame
                try {
                    port.setVisible(true)
                    port.display(port.begin("#ffffff"), bad)
                    document.body!!.appendChild(frame)
                    withTimeout(5_000) { while (results.isEmpty()) delay(10) }
                    assertEquals("INVALID_OUTPUT", results.single(), bad)
                } finally {
                    port.close()
                    frame.remove()
                }
            }
        }
    }

    test("opaque vector handoff skips stale renders, keeps zoom through hidden theme change, and only plain Escape requests close") {
        withContext(Dispatchers.Default) {
            val observed = MermaidViewerDocument.replace("send('displayed');", """
                if (window.mermaid || window.DOMPurify || !surfaceShadow.querySelector('foreignObject strong')) throw Error();
                if (shown === 3 && (scale !== 1 || visible)) throw Error();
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
                val skipped = viewer.begin(port, "#ffffff")
                val current = viewer.begin(port, "#ffffff")
                port.setVisible(true)
                port.display(current, passiveVector)
                port.display(skipped, "<svg")
                withTimeout(5_000) { while (results.isEmpty()) delay(10) }
                assertNull(results.single())
                assertTrue(viewer.actionsReady)
                restoreCachedPage()
                port.view("actual")
                port.setVisible(false)
                val next = viewer.begin(port, "#282828")
                assertTrue(viewer.displayed)
                assertFalse(viewer.actionsReady)
                port.display(next, passiveVector)
                withTimeout(5_000) { while (results.size < 2) delay(10) }
                assertNull(results.last())
                assertTrue(viewer.actionsReady)
                port.setVisible(true)
                frame.focus()
                port.view("fit")
                port.display(viewer.begin(port, "#ffffff"), passiveVector)
                withTimeout(5_000) { while (results.size < 3) delay(10) }
                assertNull(results.last())
                assertEquals(1, closes)
            } finally {
                port.close()
                host.remove()
            }
        }
    }
}
