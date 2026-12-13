package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.text.style.TextOverflow
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.app.history.contract.item.*
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryItemRenderer
import io.github.stream29.kodex.cli.history.*
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

val offscreenHistoryToolHierarchyTest by testSuite {
    test("ACP stored and pending collapsed titles stay one ellipsized line and expand on narrow width") { offscreenTest {
        val storedTitle = "执行命令 🧪 " + "long-title-".repeat(20) + "\nsecond line"
        val storedSummary = acpHistoryTitle(storedTitle, "execute", null, null, null).display()
        val storedItem = testToolHistoryItem(
            header = ToolHistoryItemHeader.Summary(storedSummary, "completed", 0.milliseconds),
            event = StableAcpToolCall(
                toolCallId = "acp-title", title = storedTitle, kind = "execute", status = "completed",
                rawOutput = JsonPrimitive("complete output"),
            ),
        )
        val pendingTitle = "运行中 🧪 " + "long-title-".repeat(20) + "\nsecond line"
        val pendingSummary = acpHistoryTitle(pendingTitle, "execute", pendingTitle, null, null).display()
        val pendingEvent = PendingAcpToolCall(
            toolCallId = "pending-acp-title", title = pendingTitle, kind = "execute", summary = pendingTitle,
            rawInput = JsonPrimitive("full input"),
        )
        val scene = OffscreenScene.create(width = 180, height = 1400) {
            Column {
                val renderer = rememberComposeHistoryItemRenderer()
                HistoryItemContent(storedItem, renderer)
                HistoryEventContent(pendingEvent, renderer)
            }
        }
        try {
            scene.settle {
                scene.hasDescription("Expand History item: $storedSummary") &&
                    scene.hasDescription("History tool: $pendingSummary")
            }
            for (summary in listOf(storedSummary, pendingSummary)) {
                val layout = scene.textLayout(summary)
                assertEquals(summary, layout.layoutInput.text.text)
                assertEquals(1, layout.layoutInput.maxLines)
                assertEquals(TextOverflow.Ellipsis, layout.layoutInput.overflow)
                assertEquals(1, layout.lineCount)
                assertTrue(layout.hasVisualOverflow)
                assertTrue(layout.getLineEnd(0, visibleEnd = true) < summary.length)
            }
            scene.clickDescription("Expand History item: $storedSummary")
            scene.settle { scene.hasDescription("History tool: $storedSummary") }
            assertTrue(scene.textLayout(storedSummary).lineCount > 1)
            scene.clickDescription("History tool: $storedSummary")
            scene.settle { scene.hasDescription("Expand History item: $storedSummary") }
            assertEquals(1, scene.textLayout(storedSummary).lineCount)

            scene.clickDescription("History tool: $pendingSummary")
            scene.settle { scene.hasText("Input") }
            assertFalse(scene.hasText("Tool: execute"))
            assertTrue(scene.textLayout(pendingSummary).lineCount > 1)
            scene.clickDescription("History tool: $pendingSummary")
            scene.settle { !scene.hasText("Input") }
            assertEquals(1, scene.textLayout(pendingSummary).lineCount)
        } finally { scene.close() }
    } }

    test("stored and running commands stay one visual line collapsed and reveal complete multiline command") { offscreenTest {
        val preview = "printf " + "long-command-".repeat(12)
        val command = "$preview\nprintf 'second line'"
        val storedSummary = "检查命令 🧪 " + "long-intent-".repeat(12)
        val storedItem = testToolHistoryItem(
            header = ToolHistoryItemHeader.SpawnTerminal(storedSummary, SpawnTerminalHistoryResult.Output(0), 0.milliseconds),
            event = StableSpawnTerminal(
                "one-line",
                arguments = SpawnTerminalArguments(command, name = storedSummary, timeout = 1),
                result = StableSpawnTerminalResult.Output(SpawnTerminalOutput("chunk", 0.0, 0, originalTokenCount = 1, output = "ok")),
            ),
        )
        val runningSummary = "等待命令 🧪 " + "long-intent-".repeat(12)
        val runningEvent = PendingSpawnTerminal(
            "running-one-line",
            arguments = SpawnTerminalArguments(preview, name = runningSummary, timeout = 1),
        )
        val scene = OffscreenScene.create(width = 180, height = 1400) {
            Column {
                val renderer = rememberComposeHistoryItemRenderer()
                HistoryItemContent(storedItem, renderer)
                HistoryEventContent(runningEvent, renderer)
            }
        }
        try {
            scene.settle {
                scene.hasDescription("Expand History item: $storedSummary") &&
                    scene.hasDescription("History tool: $runningSummary")
            }
            assertEquals(1, scene.textLayout(storedSummary).lineCount)
            assertEquals(1, scene.textLayout(runningSummary).lineCount)
            assertFalse(scene.hasText(command))
            scene.clickDescription("Expand History item: $storedSummary")
            scene.settle { scene.hasDescription("History tool: $storedSummary") && scene.hasText(command) }
            assertEquals(command, scene.textLayout(command).layoutInput.text.text)
            assertTrue(scene.textLayout(command).lineCount > 1)
            scene.clickDescription("History tool: $storedSummary")
            scene.settle { scene.hasDescription("Expand History item: $storedSummary") }
            assertEquals(1, scene.textLayout(storedSummary).lineCount)
        } finally { scene.close() }
    } }
}
