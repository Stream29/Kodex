@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import kotlin.coroutines.resume
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.intellij.markdown.ast.ASTNode
import org.jetbrains.skiko.wasm.onWasmReady

private fun AssistantMarkdownFrame.diagrams(): List<String> = buildList {
    fun visit(node: ASTNode) {
        mermaidFenceSource(source, node)?.let { add(it) }
        node.children.forEach(::visit)
    }
    visit(markdownState.node)
}

private suspend fun withWasmScene(
    content: @Composable () -> Unit,
    check: (List<SemanticsNode>) -> Unit,
) {
    withContext(Dispatchers.Default) {
        suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
        val scene = ImageComposeScene(width = 720, height = 640, density = Density(1f)) {
            MaterialTheme { content() }
        }
        try {
            repeat(6) {
                scene.render(it * 16_000_000L).close()
                yield()
            }
            check(scene.semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) })
        } finally {
            scene.close()
        }
    }
}

private fun List<SemanticsNode>.allTexts(): List<String> = flatMap { node ->
    node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
}

private fun List<SemanticsNode>.allDescriptions(): List<String> = flatMap { node ->
    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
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

    test("error classification separates source rejections, PNG raster limits, and retryable transient failures") {
        assertTrue(isMermaidSourceError("SYNTAX"))
        assertTrue(isMermaidSourceError("INPUT_LIMIT"))
        for (nonSource in listOf("RASTER_LIMIT", "RASTER", "TIMEOUT", "RENDER", "INVALID_OUTPUT", "BOOT", null)) {
            assertFalse(isMermaidSourceError(nonSource), "$nonSource")
        }

        for (nonRetryable in listOf("SYNTAX", "INPUT_LIMIT", "RASTER_LIMIT", null)) {
            assertFalse(isMermaidRetryableError(nonRetryable), "$nonRetryable")
        }
        for (retryable in listOf("RASTER", "TIMEOUT", "RENDER", "INVALID_OUTPUT", "BOOT", "ASSET_UNAVAILABLE", "INTEGRITY")) {
            assertTrue(isMermaidRetryableError(retryable), retryable)
        }

        assertEquals("Invalid diagram", mermaidErrorMessage("SYNTAX"))
        assertEquals("Diagram too large", mermaidErrorMessage("INPUT_LIMIT"))
        assertEquals("Inline preview too large", mermaidErrorMessage("RASTER_LIMIT"))
        assertEquals("Inline preview unavailable", mermaidErrorMessage("RASTER"))
        assertEquals("Rendering timed out", mermaidErrorMessage("TIMEOUT"))
        assertEquals("Diagram unavailable", mermaidErrorMessage("RENDER"))
        assertEquals("Diagram unavailable", mermaidErrorMessage("UNKNOWN"))
    }

    test("subscriptions share pixels and keep all visible images under soft pressure") {
        withContext(Dispatchers.Default) {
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
                } finally {
                    cache.close()
                }
                assertEquals(0L, cache.decodedBytes)
            }
        }
    }

    test("only SYNTAX and INPUT_LIMIT propagate across variants while RASTER_LIMIT and transient errors stay isolated") {
        withContext(Dispatchers.Default) {
            val ready = CompletableDeferred<Unit>()
            onWasmReady { ready.complete(Unit) }
            withTimeout(10_000) {
                ready.await()
                for (code in listOf("SYNTAX", "INPUT_LIMIT")) {
                    val renders = mutableListOf<String>()
                    val gate = CompletableDeferred<Unit>()
                    val cache = MermaidCache(this) { source, _, _ ->
                        renders += source
                        gate.await()
                        throw MermaidRenderException(code)
                    }
                    try {
                        val key = MermaidKey("rejected-$code", false, 1f)
                        val first = cache.subscribe(key, true)
                        val queued = cache.subscribe(key.copy(dark = true), true)
                        gate.complete(Unit)
                        while (first.entry.error == null) yield()
                        first.retry()
                        assertEquals(code, first.entry.error)
                        assertEquals(code, queued.entry.error)
                        assertEquals(code, cache.sourceError(key.source))
                        first.release()
                        queued.release()
                        val recycled = cache.subscribe(key.copy(dpr = 2f), true)
                        assertEquals(code, recycled.entry.error)
                        recycled.release()
                        val changed = cache.subscribe(key.copy(source = "changed-$code"), true)
                        while (changed.entry.error == null) yield()
                        assertEquals(listOf("rejected-$code", "changed-$code"), renders)
                        changed.release()
                    } finally {
                        cache.close()
                    }
                }

                // RASTER_LIMIT stays on its exact key, blocks same-key retry, does not block other variants.
                val rasterCalls = mutableListOf<MermaidKey>()
                val rasterCache = MermaidCache(this) { source, dark, dpr ->
                    rasterCalls += MermaidKey(source, dark, dpr)
                    if (!dark && dpr == 2f) throw MermaidRenderException("RASTER_LIMIT")
                    MermaidPng(ImageBitmap(8, 8), 80f, 40f, false)
                }
                try {
                    val limitedKey = MermaidKey("wide-diagram", false, 2f)
                    val limited = rasterCache.subscribe(limitedKey, true)
                    while (limited.entry.error == null) yield()
                    assertEquals("RASTER_LIMIT", limited.entry.error)
                    assertNull(rasterCache.sourceError("wide-diagram"))
                    limited.retry()
                    yield()
                    assertEquals("RASTER_LIMIT", limited.entry.error)
                    assertEquals(1, rasterCalls.size)

                    val otherVariant = rasterCache.subscribe(limitedKey.copy(dark = true), true)
                    while (otherVariant.entry.png == null) yield()
                    assertNotNull(otherVariant.entry.png)
                    assertNull(otherVariant.entry.error)
                    assertEquals(2, rasterCalls.size)
                    limited.release()
                    otherVariant.release()

                    // Same exact key stays retained without repeating the oversized PNG raster.
                    val reSubscribed = rasterCache.subscribe(limitedKey, true)
                    assertEquals("RASTER_LIMIT", reSubscribed.entry.error)
                    assertEquals(2, rasterCalls.size)
                    reSubscribed.release()
                } finally {
                    rasterCache.close()
                }

                // Transient error (e.g. TIMEOUT or RENDER) is retryable and does not propagate across variants.
                var attempts = 0
                val transientCache = MermaidCache(this) { _, dark, _ ->
                    attempts++
                    if (!dark && attempts == 1) throw MermaidRenderException("TIMEOUT")
                    MermaidPng(ImageBitmap(8, 8), 40f, 20f, false)
                }
                try {
                    val key = MermaidKey("transient", false, 1f)
                    val first = transientCache.subscribe(key, true)
                    while (first.entry.error == null) yield()
                    assertEquals("TIMEOUT", first.entry.error)
                    assertNull(transientCache.sourceError("transient"))

                    val dark = transientCache.subscribe(key.copy(dark = true), true)
                    while (dark.entry.png == null) yield()
                    assertNotNull(dark.entry.png)

                    first.retry()
                    while (first.entry.png == null) yield()
                    assertNull(first.entry.error)
                    assertNotNull(first.entry.png)
                    first.release()
                    dark.release()
                } finally {
                    transientCache.close()
                }
            }
        }
    }

    test("last unsubscribe, late completion, and screen disposal cancel work without contaminating new entries") {
        withContext(Dispatchers.Default) {
            coroutineScope {
                var started = 0
                var cancelled = 0
                val cache = MermaidCache(this) { _, _, _ ->
                    started++
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled++
                    }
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
                } finally {
                    cache.close()
                }
            }
        }
    }

    test("inline block UI separates INPUT_LIMIT, RASTER_LIMIT, transient Retry, simplified chip, and viewer failure isolation") {
        withContext(Dispatchers.Default) {
            suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
            val originalSource = "---\ntitle: Original\n---\nflowchart TD\n  A --> B"

            // 1. SYNTAX and INPUT_LIMIT: no Retry, no Enlarge, Source preserved.
            for ((code, expectedMessage) in listOf("SYNTAX" to "Invalid diagram", "INPUT_LIMIT" to "Diagram too large")) {
                coroutineScope {
                    val cache = MermaidCache(this) { _, _, _ -> throw MermaidRenderException(code) }
                    try {
                        withWasmScene(
                            content = {
                                CompositionLocalProvider(LocalEnlargeMermaid provides { _, _ -> }) {
                                    AssistantMermaidBlock(originalSource, MaterialTheme.typography.bodyMedium, cache)
                                }
                            },
                        ) { nodes ->
                            val texts = nodes.allTexts()
                            assertTrue(expectedMessage in texts, "$code: $texts")
                            assertTrue("Source" in texts && "Copy" in texts, "$code: $texts")
                            assertTrue(originalSource in texts, "$code: $texts")
                            assertFalse("Retry" in texts, "$code: $texts")
                            assertFalse("Enlarge" in texts, "$code: $texts")
                        }
                    } finally {
                        cache.close()
                    }
                }
            }

            // 2. RASTER_LIMIT: no Retry on same params, Enlarge preserved, Source preserved.
            coroutineScope {
                val cache = MermaidCache(this) { _, _, _ -> throw MermaidRenderException("RASTER_LIMIT") }
                try {
                    withWasmScene(
                        content = {
                            CompositionLocalProvider(LocalEnlargeMermaid provides { _, _ -> }) {
                                AssistantMermaidBlock(originalSource, MaterialTheme.typography.bodyMedium, cache)
                            }
                        },
                    ) { nodes ->
                        val texts = nodes.allTexts()
                        assertTrue("Inline preview too large" in texts, "$texts")
                        assertTrue("Enlarge" in texts, "$texts")
                        assertTrue("Source" in texts && "Copy" in texts, "$texts")
                        assertTrue(originalSource in texts, "$texts")
                        assertFalse("Retry" in texts, "$texts")
                    }
                } finally {
                    cache.close()
                }
            }

            // 3. Transient failure (TIMEOUT): both Retry and Enlarge available, Source preserved.
            coroutineScope {
                val cache = MermaidCache(this) { _, _, _ -> throw MermaidRenderException("TIMEOUT") }
                try {
                    withWasmScene(
                        content = {
                            CompositionLocalProvider(LocalEnlargeMermaid provides { _, _ -> }) {
                                AssistantMermaidBlock(originalSource, MaterialTheme.typography.bodyMedium, cache)
                            }
                        },
                    ) { nodes ->
                        val texts = nodes.allTexts()
                        assertTrue("Rendering timed out" in texts, "$texts")
                        assertTrue("Retry" in texts && "Enlarge" in texts, "$texts")
                        assertTrue(originalSource in texts, "$texts")
                    }
                } finally {
                    cache.close()
                }
            }

            // 4. Simplified chip appears ONLY when simplified == true; viewer failure preserves inline PNG and original source.
            coroutineScope {
                var simplifiedFlag = false
                val cache = MermaidCache(this) { _, _, _ ->
                    MermaidPng(ImageBitmap(12, 12), 120f, 60f, simplifiedFlag)
                }
                val viewer = EnlargedMermaid(originalSource, FocusRequester(), EnlargedPreviewOrigin.Conversation(GraphicalRootOwnerKey(Any())))
                try {
                    withWasmScene(
                        content = {
                            CompositionLocalProvider(LocalEnlargeMermaid provides { _, _ -> }) {
                                AssistantMermaidBlock(originalSource, MaterialTheme.typography.bodyMedium, cache)
                            }
                        },
                    ) { nodes ->
                        val texts = nodes.allTexts()
                        assertTrue("Mermaid diagram" in nodes.allDescriptions())
                        assertFalse("Simplified labels" in texts, "$texts")
                    }

                    // Viewer failure must NOT wipe the working inline cache entry and must retain Retry + Source + Copy source.
                    viewer.rendered("INVALID_OUTPUT")
                    withWasmScene(
                        content = { MermaidViewer(viewer, enabled = true, onClose = {}) },
                    ) { nodes ->
                        val texts = nodes.allTexts()
                        assertTrue("Diagram unavailable" in texts, "$texts")
                        assertTrue("Retry" in texts && "Copy source" in texts, "$texts")
                        assertTrue(originalSource in texts, "$texts")
                    }
                    val sub = cache.subscribe(MermaidKey(originalSource, false, 1f), true)
                    assertNotNull(sub.entry.png)
                    assertNull(sub.entry.error)
                    sub.release()

                    simplifiedFlag = true
                    val simplifiedSource = "flowchart LR\n  S1 --> S2"
                    withWasmScene(
                        content = {
                            CompositionLocalProvider(LocalEnlargeMermaid provides { _, _ -> }) {
                                AssistantMermaidBlock(simplifiedSource, MaterialTheme.typography.bodyMedium, cache)
                            }
                        },
                    ) { nodes ->
                        assertTrue("Simplified labels" in nodes.allTexts())
                        assertTrue("Mermaid diagram" in nodes.allDescriptions())
                    }
                } finally {
                    cache.close()
                }
            }
        }
    }
}
