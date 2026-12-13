package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.font.FontFamily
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
import io.github.stream29.kodex.cli.history.HistoryContentRenderer
import io.github.stream29.kodex.cli.history.HistoryMessageContent
import io.github.stream29.kodex.cli.history.HistoryStreamingContent
import io.github.stream29.kodex.cli.history.HistoryTextStyle
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.TimeSource

val offscreenAssistantMarkdownTest by testSuite {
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
