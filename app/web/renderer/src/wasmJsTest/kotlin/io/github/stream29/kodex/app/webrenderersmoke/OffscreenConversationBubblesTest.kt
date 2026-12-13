package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemHeader
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.app.ui.UiTheme
import io.github.stream29.kodex.app.ui.compose.AssistantMarkdownText
import io.github.stream29.kodex.app.ui.compose.ComposeTurnDivider
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryItemRenderer
import io.github.stream29.kodex.cli.history.HistoryItemContent
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.min
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private fun OffscreenScene.bubbleLayout(value: String): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    assertTrue(assertNotNull(text(value).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
    return layouts.single()
}

internal fun OffscreenScene.assertNoHistoryMiddleDot() {
    for (node in nodes()) {
        for (text in node.config.getOrNull(SemanticsProperties.Text).orEmpty()) assertFalse('\u00B7' in text.text, text.text)
        for (label in node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()) assertFalse('\u00B7' in label, label)
    }
}

val offscreenConversationBubblesTest by testSuite {
    test("subagent correspondence renders a named author without a separator") { offscreenTest {
        val item = object : MessageHistoryItemViewModel {
            override val index = 4
            override val state = MutableStateFlow(MessageHistoryItemState.Ready(
                StableUserMessage(listOf(ContentItem.InputText("Review sent")), AgentId(37), "Reviewer"), 2.seconds,
            ))
            override suspend fun readTimestamp(): Instant? = null
        }
        val scene = OffscreenScene.create(width = 280) {
            UiTheme { HistoryItemContent(item, rememberComposeHistoryItemRenderer()) }
        }
        try {
            scene.settle { scene.hasText("Review sent") }
            assertTrue(scene.hasText("Subagent Reviewer (#37)"))
            scene.assertNoHistoryMiddleDot()
        } finally { scene.close() }
    } }

    for (dark in listOf(false, true)) for (width in listOf(960, 280)) {
        test("built-in user messages render as right-aligned adaptive MD3 bubbles dark=$dark width=$width") { offscreenTest {
            val shortPrompt = "你用 kodex acp 来起"
            val longPrompt = "Please verify multiline wrapping inside the MD3 right-aligned user bubble with code `val x = 1` and long Chinese text 顺便检查窄屏折行与滚动条留白表现。".repeat(3)
            val first = object : MessageHistoryItemViewModel {
                override val index = 0
                override val state = MutableStateFlow<MessageHistoryItemState>(
                    MessageHistoryItemState.Ready(
                        StableUserMessage(listOf(
                            ContentItem.InputText(shortPrompt),
                            ContentItem.InputImage("data:image/png;base64,SECRET_IMAGE_PAYLOAD"),
                        )),
                        elapsed = Duration.ZERO,
                    ),
                )
                override suspend fun readTimestamp(): Instant? = null
            }
            val second = object : MessageHistoryItemViewModel {
                override val index = 1
                override val state = MutableStateFlow<MessageHistoryItemState>(
                    MessageHistoryItemState.Ready(
                        StableUserMessage(listOf(ContentItem.InputText(longPrompt))),
                        elapsed = 125.seconds,
                    ),
                )
                override suspend fun readTimestamp(): Instant? = null
            }
            val openedMenus = mutableListOf<Int>()
            val scheme = if (dark) darkColorScheme() else lightColorScheme()
            val scene = OffscreenScene.create(width = width, height = 1000) {
                UiTheme {
                    MaterialTheme(colorScheme = scheme) {
                        val renderer = rememberComposeHistoryItemRenderer { _, storageIndex, _ ->
                            openedMenus += storageIndex
                        }
                        Column(Modifier.fillMaxWidth()) {
                            HistoryItemContent(first, renderer)
                            HistoryItemContent(second, renderer)
                        }
                    }
                }
            }
            try {
                scene.settle { scene.hasText(shortPrompt) && scene.hasText(longPrompt) && scene.hasText("+2m 5s") }
                assertFalse(scene.hasText("User"), "Legacy full-width User heading must be removed")
                assertFalse(scene.hasText("+0s"), "Zero elapsed should not render noisy +0s metadata")
                assertFalse(scene.nodes().any { it.config.toString().contains("SECRET_IMAGE_PAYLOAD") })
                assertTrue(scene.nodes().any { it.config.toString().contains("[inline data,") })
                assertTrue(scene.hasDescription("User message"))
                assertTrue(scene.hasDescription("User message, +2m 5s"))
                assertTrue(scene.hasDescription("History entry 0"))
                assertTrue(scene.hasDescription("History entry 1"))

                val bubbles = scene.nodes()
                    .filter { it.config.getOrNull(SemanticsProperties.TestTag) == "history-user-bubble" }
                    .sortedBy { it.boundsInRoot.top }
                assertEquals(2, bubbles.size)
                val shortBubble = bubbles[0].boundsInRoot
                val longBubble = bubbles[1].boundsInRoot
                val expectedMaxWidth = min((width - 16) * 0.82f, 680f) + 2f

                assertTrue(shortBubble.right >= width - 16f && shortBubble.right <= width - 6f,
                    "Short bubble must align right without overlapping edge: $shortBubble")
                assertTrue(longBubble.right >= width - 16f && longBubble.right <= width - 6f,
                    "Long bubble must align right without overlapping edge: $longBubble")
                assertTrue(longBubble.width <= expectedMaxWidth,
                    "Long bubble width ${longBubble.width} exceeded cap $expectedMaxWidth")
                if (width >= 960) {
                    assertTrue(shortBubble.width < longBubble.width,
                        "Short bubble (${shortBubble.width}) must stay more compact than long bubble (${longBubble.width})")
                    assertTrue(shortBubble.left > width / 2f,
                        "Short bubble must sit on the right half at wide width: $shortBubble")
                }

                val longLayout = scene.bubbleLayout(longPrompt)
                assertTrue(longLayout.lineCount > 1)
                assertFalse(longLayout.hasVisualOverflow)
                assertEquals(scheme.onSecondaryContainer, longLayout.layoutInput.style.color)

                val metaBounds = scene.text("+2m 5s").boundsInRoot
                assertTrue(metaBounds.top >= longBubble.bottom - 1f, "Timestamp must sit below bubble")
                val metaStyle = scene.bubbleLayout("+2m 5s").layoutInput.style
                assertEquals(11.sp, metaStyle.fontSize)
                assertEquals(scheme.onSurfaceVariant, metaStyle.color)

                val row = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History entry 0") == true
                }
                scene.requestFocus(row)
                scene.settle {
                    scene.nodes().any {
                        it.id == row.id && it.config.getOrNull(SemanticsProperties.Focused) == true
                    }
                }
                val focusedBounds = row.boundsInWindow
                assertTrue(scheme.primary in scene.pixels(
                    focusedBounds.center.x.toInt(), focusedBounds.top.toInt()..(focusedBounds.top.toInt() + 1),
                ))
                assertEquals(shortBubble, scene.nodes().first { it.id == bubbles[0].id }.boundsInRoot)
                scene.contextDescription("History entry 0")
                assertEquals(listOf(0), openedMenus, "Right-click context menu must remain wired on user entries")
            } finally { scene.close() }
        } }
    }

    test("built-in WorkGroup keeps 2-level expand/collapse, left guide lines, and DisclosureFocusOwner focus retention") { offscreenTest {
        val reasoning = ReasoningHistoryItemViewModel(1, 3.seconds, "Verify guide lines and two-level disclosure.")
        val header = ToolHistoryItemHeader.Summary("Inspect repository", "succeeded", 5.seconds)
        val toolStates = MutableStateFlow<ToolHistoryItemState>(ToolHistoryItemState.Collapsed(header))
        val tool = object : ToolHistoryItemViewModel {
            override val index = 2
            override val state = toolStates
            override fun expand() {
                toolStates.value = ToolHistoryItemState.Expanded(
                    header,
                    StableFallbackJsonTool("inspect", name = "exec_command", arguments = JsonObject(emptyMap()), result = JsonPrimitive("ok")),
                )
            }
            override fun collapse() {
                toolStates.value = ToolHistoryItemState.Collapsed(header)
            }
        }
        val groupStates = MutableStateFlow<WorkGroupHistoryItemState>(WorkGroupHistoryItemState.Collapsed(8.seconds))
        val group = object : WorkGroupHistoryItemViewModel {
            override val indexRange = 1..2
            override val itemCount = 2
            override val state = groupStates
            override fun expand() {
                groupStates.value = WorkGroupHistoryItemState.Expanded(listOf(tool, reasoning), 8.seconds)
            }
            override fun collapse() {
                groupStates.value = WorkGroupHistoryItemState.Collapsed(8.seconds)
            }
        }
        val scene = OffscreenScene.create(width = 640, height = 800) {
            UiTheme {
                HistoryItemContent(group, rememberComposeHistoryItemRenderer())
            }
        }
        try {
            scene.settle { scene.hasDescription("History group: Take 2 actions") }
            assertEquals(0, scene.nodes().count { it.config.getOrNull(SemanticsProperties.TestTag) == "history-workgroup-guide" })

            val groupHeadingLeft = scene.text("Take 2 actions").boundsInRoot.left
            scene.clickDescription("History group: Take 2 actions")
            val preview = "Think: ${reasoning.summary}"
            scene.settle { scene.hasText(preview) && scene.hasDescription("Expand History item: Inspect repository") }
            scene.assertNoHistoryMiddleDot()
            assertEquals(2, scene.nodes().count { it.config.getOrNull(SemanticsProperties.TestTag) == "history-workgroup-guide" })
            assertFalse(scene.hasText(reasoning.summary))
            assertEquals(0, scene.nodes().count { it.config.getOrNull(SemanticsProperties.TestTag) == "history-reasoning-guide" })
            assertEquals(0, scene.nodes().count { it.config.getOrNull(SemanticsProperties.TestTag) == "history-tool-detail-guide" })

            val thinkLeft = scene.text(preview).boundsInRoot.left
            assertTrue(thinkLeft > groupHeadingLeft, "WorkGroup children must indent right of group heading")

            scene.click(preview)
            scene.settle { scene.hasText(reasoning.summary) }
            assertEquals(1, scene.nodes().count { it.config.getOrNull(SemanticsProperties.TestTag) == "history-reasoning-guide" })
            val summaryBounds = scene.text(reasoning.summary).boundsInRoot
            assertTrue(summaryBounds.left >= thinkLeft, "Reasoning detail must indent along second-level guide")

            val collapsedTool = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Expand History item: Inspect repository") == true
            }
            assertTrue(assertNotNull(collapsedTool.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.key(Key.Spacebar)
            scene.settle { scene.hasDescription("History tool: Run a command") && scene.hasText("Tool: exec_command") }
            assertEquals(1, scene.nodes().count { it.config.getOrNull(SemanticsProperties.TestTag) == "history-tool-detail-guide" })
            val expandedTool = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History tool: Run a command") == true
            }
            assertEquals(true, expandedTool.config.getOrNull(SemanticsProperties.Focused))
            assertTrue(scene.hasText(reasoning.summary), "Expanding a sibling tool must leave Think expanded")

            scene.key(Key.Spacebar)
            scene.settle { scene.hasDescription("Expand History item: Inspect repository") }
            val recollapsedTool = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Expand History item: Inspect repository") == true
            }
            assertEquals(true, recollapsedTool.config.getOrNull(SemanticsProperties.Focused))
            assertTrue(scene.hasText(reasoning.summary))
        } finally { scene.close() }
    } }

    test("ACP tool call inside unified WorkGroup and TurnDivider keep guide lines and single-line divider layout") { offscreenTest {
        val reasoning = ReasoningHistoryItemViewModel(1, 1.seconds, "ACP reasoning trace detail")
        val header = ToolHistoryItemHeader.Summary("Read config", "completed", 3.seconds)
        val toolStates = MutableStateFlow<ToolHistoryItemState>(ToolHistoryItemState.Collapsed(header))
        val tool = object : ToolHistoryItemViewModel {
            override val index = 2
            override val state = toolStates
            override fun expand() {
                toolStates.value = ToolHistoryItemState.Expanded(
                    header,
                    StableAcpToolCall(
                        toolCallId = "acp-2",
                        title = "Read config",
                        kind = "read",
                        status = "completed",
                        summary = "settings.gradle.kts",
                        rawOutput = JsonObject(mapOf("ok" to JsonPrimitive(true))),
                    ),
                )
            }
            override fun collapse() {
                toolStates.value = ToolHistoryItemState.Collapsed(header)
            }
        }
        val groupState = MutableStateFlow<WorkGroupHistoryItemState>(WorkGroupHistoryItemState.Collapsed(4.seconds))
        val group = object : WorkGroupHistoryItemViewModel {
            override val indexRange = 1..2
            override val itemCount = 2
            override val state = groupState
            override fun expand() {
                groupState.value = WorkGroupHistoryItemState.Expanded(listOf(tool, reasoning), 4.seconds)
            }
            override fun collapse() {
                groupState.value = WorkGroupHistoryItemState.Collapsed(4.seconds)
            }
        }
        val scene = OffscreenScene.create(width = 640, height = 800) {
            UiTheme {
                Column(Modifier.fillMaxWidth()) {
                    HistoryItemContent(group, rememberComposeHistoryItemRenderer())
                    ComposeTurnDivider(labels = listOf("Worked for 12s"), dividerTag = "history-turn-divider")
                }
            }
        }
        try {
            scene.settle { scene.hasText("Take 2 actions") && scene.hasText("Worked for 12s") }
            val divider = scene.nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == "history-turn-divider" }
            val labelBounds = scene.text("Worked for 12s").boundsInRoot
            assertTrue(divider.boundsInRoot.left >= labelBounds.right, "Turn divider line must sit beside the label")
            assertTrue(divider.boundsInRoot.width > 100f)
            assertEquals(12.sp, scene.bubbleLayout("Worked for 12s").layoutInput.style.fontSize)

            scene.click("Take 2 actions")
            val preview = "Think: ${reasoning.summary}"
            scene.settle { scene.hasText(preview) && scene.hasDescription("Expand History item: Read config") }
            scene.assertNoHistoryMiddleDot()
            assertEquals(2, scene.nodes().count { it.config.getOrNull(SemanticsProperties.TestTag) == "history-workgroup-guide" })

            scene.click(preview)
            scene.settle { scene.hasText(reasoning.summary) }
            assertEquals(1, scene.nodes().count { it.config.getOrNull(SemanticsProperties.TestTag) == "history-reasoning-guide" })

            scene.clickDescription("Expand History item: Read config")
            scene.settle { scene.hasText("Output") }
            assertEquals(1, scene.nodes().count { it.config.getOrNull(SemanticsProperties.TestTag) == "history-tool-detail-guide" })
        } finally { scene.close() }
    } }

    test("AssistantMarkdown renders IDEA scale code blocks and soft-wrapping prose cleanly") { offscreenTest {
        val sample = buildString {
            appendLine("Regular paragraph with `inline_token` and soft wrap across narrow containers.")
            appendLine()
            appendLine("```kotlin")
            appendLine("val greeting = \"hello\"")
            appendLine("```")
        }
        var monoFamily: FontFamily? = null
        val scene = OffscreenScene.create(width = 480, height = 600) {
            UiTheme {
                monoFamily = io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily()
                AssistantMarkdownText(sample)
            }
        }
        try {
            scene.settle { scene.hasText("val greeting = \"hello\"") }
            val codeLayout = scene.bubbleLayout("val greeting = \"hello\"")
            assertEquals(13.sp, codeLayout.layoutInput.style.fontSize)
            assertEquals(19.sp, codeLayout.layoutInput.style.lineHeight)
            assertEquals(monoFamily, codeLayout.layoutInput.style.fontFamily)
        } finally { scene.close() }
    } }
}
