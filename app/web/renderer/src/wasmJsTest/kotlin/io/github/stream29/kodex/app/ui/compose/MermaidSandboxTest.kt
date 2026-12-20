@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import de.infix.testBalloon.framework.core.testSuite
import kotlin.js.JsAny
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.browser.document
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.wasm.onWasmReady

private const val richFlow = """flowchart LR
  subgraph review[Review 审阅]
  A["`中英混排的长标签需要自然换行并保持箭头可见 Workflow **bold** and *italic*
第二行 Second line`"] -->|批准 Approve| B{Ready?}
  end
  B --> C[发布 Release]"""

private const val siblingBaseDiagram = """flowchart TD
  Parent --> LeftChild
  Parent --> RightChild"""

private const val siblingWideDiagram = """---
config:
  flowchart:
    nodeSpacing: 120
  maxEdges: 1000
---
flowchart TD
  Parent --> LeftChild
  Parent --> RightChild"""

private val diagrams = listOf(
    richFlow,
    "sequenceDiagram\nparticipant A as 用户 User\nparticipant B as 服务 Service\nA->>B: 提交一段中英文混合的较长消息 Request<br/>第二行\nB-->>A: 完成 Done",
    "classDiagram\nAnimal <|-- Cat\nCat : +meow()",
    "stateDiagram-v2\n[*] --> Ready\nReady --> [*]",
    "erDiagram\nCUSTOMER ||--o{ ORDER : places",
    "gantt\ndateFormat YYYY-MM-DD\nsection Work\nReview :a1, 2026-12-15, 1d",
    "pie title Work\n\"Read\" : 2\n\"Write\" : 3",
    "gitGraph\ncommit\nbranch feature\ncheckout feature\ncommit",
    "mindmap\nroot((Root))\n  Alpha\n  Beta",
    "timeline\ntitle Delivery\n2025 : Draft\n2026 : Release",
    "quadrantChart\ntitle Work\nx-axis Low --> High\ny-axis Small --> Large\nAlpha: [0.3, 0.7]",
)

private suspend fun withMermaid(
    template: String = MermaidRenderDocument,
    body: suspend (MermaidSandboxController) -> Unit,
) {
    withContext(Dispatchers.Default) {
        val ready = CompletableDeferred<Unit>()
        onWasmReady { ready.complete(Unit) }
        withTimeout(10_000) { ready.await() }
        val renderer = if (template == MermaidRenderDocument) MermaidSandbox else MermaidSandboxController(template)
        val old = installEngineLoader()
        try {
            body(renderer)
        } finally {
            renderer.close()
            restoreEngineLoader(old)
        }
        assertEquals(null, document.querySelector("iframe[data-kodex-mermaid]"))
    }
}

val mermaidSandboxTest by testSuite {
    test("locked engine renders eleven diagram types with real transferable PNG and passive SVG") {
        withMermaid { renderer ->
            for (source in diagrams) {
                val label = source.lineSequence().first()
                val svg = renderer.renderSvg(source, false)
                assertTrue(svg.width > 0 && svg.height > 0 && svg.svg.contains("viewBox="), label)
                assertFalse(svg.simplified, label)
                val png = renderer.renderPng(source, false, 1.333f)
                assertTrue(png.bitmap.width in 1..8192 && png.bitmap.height in 1..8192)
                assertTrue(png.bitmap.width * png.bitmap.height <= 4_194_304)
                if (source == richFlow) {
                    assertFalse(png.simplified)
                    assertTrue(svg.svg.contains("foreignObject") && svg.svg.contains("中英混排"))
                    assertTrue(svg.svg.contains("bold") && svg.svg.contains("italic") && svg.svg.contains("marker-end"))
                    assertTrue(svg.svg.contains("<br") && svg.svg.contains("Second"))
                    assertTrue(svg.svg != renderer.renderSvg(source, true).svg)
                }
            }
            assertEquals(1, engineLoadCount())
            assertTrue(parentHasNoEngine())
            val frame = document.querySelector("iframe[data-kodex-mermaid]")!!
            assertEquals("allow-scripts", frame.getAttribute("sandbox"))
            assertEquals("true", frame.getAttribute("aria-hidden"))
        }
    }

    test("title frontmatter, comment braces and valid directives render natively while real syntax errors report SYNTAX") {
        withMermaid { renderer ->
            val titled = "---\ntitle: Release Flow\n---\nflowchart TD\n  A --> B"
            val titledSvg = renderer.renderSvg(titled, false)
            assertTrue(titledSvg.width > 0 && titledSvg.svg.contains("Release Flow"))
            assertFalse(renderer.renderPng(titled, false, 1f).simplified)

            val commentBraces = "%% {阶段说明}\nflowchart TD\n  A --> B"
            assertTrue(renderer.renderSvg(commentBraces, false).width > 0)
            assertFalse(renderer.renderPng(commentBraces, false, 1f).simplified)

            val initDirective = """%%{init: {"theme": "forest"}}%%""" + "\nflowchart TD\n  A --> B"
            val forestSvg = renderer.renderSvg(initDirective, false)
            assertTrue(forestSvg.width > 0)
            assertFalse(renderer.renderPng(initDirective, false, 1f).simplified)

            for (broken in listOf(
                "   ",
                "not a diagram",
                "flowchart TD\n  A --> --> B",
                "---\nconfig: [\n---\nflowchart TD\n  A --> B",
            )) {
                assertEquals(
                    "SYNTAX",
                    assertFailsWith<MermaidRenderException>(broken) { renderer.renderSvg(broken, false) }.code,
                    broken,
                )
            }
        }
    }

    test("diagram nodeSpacing applies per diagram while host maxEdges and maxTextSize limits remain locked") {
        withMermaid { renderer ->
            val wide = renderer.renderSvg(siblingWideDiagram, false)
            val normal = renderer.renderSvg(siblingBaseDiagram, false)
            assertTrue(
                wide.width > normal.width + 40f,
                "Expected nodeSpacing=120 (${wide.width}) to widen diagram over default 50 (${normal.width})",
            )

            val overEdgeLimit = buildString {
                append("---\nconfig:\n  maxEdges: 1000\n---\nflowchart TD\n")
                repeat(505) { append("A-->B\n") }
            }
            assertTrue(overEdgeLimit.length < 10_000)
            val edgeError = assertFailsWith<MermaidRenderException> {
                renderer.renderSvg(overEdgeLimit, false)
            }
            assertEquals("RENDER", edgeError.code)

            val overTextLimit = "---\nconfig:\n  maxTextSize: 100000\n---\nflowchart LR\n" + "A".repeat(50_001)
            assertEquals(
                "INPUT_LIMIT",
                assertFailsWith<MermaidRenderException> { renderer.renderSvg(overTextLimit, false) }.code,
            )
        }
    }

    test("diagram B stays identical to a clean render after success, error, cancellation and simplified fallback") {
        var baselineWidth = 0f
        var baselineHeight = 0f
        var baselineHasRich = false
        withMermaid { clean ->
            val base = clean.renderSvg(siblingBaseDiagram, false)
            baselineWidth = base.width
            baselineHeight = base.height
            baselineHasRich = base.svg.contains("foreignObject")
            assertFalse(base.svg.contains("svg{background-color:"))
        }

        val styledA = """---
config:
  theme: dark
  fontFamily: "Georgia, serif"
  themeCSS: ".node rect { fill: rgb(18, 52, 86); }"
  htmlLabels: false
  flowchart:
    htmlLabels: false
    nodeSpacing: 120
---
flowchart TD
  Parent --> LeftChild
  Parent --> RightChild"""

        withMermaid { renderer ->
            val aSvg = renderer.renderSvg(styledA, false)
            assertTrue(aSvg.width > baselineWidth + 40f)
            assertFalse(aSvg.svg.contains("foreignObject"))

            val afterSuccess = renderer.renderSvg(siblingBaseDiagram, false)
            assertTrue(abs(afterSuccess.width - baselineWidth) <= 1f)
            assertTrue(abs(afterSuccess.height - baselineHeight) <= 1f)
            assertEquals(baselineHasRich, afterSuccess.svg.contains("foreignObject"))
            assertFalse(afterSuccess.svg.contains("Georgia"))
            assertFalse(afterSuccess.svg.contains("rgb(18, 52, 86)"))
            assertFalse(afterSuccess.svg.contains("svg{background-color:"))

            assertFailsWith<MermaidRenderException> { renderer.renderSvg("flowchart TD\n  A --> --> B", false) }
            val afterError = renderer.renderSvg(siblingBaseDiagram, false)
            assertTrue(abs(afterError.width - baselineWidth) <= 1f)
            assertTrue(abs(afterError.height - baselineHeight) <= 1f)
            assertEquals(baselineHasRich, afterError.svg.contains("foreignObject"))
        }

        val inFlightCancelDoc = MermaidRenderDocument.replace(
            "const result = await render(data, state);",
            "if (data.source.includes('nodeSpacing: 120')) await new Promise(r => setTimeout(r, 80)); const result = await render(data, state);",
        )
        withMermaid(inFlightCancelDoc) { renderer ->
            coroutineScope {
                val inFlight = async { renderer.renderSvg(styledA, false) }
                delay(15)
                val queued = async { renderer.renderSvg(siblingBaseDiagram, false) }
                inFlight.cancelAndJoin()
                val afterCancel = queued.await()
                assertTrue(abs(afterCancel.width - baselineWidth) <= 1f)
                assertTrue(abs(afterCancel.height - baselineHeight) <= 1f)
                assertEquals(baselineHasRich, afterCancel.svg.contains("foreignObject"))
                assertFalse(afterCancel.svg.contains("Georgia"))
                assertFalse(afterCancel.svg.contains("rgb(18, 52, 86)"))
                assertFalse(afterCancel.svg.contains("svg{background-color:"))
            }
        }

        val fallbackDoc = MermaidRenderDocument.replace(
            "ctx.drawImage(img, 0, 0, w, h);",
            "if (!simplified && image.hasRichLabels && requestSourceFallbackFlag(image)) {} else ctx.drawImage(img, 0, 0, w, h);",
        ).replace(
            "function attach(event) {",
            "function requestSourceFallbackFlag(image) { return image.svg.includes('中英混排'); }\n    function attach(event) {",
        )
        withMermaid(fallbackDoc) { renderer ->
            assertTrue(renderer.renderPng(richFlow, false, 1f).simplified)
            val afterFallbackSvg = renderer.renderSvg(siblingBaseDiagram, false)
            val afterFallbackPng = renderer.renderPng(siblingBaseDiagram, false, 1f)
            assertTrue(abs(afterFallbackSvg.width - baselineWidth) <= 1f)
            assertTrue(abs(afterFallbackSvg.height - baselineHeight) <= 1f)
            assertEquals(baselineHasRich, afterFallbackSvg.svg.contains("foreignObject"))
            assertFalse(afterFallbackPng.simplified)
        }
    }

    test("unconfirmed reset retires the generation, keeps the queue moving, and ignores stale receipts") {
        val dirtyResetDoc = MermaidRenderDocument.replace(
            "const resetConfirmed = state.resetOk && !tainted;",
            "const resetConfirmed = data.requestId !== 1 && state.resetOk && !tainted;",
        )
        withMermaid(dirtyResetDoc) { renderer ->
            val first = renderer.renderSvg(siblingBaseDiagram, false)
            assertTrue(first.width > 0)
            val second = renderer.renderSvg(siblingBaseDiagram, false)
            assertTrue(second.width > 0)
            assertEquals(2, engineLoadCount())
        }

        val stallDoc = MermaidRenderDocument.replace(
            "const result = await render(data, state);",
            """if (data.source === 'stall') {
                setTimeout(() => port.postMessage({type:'result', sandboxGen, requestId, output, resetConfirmed:true, width:999, height:999, svg:'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1 1"/>', simplified:false}), 3800);
                await new Promise(() => {});
            }
            const result = await render(data, state);""",
        )
        withMermaid(stallDoc) { renderer ->
            coroutineScope {
                val stalled = async { assertFailsWith<MermaidRenderException> { renderer.renderSvg("stall", false) }.code }
                delay(1)
                val cancelled = async { renderer.renderSvg("stall", false) }
                delay(1)
                cancelled.cancelAndJoin()
                val next = async { renderer.renderSvg(richFlow, true) }
                assertEquals("TIMEOUT", stalled.await())
                val recovered = next.await()
                assertTrue(recovered.width > 0 && recovered.svg.contains("中英混排"))
                assertEquals(2, engineLoadCount())
            }
        }
    }

    test("passive themeCSS, CSS variables, text direction and local markers survive while hostile content is stripped") {
        withMermaid { renderer ->
            val themed = """---
config:
  themeCSS: ".node rect { fill: rgb(18, 52, 86); } :root { --custom-stroke: rgb(11, 99, 77); } .node rect { stroke: var(--custom-stroke); } :host { pointer-events: auto; width: 9999px; } .bad { background-image: url(https://example.invalid/leak.png); }"
---
flowchart LR
  A --> B"""
            val svg = renderer.renderSvg(themed, false).svg
            assertTrue(svg.contains("rgb(18, 52, 86)"))
            assertTrue(svg.contains("--custom-stroke"))
            assertTrue(svg.contains("var(--custom-stroke)"))
            assertTrue(svg.contains("marker-end"))
            assertTrue(svg.contains("#"))
            for (forbidden in listOf(":host", "pointer-events", "example.invalid", "@import", "<script")) {
                assertFalse(svg.contains(forbidden), forbidden)
            }
            // End-to-end verification: the exact renderer output is accepted by the independent passive viewer.
            val viewerResults = mutableListOf<String?>()
            val viewerPort = createMermaidViewerPort(MermaidViewerDocument, "#ffffff", {}, { viewerResults.add(it) })
            val viewerFrame = viewerPort.frame
            try {
                viewerPort.setVisible(true)
                viewerPort.display(viewerPort.begin("#ffffff"), svg)
                document.body!!.appendChild(viewerFrame)
                withTimeout(5_000) { while (viewerResults.isEmpty()) delay(10) }
                assertNull(viewerResults.single())
            } finally {
                viewerPort.close()
                viewerFrame.remove()
            }
            val next = renderer.renderSvg("flowchart LR\n  X --> Y", false).svg
            assertFalse(next.contains("rgb(18, 52, 86)"))
            assertFalse(next.contains("--custom-stroke"))
        }

        val fixture = """<svg xmlns="http://www.w3.org/2000/svg" id="diag1" viewBox="0 0 120 100">
            <defs><marker id="arrow" markerWidth="10" markerHeight="10"><path d="M0,0L10,5L0,10z"/></marker></defs>
            <style>
                :host { pointer-events: auto; width: 9999px; }
                @import url(https://example.invalid/a.css);
                #diag1 :root { --accent: rgb(10, 20, 30); }
                #diag1 .node { fill: var(--accent); direction: rtl; background-image: url(https://example.invalid/bg.png); }
            </style>
            <g onload=""><script/><a href="javascript:"><text direction="rtl">passive</text></a></g>
            <path style="fill:url(https://example.invalid/blocked);marker-start:url(#missing);marker-end:url(#arrow)" d="M0,0L100,100"/>
            <foreignObject width="80" height="80"><div xmlns="http://www.w3.org/1999/xhtml" dir="rtl">
            <meta http-equiv="refresh"/><strong>safe</strong><br/><bdi>rtl</bdi><em>label</em></div></foreignObject>
            </svg>"""
        val doc = MermaidRenderDocument.replace(
            "return sanitize(result.svg, simplify, surfaceBg);",
            "return sanitize(`$fixture`, simplify, surfaceBg);",
        )
        withMermaid(doc) { renderer ->
            val svg = renderer.renderSvg("flowchart LR\nA-->B", false).svg
            for (bad in listOf("<script", "onload=", "javascript:", "<meta", "example.invalid", ":host", "@import", "#missing", "pointer-events")) {
                assertFalse(svg.contains(bad), bad)
            }
            for (good in listOf("safe", "label", "<bdi>", "dir=\"rtl\"", "direction:rtl", "--accent", "var(--accent)", "#arrow")) {
                assertTrue(svg.contains(good), good)
            }
        }
    }

    test("opposite themes paint readable surface background, fonts are not forcibly overridden, and plain-text vs fallback semantics hold") {
        withMermaid { renderer ->
            val darkOnLight = renderer.renderSvg("%%{init: {\"theme\": \"dark\"}}%%\n$siblingBaseDiagram", false)
            assertTrue(darkOnLight.svg.contains("svg{background-color:rgb(51, 51, 51)}"), "darkOnLight svg prefix: ${darkOnLight.svg.take(300)}")
            assertTrue(renderer.renderPng("%%{init: {\"theme\": \"dark\"}}%%\n$siblingBaseDiagram", false, 1f).bitmap.width > 0, "darkOnLight png")

            val defaultOnLight = renderer.renderSvg(siblingBaseDiagram, false)
            assertFalse(defaultOnLight.svg.contains("svg{background-color:"), "defaultOnLight has bg")

            val lightOnDark = renderer.renderSvg("%%{init: {\"theme\": \"default\"}}%%\n$siblingBaseDiagram", true)
            assertTrue(lightOnDark.svg.contains("svg{background-color:white}"), "lightOnDark svg prefix: ${lightOnDark.svg.take(300)}")

            val defaultOnDark = renderer.renderSvg(siblingBaseDiagram, true)
            assertFalse(defaultOnDark.svg.contains("svg{background-color:"), "defaultOnDark has bg")

            val customFont = "---\nconfig:\n  fontFamily: \"Georgia, serif\"\n---\nflowchart LR\n  A --> B"
            val fontSvg = renderer.renderSvg(customFont, false).svg
            assertTrue(fontSvg.contains("Georgia, serif"), "fontSvg missing Georgia: ${fontSvg.take(400)}")
            assertTrue(fontSvg.contains("--mermaid-font-family"), "fontSvg missing --mermaid-font-family: ${fontSvg.take(400)}")
            assertFalse(fontSvg.contains("font-family:system-ui, sans-serif !important"), "fontSvg forced system-ui")

            val authorPlain = "---\nconfig:\n  htmlLabels: false\n  flowchart:\n    htmlLabels: false\n---\nflowchart LR\n  A[Hello] --> B[World]"
            val plainSvg = renderer.renderSvg(authorPlain, false)
            assertFalse(plainSvg.svg.contains("foreignObject"), "plainSvg has foreignObject")
            assertFalse(plainSvg.simplified, "plainSvg simplified")
            val plainPng = renderer.renderPng(authorPlain, false, 1f)
            assertFalse(plainPng.simplified, "plainPng simplified")
        }

        // Opaque uniform background alone must NOT pass raster visibility checks; rich labels fall back once.
        val uniformBgDoc = MermaidRenderDocument.replace(
            "ctx.drawImage(img, 0, 0, w, h);",
            "if (!simplified && hasRichLabels) { ctx.fillStyle = '#333333'; ctx.fillRect(0, 0, w, h); } else { ctx.drawImage(img, 0, 0, w, h); }",
        )
        withMermaid(uniformBgDoc) { renderer ->
            val darkRich = "%%{init: {\"theme\": \"dark\", \"flowchart\": {\"htmlLabels\": true}}}%%\n$richFlow"
            val png = renderer.renderPng(darkRich, false, 1f)
            assertTrue(png.simplified, "uniformBgDoc expected simplified=true")
            val svg = renderer.renderSvg(darkRich, false)
            assertTrue(svg.svg.contains("foreignObject"), "uniformBgDoc svg missing foreignObject")
            assertFalse(svg.simplified, "uniformBgDoc svg simplified")
        }

        // Failed transparent foreignObject text probe triggers one simplified pass even if diagram requests htmlLabels: true.
        val failedProbeDoc = MermaidRenderDocument.replace(
            "async function probeForeignObjectText() {",
            "async function probeForeignObjectText() { return false;",
        )
        withMermaid(failedProbeDoc) { renderer ->
            val explicitRich = "---\nconfig:\n  htmlLabels: true\n  flowchart:\n    htmlLabels: true\n---\n$richFlow"
            val png = renderer.renderPng(explicitRich, false, 1f)
            assertTrue(png.simplified, "failedProbeDoc expected simplified=true")
            assertTrue(renderer.renderSvg(explicitRich, false).svg.contains("foreignObject"), "failedProbeDoc svg missing foreignObject")
        }

        // Author htmlLabels: false diagram without foreignObject must NOT enter simplified fallback on raster failure.
        val plainFailDoc = MermaidRenderDocument.replace(
            "if (simplify) {",
            "if (simplify) throw 'RASTER_LIMIT'; if (simplify) {",
        ).replace(
            "ctx.drawImage(img, 0, 0, w, h);",
            "throw 'RASTER';",
        )
        withMermaid(plainFailDoc) { renderer ->
            val authorPlain = "---\nconfig:\n  htmlLabels: false\n  flowchart:\n    htmlLabels: false\n---\nflowchart LR\n  A --> B"
            assertEquals(
                "RASTER",
                assertFailsWith<MermaidRenderException> { renderer.renderPng(authorPlain, false, 1f) }.code,
            )
        }

        // RASTER_LIMIT must not trigger simplified fallback, and failed fallback must never masquerade as SYNTAX.
        val rasterLimitDoc = MermaidRenderDocument.replace(
            "if (!Number.isFinite(scale) || scale <= 0 || w > 8192 || h > 8192 || w * h > 4194304) throw 'RASTER_LIMIT';",
            "throw 'RASTER_LIMIT';",
        )
        withMermaid(rasterLimitDoc) { renderer ->
            assertEquals(
                "RASTER_LIMIT",
                assertFailsWith<MermaidRenderException> { renderer.renderPng(richFlow, false, 1f) }.code,
            )
            assertTrue(renderer.renderSvg(richFlow, false).width > 0)
        }

        val fallbackFailDoc = MermaidRenderDocument.replace(
            "if (hasRichLabels && !(await probeForeignObjectText())) throw 'RASTER_COMPAT';",
            "if (hasRichLabels) throw 'RASTER_COMPAT';",
        ).replace(
            "const fallback = await layout(request, true, state);",
            "throw { hash: { line: 1 } };",
        )
        withMermaid(fallbackFailDoc) { renderer ->
            assertEquals(
                "RASTER",
                assertFailsWith<MermaidRenderException> { renderer.renderPng(richFlow, false, 1f) }.code,
            )
        }
    }
}

@JsFun("""() => {
    const previous = globalThis.kodexBrowserAuth ?? null;
    let verified;
    globalThis.kodexBrowserAuth = {
        loads: 0,
        async loadMermaidEngine() {
            ++this.loads;
            if (!verified) {
                const response = await fetch('/kodex-mermaid.js');
                const bytes = await response.arrayBuffer();
                const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes));
                const digest = Array.from(hash, b => b.toString(16).padStart(2,'0')).join('');
                if (bytes.byteLength !== 2780292 || digest !== '2414f23911f25527109f3a0282b9c2fa0704a909d99048fcd5e830ea19f4c430')
                    throw new Error('Unexpected Mermaid test resource');
                verified = bytes;
            }
            return verified.slice(0);
        }
    };
    return previous;
}""")
private external fun installEngineLoader(): JsAny?

@JsFun("(old) => { if (old == null) delete globalThis.kodexBrowserAuth; else globalThis.kodexBrowserAuth = old; }")
private external fun restoreEngineLoader(old: JsAny?)

@JsFun("() => globalThis.kodexBrowserAuth.loads")
private external fun engineLoadCount(): Int

@JsFun("() => !globalThis.mermaid && !globalThis.DOMPurify")
private external fun parentHasNoEngine(): Boolean
