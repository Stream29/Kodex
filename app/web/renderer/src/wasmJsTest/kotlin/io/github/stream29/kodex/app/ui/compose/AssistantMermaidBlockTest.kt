package io.github.stream29.kodex.app.ui.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.webrenderersmoke.offscreenTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.intellij.markdown.ast.ASTNode
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.test.*

private fun AssistantMarkdownFrame.diagrams(): List<String> = buildList {
    fun visit(node: ASTNode) {
        mermaidFenceSource(source, node)?.let { add(it) }
        node.children.forEach(::visit)
    }
    visit(markdownState.node)
}

val assistantMermaidBlockTest by testSuite {
    test("only a complete nonempty Mermaid fence in the current AST qualifies") {
        val body = "flowchart LR\n  A --> B"
        assertEquals(listOf(body), parseAssistantMarkdown("```MeRmAiD title\n$body\n````").diagrams())
        assertEquals(listOf(body), parseAssistantMarkdown("> ~~~~mermaid\n> flowchart LR\n>   A --> B\n> ~~~~").diagrams())
        assertEquals(listOf(body), parseAssistantMarkdown("- ```mermaid\n  flowchart LR\n    A --> B\n  ```").diagrams())
        for (text in listOf(
            "````mermaid\n$body\n```", "~~~mermaid\n$body\n```", "```mermaid\n \n```",
            "```mermaid-extra\n$body\n```", "```kotlin mermaid\n$body\n```", "    ```mermaid\n    A\n    ```",
        )) assertTrue(parseAssistantMarkdown(text).diagrams().isEmpty(), text)
    }
    test("a streamed EOF fence starts immediately and is withdrawn when its closing line changes") {
        var text = "intro\n\n```mermaid\ngraph LR\nA-->B\n``"
        val frames = AssistantMarkdownFrames.start(text, 1)
        assertTrue(assertNotNull(frames.frameFor(text)).diagrams().isEmpty())
        text += "`"
        assertTrue(frames.append(text))
        assertEquals(listOf("graph LR\nA-->B"), assertNotNull(frames.frameFor(text)).diagrams())
        text += "invalid"
        assertTrue(frames.append(text))
        assertTrue(assertNotNull(frames.frameFor(text)).diagrams().isEmpty())
    }
    test("preview requests only intersecting or adjacent blocks relative to its clipped origin") {
        val clip = Rect(0f, 50f, 300f, 150f)
        assertEquals(MermaidVisibility.Outside, mermaidVisibility(-80f, -50f, clip))
        assertEquals(MermaidVisibility.Nearby, mermaidVisibility(-80f, 50f, clip))
        assertEquals(MermaidVisibility.Visible, mermaidVisibility(49f, 51f, clip))
        assertEquals(MermaidVisibility.Nearby, mermaidVisibility(150f, 260f, clip))
        assertEquals(MermaidVisibility.Outside, mermaidVisibility(250f, 260f, clip))
        assertEquals(MermaidVisibility.Outside, mermaidVisibility(1f, 2f, Rect.Zero))
    }
    test("subscriptions share pixels and keep all visible images under soft pressure") { offscreenTest {
        val ready = CompletableDeferred<Unit>()
        onWasmReady { ready.complete(Unit) }
        withTimeout(10_000) {
            ready.await()
            val renders = mutableListOf<MermaidKey>()
            val result = CompletableDeferred<Unit>()
            val cache = MermaidCache(this, budget = 400) { source, dark, dpr ->
                renders += MermaidKey(source, dark, dpr)
                result.await()
                MermaidPng(ImageBitmap(10, 10), 40f, 50f, false)
            }
            try {
                val key = MermaidKey("graph LR", false, 2f)
                val first = cache.subscribe(key, true)
                val second = cache.subscribe(key, true)
                assertSame(first.entry, second.entry)
                first.release()
                result.complete(Unit)
                while (second.entry.png == null) yield()
                assertEquals(1, renders.size)
                assertEquals(400L, cache.decodedBytes)
                val dark = cache.subscribe(key.copy(dark = true), true)
                while (dark.entry.png == null) yield()
                assertTrue(renders.last().dark)
                assertEquals(800L, cache.decodedBytes)
                second.setVisible(false)
                assertNull(second.entry.png)
                assertNotNull(dark.entry.png)
                assertEquals(Size(40f, 50f), cache.naturalSize(key))
                assertEquals(400L, cache.decodedBytes)
                second.release()
                dark.release()
            } finally { cache.close() }
            assertEquals(0L, cache.decodedBytes)
        }
    } }
    test("source rejections block retries, queued variants and recycled readers until the source changes") {
        withTimeout(5_000) {
            for (code in listOf("SYNTAX", "LIMIT", "POLICY")) {
                val renders = mutableListOf<String>()
                val result = CompletableDeferred<Unit>()
                val cache = MermaidCache(this) { source, _, _ ->
                    renders += source
                    result.await()
                    throw MermaidRenderException(code)
                }
                try {
                    val key = MermaidKey("rejected", false, 1f)
                    val first = cache.subscribe(key, true)
                    val queued = cache.subscribe(key.copy(dark = true), true)
                    result.complete(Unit)
                    while (first.entry.error == null) yield()
                    first.retry()
                    assertEquals(code, first.entry.error)
                    assertEquals(code, queued.entry.error)
                    first.release()
                    queued.release()
                    val recycled = cache.subscribe(key.copy(dpr = 2f), true)
                    assertEquals(code, recycled.entry.error)
                    recycled.release()
                    val changed = cache.subscribe(key.copy(source = "changed"), true)
                    while (changed.entry.error == null) yield()
                    assertEquals(listOf("rejected", "changed"), renders)
                    changed.release()
                } finally { cache.close() }
            }
        }
    }
    test("last unsubscribe and screen disposal cancel work without cancelling a remaining reader") {
        coroutineScope {
            var started = 0
            var cancelled = 0
            val cache = MermaidCache(this) { _, _, _ ->
                started++
                try { awaitCancellation() } finally { cancelled++ }
            }
            try {
                withTimeout(5_000) {
                    val key = MermaidKey("graph LR", false, 1f)
                    val first = cache.subscribe(key, false)
                    val second = cache.subscribe(key, true)
                    while (started < 1) yield()
                    first.release()
                    assertEquals(0, cancelled)
                    second.release()
                    while (cancelled < 1) yield()
                    val restarted = cache.subscribe(key, true)
                    while (started < 2) yield()
                    cache.close()
                    while (cancelled < 2) yield()
                    assertNull(restarted.entry.png)
                }
            } finally { cache.close() }
        }
    }
}
