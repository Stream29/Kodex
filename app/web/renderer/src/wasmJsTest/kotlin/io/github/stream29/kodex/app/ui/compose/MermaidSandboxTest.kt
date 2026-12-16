@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.webrenderersmoke.offscreenTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.browser.document
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.wasm.onWasmReady

private const val richFlow = """flowchart LR
  subgraph review[Review 审阅]
  A["`中英混排的长标签需要自然换行并保持箭头可见 Workflow **bold** and *italic*
第二行 Second line`"] -->|批准 Approve| B{Ready?}
  end
  B --> C[发布 Release]"""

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

val mermaidSandboxTest by testSuite {
    test("locked engine renders eleven diagram types with real transferable PNG and passive SVG") { offscreenTest {
        withMermaid { renderer ->
            for (source in diagrams) {
                val svg = renderer.renderSvg(source, false)
                assertTrue(svg.width > 0 && svg.height > 0 && svg.svg.contains("viewBox="), source.lineSequence().first())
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
    } }
    test("directives, frontmatter and excessive source fail before layout and do not contaminate later jobs") { offscreenTest {
        withMermaid { renderer ->
            for (config in listOf(
                """%%{init:{"themeCSS":".node{color:magenta}","htmlLabels":false}}%%""",
                "---\nconfig:\n  themeCSS: '.node{color:magenta}'\n  flowchart:\n    htmlLabels: false\n---",
            )) {
                assertEquals("POLICY", assertFailsWith<MermaidRenderException> {
                    renderer.renderSvg("$config\n$richFlow", false)
                }.code)
            }
            assertEquals("LIMIT", assertFailsWith<MermaidRenderException> {
                renderer.renderSvg("flowchart LR\n" + "A".repeat(50_001), false)
            }.code)
            assertFailsWith<MermaidRenderException> { renderer.renderSvg("not a diagram", false) }
            val recovered = renderer.renderSvg(richFlow, false).svg
            assertTrue(recovered.contains("foreignObject") && !recovered.contains("magenta"))
        }
    } }
    test("sanitizer preserves passive XHTML and local markers while stripping navigation and external styles") { offscreenTest {
        val fixture = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 100">
            <g onload=""><script/><a href="javascript:"><text>passive</text></a></g>
            <path style="fill:url(https://example.invalid/blocked);marker-end:url(#arrow)" d="M0,0L100,100"/>
            <foreignObject width="80" height="80"><div xmlns="http://www.w3.org/1999/xhtml">
            <meta http-equiv="refresh"/><strong>safe</strong><br/><em>label</em></div></foreignObject>
            </svg>"""
        val doc = MermaidRenderDocument.replace("return sanitize(result.svg, rich);", "return sanitize(`$fixture`, rich);")
        withMermaid(doc) { renderer ->
            val svg = renderer.renderSvg("flowchart LR\nA-->B", false).svg
            for (bad in listOf("<script", "onload=", "javascript:", "<meta", "example.invalid")) {
                assertFalse(svg.contains(bad), bad)
            }
            for (good in listOf("safe", "label", "http://www.w3.org/1999/xhtml", "#arrow")) {
                assertTrue(svg.contains(good), good)
            }
        }
    } }
    test("empty rich readback rerenders simple PNG without simplifying vector output") { offscreenTest {
        val doc = MermaidRenderDocument.replace(
            "ctx.drawImage(img, 0, 0, w, h);", "if (labelMode !== 'rich') ctx.drawImage(img, 0, 0, w, h);",
        )
        withMermaid(doc) { renderer ->
            assertTrue(renderer.renderPng(richFlow, true, 2f).simplified)
            assertTrue(renderer.renderSvg(richFlow, true).svg.contains("foreignObject"))
        }
    } }
    test("cancelled queued work is removed and a timeout retires the frame before the next diagram") { offscreenTest {
        val doc = MermaidRenderDocument.replace(
            "const result = await render(data);",
            "if (data.source === 'stall') await new Promise(() => {}); const result = await render(data);",
        )
        withMermaid(doc) { renderer ->
            coroutineScope {
                val stalled = async { assertFailsWith<MermaidRenderException> { renderer.renderSvg("stall", false) }.code }
                delay(1)
                val cancelled = async { renderer.renderSvg("stall", false) }
                delay(1)
                cancelled.cancelAndJoin()
                val next = async { renderer.renderSvg(richFlow, true) }
                assertEquals("TIMEOUT", stalled.await())
                assertTrue(next.await().width > 0)
                assertEquals(2, engineLoadCount())
            }
        }
    } }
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
private external fun installEngineLoader(): kotlin.js.JsAny?

@JsFun("(old) => { if (old == null) delete globalThis.kodexBrowserAuth; else globalThis.kodexBrowserAuth = old; }")
private external fun restoreEngineLoader(old: kotlin.js.JsAny?)

@JsFun("() => globalThis.kodexBrowserAuth.loads")
private external fun engineLoadCount(): Int

@JsFun("() => !globalThis.mermaid && !globalThis.DOMPurify")
private external fun parentHasNoEngine(): Boolean
