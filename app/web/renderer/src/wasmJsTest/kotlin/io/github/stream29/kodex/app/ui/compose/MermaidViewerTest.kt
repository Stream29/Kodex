@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.ui.focus.FocusRequester
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.app.application.contract.EnvironmentFileKind
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLoadState
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentFilePayload
import io.github.stream29.kodex.app.application.contract.EnvironmentPreviewState
import io.github.stream29.kodex.cli.settings.ToolWindowId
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
    test("preview origin predicates separate survival across activation drift from exact trigger restoration") {
        val location = EnvironmentFileLocation("local", "/project/notes.md")
        val vmKey = GraphicalRootOwnerKey(Any())
        val origin = EnlargedPreviewOrigin.Preview(vmKey, location, 1L, PreviewMediaKind.MarkdownRender)
        val mdLoad = EnvironmentFileLoadState.Loaded(
            EnvironmentFilePayload(location.path, "text/markdown", EnvironmentFileKind.Markdown, 8L, textContent = "# hi"),
        )
        val file = EnvironmentPreviewState.File(location, documentMode = DocumentPreviewMode.Render, loadState = mdLoad)
        val base = EnlargedPreviewHostSnapshot(
            popupClosed = true,
            menuClosed = true,
            pendingPreviewReplacement = false,
            sceneIsTop = true,
            selectedTabOwner = null,
            previewVmOwner = vmKey,
            activeRightTool = ToolWindowId.Preview,
            rightShown = true,
            previewFile = file,
            previewActivation = 1L,
        )
        val controller = EnlargedPreviewController()
        assertTrue(controller.canRemainOpen(origin, base))
        assertTrue(controller.canRestoreExactTrigger(origin, base))
        assertFalse(controller.canRemainOpen(origin, base.copy(previewFile = file.copy(location = location.copy(path = "/project/other.md")))))
        assertTrue(controller.canRemainOpen(origin, base.copy(previewActivation = 2L)))
        assertFalse(controller.canRestoreExactTrigger(origin, base.copy(previewActivation = 2L)))
        assertFalse(controller.canRemainOpen(origin, base.copy(previewFile = file.copy(documentMode = DocumentPreviewMode.Raw))))
        assertFalse(controller.canRemainOpen(origin, base.copy(previewFile = null)))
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
            val viewer = EnlargedMermaid("graph TD", FocusRequester(), EnlargedPreviewOrigin.Conversation(GraphicalRootOwnerKey(Any())))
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

    test("iframe viewer matches shared viewport math, rejects non-finite transforms, and clears all pointers on pointercancel") {
        withContext(Dispatchers.Default) {
            val vector800x600 = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 800 600" width="800" height="600"><rect width="800" height="600" fill="rgb(10, 20, 30)"/></svg>"""
            val observed = MermaidViewerDocument.replace(
                "send('displayed');",
                """
                if (Math.abs(scale - 0.5) > 1e-6 || Math.abs(x - 0) > 1e-6 || Math.abs(y - 50) > 1e-6) {
                    throw Error('fit:' + scale + ',' + x + ',' + y);
                }
                // Verify non-finite and non-positive transform arguments are ignored cleanly
                transform(NaN, 200, 200);
                transform(Infinity, 200, 200);
                transform(0, 200, 200);
                transform(-2, 200, 200);
                transform(1, NaN, 200);
                if (!fit || Math.abs(scale - 0.5) > 1e-6) throw Error('invalid-accepted');

                // Verify 100% centered transform matches MediaViewportController: (-200, -100)
                transform(1, innerWidth / 2, innerHeight / 2);
                if (Math.abs(scale - 1) > 1e-6 || Math.abs(x - (-200)) > 1e-6 || Math.abs(y - (-100)) > 1e-6) {
                    throw Error('actual:' + scale + ',' + x + ',' + y);
                }

                // Verify pointerup removes only the lifted pointer while pointercancel clears ALL active pointers
                pointers.set(1, { clientX: 100, clientY: 100 });
                pointers.set(2, { clientX: 200, clientY: 100 });
                dispatchEvent(new PointerEvent('pointerup', { pointerId: 1 }));
                if (pointers.size !== 1 || !pointers.has(2)) throw Error('pointerup:' + pointers.size);

                pointers.set(3, { clientX: 300, clientY: 100 });
                if (pointers.size !== 2) throw Error('setup2');
                dispatchEvent(new PointerEvent('pointercancel', { pointerId: 2 }));
                if (pointers.size !== 0) throw Error('pointercancel:' + pointers.size);
                send('displayed');
                """,
            )
            val results = mutableListOf<String?>()
            val port = createMermaidViewerPort(observed, "#ffffff", {}, { results.add(it) })
            val host = document.createElement("div") as HTMLElement
            host.style.cssText = "position:fixed;left:-1000px;width:400px;height:400px"
            document.body!!.appendChild(host)
            try {
                val frame = port.frame
                host.appendChild(frame)
                frame.style.visibility = "visible"
                withTimeout(5_000) {
                    while (frame.clientWidth != 400 || frame.clientHeight != 400) delay(10)
                }
                port.setVisible(true)
                port.display(port.begin("#ffffff"), vector800x600)
                withTimeout(5_000) { while (results.isEmpty()) delay(10) }
                assertNull(results.single())
            } finally {
                port.close()
                host.remove()
            }
        }
    }
}
