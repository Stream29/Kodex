@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.window.LocalActiveClipEventsTarget
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.ui.UiTheme
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryContentRenderer
import io.github.stream29.kodex.app.ui.compose.LocalAssistantMarkdownRaw
import io.github.stream29.kodex.app.ui.compose.LocalEnlargeMermaid
import io.github.stream29.kodex.app.ui.compose.LocalMermaidCache
import io.github.stream29.kodex.app.ui.compose.MermaidCache
import io.github.stream29.kodex.app.ui.compose.MermaidPng
import io.github.stream29.kodex.app.ui.compose.MermaidRenderException
import io.github.stream29.kodex.cli.history.HistoryContentRenderer
import io.github.stream29.kodex.cli.history.HistoryMessageContent
import io.github.stream29.kodex.cli.history.HistoryStreamingContent
import io.github.stream29.kodex.cli.history.HistoryTextStyle
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.browser.document
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.w3c.dom.HTMLElement
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

val offscreenAssistantMarkdownTest by testSuite {
    test("assistant, reasoning and expanded prompts share the image but keep separate source controls") { offscreenTest {
        val code = "graph LR\nA-->B"
        val fence = "```mermaid\n$code\n```"
        var raw by mutableStateOf(true)
        var renders = 0
        OffscreenScene.create(width = 480, height = 1000) {
            val scope = rememberCoroutineScope()
            val cache = remember {
                MermaidCache(scope) { source, _, _ ->
                    assertEquals(code, source)
                    renders++
                    MermaidPng(ImageBitmap(16, 8), 160f, 80f, true)
                }
            }
            DisposableEffect(cache) { onDispose { cache.close() } }
            CompositionLocalProvider(LocalMermaidCache provides cache, LocalAssistantMarkdownRaw provides raw) {
                val renderer = rememberComposeHistoryContentRenderer()
                renderer.AssistantText(fence)
                renderer.ReasoningDetail(fence)
                renderer.SubagentCard("Worker", false, fence, "worker", null, null)
            }
        }.use { scene ->
            fun count(label: String) = scene.nodes().count { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
            }
            scene.settle { count(fence) == 2 }
            assertEquals(0, renders)
            raw = false
            scene.settle { count("Simplified labels") == 2 }
            scene.clickDescription("Show prompt for Worker")
            scene.settle { count("Simplified labels") == 3 }
            scene.click("Source")
            scene.settle { count(code) == 1 && count("Simplified labels") == 2 }
            scene.click("Diagram")
            scene.settle { count(code) == 0 && count("Simplified labels") == 3 }
            assertEquals(1, renders)
        }
    } }
    test("Mermaid errors keep source and copy, only recoverable failures offer retry and enlarge") { offscreenTest {
        val errors = mapOf(
            "SYNTAX" to "Invalid diagram",
            "LIMIT" to "Diagram too large",
            "POLICY" to "Diagram blocked by policy",
        )
        var code by mutableStateOf("SYNTAX")
        val renders = mutableListOf<String>()
        var enlarged: String? = null
        OffscreenScene.create(width = 480, height = 480) {
            val scope = rememberCoroutineScope()
            val cache = remember {
                MermaidCache(scope) { source, _, _ ->
                    renders += source
                    if (source != "RASTER" || renders.count { it == source } == 1) throw MermaidRenderException(source)
                    MermaidPng(ImageBitmap(8, 8), 60f, 60f, false)
                }
            }
            DisposableEffect(cache) { onDispose { cache.close() } }
            CompositionLocalProvider(
                LocalMermaidCache provides cache,
                LocalEnlargeMermaid provides { source, _ -> enlarged = source },
            ) {
                rememberComposeHistoryContentRenderer().AssistantText("```mermaid\n$code\n```")
            }
        }.use { scene ->
            for ((failure, message) in errors) {
                code = failure
                scene.settle { scene.hasText(message) && scene.hasText(failure) }
                assertTrue(scene.hasText("Copy"))
                scene.click("Source")
                scene.advance()
                assertTrue(scene.hasText(message))
                assertFalse(scene.hasText("Diagram") || scene.hasText("Retry") || scene.hasText("Enlarge"))
            }
            code = "RASTER"
            scene.settle { scene.hasText("Inline preview unavailable") && scene.hasText(code) }
            scene.click("Enlarge")
            assertEquals(code, enlarged)
            scene.click("Retry")
            scene.settle { scene.hasDescription("Mermaid diagram") }
            assertFalse(scene.hasText("Retry") || scene.hasText("Inline preview unavailable"))
            assertEquals(errors.keys.toList() + listOf("RASTER", "RASTER"), renders)
        }
    } }
    test("drag selection crosses the toolbar and includes Mermaid source but no button text") { offscreenTest {
        val code = "graph LR"
        val clipboardTarget = document.createElement("div") as HTMLElement
        OffscreenScene.create(width = 480, height = 480) {
            val scope = rememberCoroutineScope()
            val cache = remember { MermaidCache(scope) { _, _, _ -> MermaidPng(ImageBitmap(8, 8), 60f, 60f, false) } }
            DisposableEffect(cache) { onDispose { cache.close() } }
            CompositionLocalProvider(
                LocalMermaidCache provides cache,
                LocalActiveClipEventsTarget provides { clipboardTarget },
            ) {
                rememberComposeHistoryContentRenderer().AssistantText("Before\n\n```mermaid\n$code\n```\n\nAfter")
            }
        }.use { scene ->
            scene.settle { scene.hasDescription("Mermaid diagram") }
            scene.click("Source")
            scene.settle("Source has focus before starting a selection") {
                scene.hasText(code) && scene.overlayTextFocused("Source")
            }
            val before = scene.text("Before").boundsInWindow
            val after = scene.text("After").boundsInWindow
            val toolbar = scene.text("Source").boundsInWindow.center
            val source = scene.text(code).boundsInWindow.center
            val start = Offset(before.left + 0.5f, before.center.y)
            val finish = Offset(after.right - 0.5f, after.center.y)
            val held = PointerButtons(isPrimaryPressed = true)
            // Move away from the clicked button before pressing, as the browser does.
            scene.scene.sendPointerEvent(PointerEventType.Move, start, buttons = PointerButtons())
            scene.scene.sendPointerEvent(
                PointerEventType.Press, start, buttons = held, button = PointerButton.Primary,
            )
            scene.scene.sendPointerEvent(PointerEventType.Move, before.center, buttons = held)
            assertTrue(scene.overlayTextFocused("Before"), "Markdown selection takes focus from Source")
            scene.scene.sendPointerEvent(PointerEventType.Move, toolbar, buttons = held)
            scene.scene.sendPointerEvent(PointerEventType.Move, source, buttons = held)
            scene.scene.sendPointerEvent(PointerEventType.Move, finish, buttons = held)
            scene.advance()
            scene.scene.sendPointerEvent(
                PointerEventType.Release, finish, buttons = PointerButtons(), button = PointerButton.Primary,
            )
            scene.settle("Markdown selection retains focus after release") { scene.overlayTextFocused("After") }
            assertTrue(scene.hasText("Diagram") && scene.hasText("Source") && scene.hasText("Copy"))
            scene.key(Key.C, ctrl = true)
            val selected = assertNotNull(copyMarkdownSelection(clipboardTarget), "Compose did not handle the copy event")
            // Compose may insert line breaks between independently laid out text nodes.
            assertEquals("Before${code}After", selected.lines().joinToString(""), "Unexpected selection: <$selected>")
        }
    } }
    test("only assistant message text is rendered as Markdown with heading hierarchy and monospace code blocks") { offscreenTest {
        val source = "# Heading\n\nHello **bold**\n\n```kotlin\nval greeting = \"hello\"\n```"
        val assistant = StableAssistantMessage(listOf(
            ContentItem.OutputText(source),
            ContentItem.OutputText("Second *part*"),
            ContentItem.InputImage("data:image/png;base64,FAKE"),
        ))
        var monoFamily: FontFamily? = null
        val scene = OffscreenScene.create(width = 500, height = 1000) {
            UiTheme {
                monoFamily = browserMonospaceFontFamily()
                val renderer = rememberComposeHistoryContentRenderer()
                RenderedHistoryMessage(assistant, renderer)
                RenderedHistoryMessage(StableUserMessage(listOf(ContentItem.InputText("User $source"))), renderer)
                RenderedHistoryMessage(StableDeveloperMessage(listOf(ContentItem.InputText("Developer $source"))), renderer)
                RenderedHistoryMessage(StableAgentMessage("A", "B", listOf(AgentMessageInputContent.InputText("Agent $source"))), renderer)
            }
        }
        try {
            scene.settle("assistant Markdown") {
                scene.hasText("Heading") && scene.hasText("Hello bold") && scene.hasText("val greeting = \"hello\"")
            }
            assertTrue(scene.hasText("Second part"))
            assertTrue(scene.hasText("User $source"))
            assertTrue(scene.hasText("Developer $source"))
            assertTrue(scene.hasText("Agent $source"))
            assertTrue(
                scene.textLayout("Heading").layoutInput.style.fontSize.value >
                    scene.textLayout("Hello bold").layoutInput.style.fontSize.value,
            )
            assertEquals(monoFamily, scene.textLayout("val greeting = \"hello\"").layoutInput.style.fontFamily)
            assertTrue(scene.nodes().any {
                it.config.toString().contains("[inline data,") && !it.config.toString().contains("FAKE")
            })
            assertFalse(scene.nodes().any { it.config.toString().contains("FAKE") })
        } finally { scene.close() }
    } }

    test("default message slot stays plain outside graphical History") { offscreenTest {
        val source = "# Index **raw**"
        val scene = OffscreenScene.create {
            HistoryMessageContent(StableAssistantMessage(listOf(ContentItem.OutputText(source))))
        }
        try {
            scene.settle { scene.hasText(source) }
            assertFalse(scene.hasText("Index raw"))
        } finally { scene.close() }
    } }

    test("streamed snapshots append and replace without duplicating Markdown") { offscreenTest {
        val stream = TurnStream(RevertClock(0), TurnClock(1), "markdown-stream", 0)
        val noLegacy = MutableSharedFlow<AgentStreamEvent>()
        var parts by mutableStateOf<List<HistoryStreamingPart>>(
            listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "")),
        )
        val scene = OffscreenScene.create(width = 500, height = 1000) {
            HistoryStreamingContent(
                HistoryStreamingItem.Output(HistoryStreamingKind.Message, noLegacy, HistoryStreamingOutput(stream, parts)),
                rememberComposeHistoryContentRenderer(),
            )
        }
        try {
            scene.settle { scene.hasText("Assistant") }
            parts = listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "# Heading\n\nHello **"))
            parts = listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "# Heading\n\nHello **world**"))
            scene.settle("streamed Markdown") { scene.hasText("Heading") && scene.hasText("Hello world") }
            parts = listOf(
                HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "# Replacement\n\n> quoted"),
                HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, "**Second part**"),
            )
            scene.settle("replacement Markdown") {
                scene.hasText("Replacement") && scene.hasText("quoted") && scene.hasText("Second part")
            }
            assertFalse(scene.hasText("Hello world"))
        } finally { scene.close() }
    } }

    test("long synthetic Markdown stream remains interactive and reaches the final snapshot") { offscreenTest {
        val stream = TurnStream(RevertClock(0), TurnClock(2), "long-markdown-stream", 0)
        val noLegacy = MutableSharedFlow<AgentStreamEvent>()
        var streamText by mutableStateOf("")
        val sent = MutableStateFlow(0)
        var clicked by mutableStateOf(false)
        val scene = OffscreenScene.create(width = 700, height = 1000) {
            Column {
                Button(onClick = { clicked = true }) { Text("MARKDOWN_HEARTBEAT") }
                HistoryStreamingContent(
                    HistoryStreamingItem.Output(
                        HistoryStreamingKind.Message,
                        noLegacy,
                        HistoryStreamingOutput(stream, listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, streamText))),
                    ),
                    rememberComposeHistoryContentRenderer(),
                )
            }
        }
        try {
            scene.settle { scene.hasText("MARKDOWN_HEARTBEAT") }
            coroutineScope {
                val elapsed = TimeSource.Monotonic.markNow()
                val producer = launch {
                    repeat(120) { index ->
                        streamText += "\n\n**STREAM_PART_${index.toString().padStart(3, '0')}** " +
                            "synthetic long text 中文 ".repeat(5)
                        sent.value = index + 1
                        delay(20)
                    }
                }
                withTimeout(5_000) { sent.first { it >= 5 } }
                try {
                    withTimeout(5_000) {
                        while (true) {
                            scene.advance()
                            if (scene.nodes().any { node ->
                                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { "STREAM_PART_004" in it.text }
                                }) break
                            delay(4)
                        }
                    }
                } catch (failure: TimeoutCancellationException) {
                    throw AssertionError("Fifth rendered chunk did not appear; sent=${sent.value}", failure)
                }
                scene.click("MARKDOWN_HEARTBEAT")
                assertTrue(clicked, "Independent input must be processed while the stream is active")
                assertTrue(sent.value < 120, "The interaction must occur before the final chunk")
                withTimeout(30_000) { producer.join() }
                scene.settle("long Markdown final snapshot") {
                    scene.nodes().any { node ->
                        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { "STREAM_PART_119" in it.text }
                    }
                }
                println("Markdown synthetic stream: 120 chunks, interaction before completion, elapsed ${elapsed.elapsedNow()}")
            }
        } finally { scene.close() }
    } }
}

private fun copyMarkdownSelection(target: HTMLElement): String? = js("""{
    const clipboardData = new DataTransfer();
    const event = new ClipboardEvent("copy", { clipboardData, cancelable: true });
    target.dispatchEvent(event);
    return event.defaultPrevented ? clipboardData.getData("text/plain") : null;
}""")

@androidx.compose.runtime.Composable
private fun RenderedHistoryMessage(event: AgentCommit.Steerable, renderer: HistoryContentRenderer) {
    HistoryMessageContent(
        event,
        heading = { renderer.Heading(it, HistoryTextStyle.Bold) },
        body = { text, supporting ->
            renderer.Text(text, if (supporting) HistoryTextStyle.Dim else HistoryTextStyle.Normal)
        },
        assistantBody = { renderer.AssistantText(it) },
    )
}
