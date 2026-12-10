package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.cli.history.acpHistoryTitle
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.app.history.contract.item.*
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryItemRenderer
import io.github.stream29.kodex.cli.history.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecOutput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

private fun OffscreenScene.hierarchyLayout(value: String): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    assertTrue(assertNotNull(text(value).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
    return layouts.single()
}

val offscreenHistoryToolHierarchyTest by testSuite {
    for (width in listOf(180, 360)) for (dark in listOf(false, true)) {
        test("ACP stored collapsed title is one ellipsized line and expands width=$width dark=$dark") { offscreenTest {
            val rawTitle = "执行命令 🧪 " + "long-title-".repeat(20) + "\nsecond line"
            val summary = acpHistoryTitle(rawTitle, "execute", null, null, null).display()
            val event = StableAcpToolCall(
                toolCallId = "acp-title", title = rawTitle, kind = "execute", status = "completed",
                rawOutput = JsonPrimitive("complete output"),
            )
            val header = ToolHistoryItemHeader.Summary(summary, "completed", 0.milliseconds)
            val states = MutableStateFlow<ToolHistoryItemState>(ToolHistoryItemState.Collapsed(header))
            val item = object : ToolHistoryItemViewModel {
                override val index = 1
                override val state = states
                override fun expand() { states.value = ToolHistoryItemState.Expanded(header, event) }
                override fun collapse() { states.value = ToolHistoryItemState.Collapsed(header) }
            }
            val scene = OffscreenScene.create(width = width, height = 1000) {
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    HistoryItemContent(item, rememberComposeHistoryItemRenderer())
                }
            }
            try {
                scene.settle { scene.hasDescription("Expand History item: $summary") }
                val layout = scene.hierarchyLayout(summary)
                assertEquals(summary, layout.layoutInput.text.text)
                assertEquals(1, layout.layoutInput.maxLines)
                assertEquals(TextOverflow.Ellipsis, layout.layoutInput.overflow)
                assertEquals(1, layout.lineCount)
                assertTrue(layout.hasVisualOverflow)
                assertTrue(layout.getLineEnd(0, visibleEnd = true) < summary.length)
                scene.clickDescription("Expand History item: $summary")
                scene.settle { scene.hasDescription("History tool: $summary") }
                assertTrue(scene.hierarchyLayout(summary).lineCount > 1)
                scene.clickDescription("History tool: $summary")
                scene.settle { scene.hasDescription("Expand History item: $summary") }
                assertEquals(1, scene.hierarchyLayout(summary).lineCount)
            } finally { scene.close() }
        } }

        test("ACP pending collapsed title is one ellipsized line and expands width=$width dark=$dark") { offscreenTest {
            val rawTitle = "运行中 🧪 " + "long-title-".repeat(20) + "\nsecond line"
            val summary = acpHistoryTitle(rawTitle, "execute", rawTitle, null, null).display()
            val event = PendingAcpToolCall(
                toolCallId = "pending-acp-title", title = rawTitle, kind = "execute", summary = rawTitle,
                rawInput = JsonPrimitive("full input"),
            )
            val scene = OffscreenScene.create(width = width, height = 1000) {
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    HistoryEventContent(event, rememberComposeHistoryItemRenderer())
                }
            }
            try {
                scene.settle { scene.hasDescription("History tool: $summary") }
                val layout = scene.hierarchyLayout(summary)
                assertEquals(summary, layout.layoutInput.text.text)
                assertEquals(1, layout.layoutInput.maxLines)
                assertEquals(TextOverflow.Ellipsis, layout.layoutInput.overflow)
                assertEquals(1, layout.lineCount)
                assertTrue(layout.hasVisualOverflow)
                assertTrue(layout.getLineEnd(0, visibleEnd = true) < summary.length)
                scene.clickDescription("History tool: $summary")
                scene.settle { scene.hasText("Input") }
                assertTrue(!scene.hasText("Tool: execute"))
                assertTrue(scene.hierarchyLayout(summary).lineCount > 1)
                scene.clickDescription("History tool: $summary")
                scene.settle { !scene.hasText("Input") }
                assertEquals(1, scene.hierarchyLayout(summary).lineCount)
            } finally { scene.close() }
        } }
    }
    for (width in listOf(180, 360)) for (failed in listOf(false, true)) {
        test("collapsed command stays one visual line and expanded command remains complete width=$width failed=$failed") { offscreenTest {
            val preview = "printf " + "long-command-".repeat(12)
            val command = "$preview\nprintf 'second line'"
            val summary = "检查命令 🧪 " + "long-intent-".repeat(12)
            val event = StableCommandExecution(
                "one-line", action = StableCommandExecutionAction.ExecCommand(
                    ExecCommandArguments(command, name = summary, yieldTimeMillis = 1000)),
                result = if (failed) StableCommandExecutionResult.Failure("fixture error")
                else StableCommandExecutionResult.Output(UnifiedExecOutput("chunk", 0.0, 0, originalTokenCount = 1, output = "ok")),
            )
            val header = ToolHistoryItemHeader.CommandExecution(
                CommandExecutionHistoryAction.Run(summary),
                if (failed) CommandExecutionHistoryResult.Failure else CommandExecutionHistoryResult.Output(0, null),
                0.milliseconds,
            )
            val states = MutableStateFlow<ToolHistoryItemState>(ToolHistoryItemState.Collapsed(header))
            val item = object : ToolHistoryItemViewModel {
                override val index = 1
                override val state = states
                override fun expand() { states.value = ToolHistoryItemState.Expanded(header, event) }
                override fun collapse() { states.value = ToolHistoryItemState.Collapsed(header) }
            }
            val scene = OffscreenScene.create(width = width, height = 1000) {
                MaterialTheme { HistoryItemContent(item, rememberComposeHistoryItemRenderer()) }
            }
            try {
                scene.settle { scene.hasDescription("Expand History item: $summary") }
                assertEquals(1, scene.hierarchyLayout(summary).lineCount)
                assertFalse(scene.hasText(command))
                scene.clickDescription("Expand History item: $summary")
                scene.settle { scene.hasDescription("History tool: $summary") && scene.hasText(command) }
                assertEquals(command, scene.hierarchyLayout(command).layoutInput.text.text)
                assertTrue(scene.hierarchyLayout(command).lineCount > 1)
                scene.clickDescription("History tool: $summary")
                scene.settle { scene.hasDescription("Expand History item: $summary") }
                assertEquals(1, scene.hierarchyLayout(summary).lineCount)
            } finally { scene.close() }
        } }
    }
    for (width in listOf(180, 360)) {
        test("running command stays one visual line when collapsed width=$width") { offscreenTest {
            val command = "printf " + "long-command-".repeat(12)
            val summary = "等待命令 🧪 " + "long-intent-".repeat(12)
            val event = PendingCommandExecution(
                "running-one-line", action = PendingCommandExecutionAction.ExecCommand(
                    ExecCommandArguments(command, name = summary, yieldTimeMillis = 1000)),
            )
            val scene = OffscreenScene.create(width = width, height = 1000) {
                MaterialTheme { HistoryEventContent(event, rememberComposeHistoryItemRenderer()) }
            }
            try {
                scene.settle { scene.hasDescription("History tool: $summary") }
                assertEquals(1, scene.hierarchyLayout(summary).lineCount)
            } finally { scene.close() }
        } }
    }
    for (width in listOf(180, 360)) for (dark in listOf(false, true)) for (failed in listOf(false, true)) {
        test("ordinary stored tool title and detail hierarchy width=$width dark=$dark failed=$failed") { offscreenTest {
            val summary = if (failed) "Failed to run external" else "external"
            val status = if (failed) "failed" else "succeeded"
            val event = StableFallbackJsonTool("hierarchy", name = "external", arguments = JsonObject(emptyMap()),
                result = JsonPrimitive("full result\n  retained"), success = !failed)
            val header = ToolHistoryItemHeader.Summary(summary, status, 0.milliseconds)
            val states = MutableStateFlow<ToolHistoryItemState>(ToolHistoryItemState.Collapsed(header))
            val item = object : ToolHistoryItemViewModel {
                override val index = 1
                override val state = states
                override fun expand() { states.value = ToolHistoryItemState.Expanded(header, event) }
                override fun collapse() { states.value = ToolHistoryItemState.Collapsed(header) }
            }
            val scheme = if (dark) darkColorScheme() else lightColorScheme()
            val scene = OffscreenScene.create(width = width, height = 1000) {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                    MaterialTheme(colorScheme = scheme) {
                        val renderer = rememberComposeHistoryItemRenderer()
                        renderer.Text("Body reference", HistoryTextStyle.Normal)
                        HistoryItemContent(item, renderer)
                    }
                }
            }
            try {
                scene.settle { scene.hasDescription("Expand History item: $summary") }
                val body = scene.hierarchyLayout("Body reference").layoutInput.style
                val collapsed = scene.hierarchyLayout(summary).layoutInput.style
                assertTrue(collapsed.fontSize.value >= body.fontSize.value)
                assertTrue((collapsed.fontWeight?.weight ?: 0) >= FontWeight.SemiBold.weight)
                assertEquals(if (failed) scheme.error else scheme.onSurface, collapsed.color)
                val node = scene.nodes().first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Expand History item: $summary") == true
                }
                assertTrue(assertNotNull(node.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
                scene.key(Key.Enter)
                scene.settle { scene.hasText("Tool: external") && scene.hasText("Result") }
                val expanded = scene.hierarchyLayout(summary).layoutInput.style
                assertEquals(collapsed.fontSize, expanded.fontSize)
                assertEquals(collapsed.fontWeight, expanded.fontWeight)
                assertEquals(collapsed.color, expanded.color)
                assertEquals(scheme.onSurfaceVariant, scene.hierarchyLayout("Tool: external").layoutInput.style.color)
                scene.click("Result")
                val result = "Result: full result\n  retained"
                scene.settle { scene.hasText(result) }
                assertEquals(scheme.onSurface, scene.hierarchyLayout(result).layoutInput.style.color)
                assertEquals(result, scene.hierarchyLayout(result).layoutInput.text.text)
            } finally { scene.close() }
        } }
    }
    for (dark in listOf(false, true)) {
        test("command metadata is secondary and recorded output stays primary dark=$dark") { offscreenTest {
            val event = StableCommandExecution(
                "command-hierarchy",
                action = StableCommandExecutionAction.ExecCommand(
                    ExecCommandArguments("printf hello", name = "Print greeting", workdir = "/fixture", yieldTimeMillis = 10_000)),
                result = StableCommandExecutionResult.Output(
                    UnifiedExecOutput("fake", 0.0, exitCode = 0, originalTokenCount = 2, output = "raw\n  output")),
            )
            val scheme = if (dark) darkColorScheme() else lightColorScheme()
            val scene = OffscreenScene.create(width = 360) {
                MaterialTheme(colorScheme = scheme) {
                    HistoryEventContent(event, rememberComposeHistoryItemRenderer())
                }
            }
            try {
                scene.settle { scene.hasDescription("History tool: Print greeting") }
                scene.clickDescription("History tool: Print greeting")
                val metadata = "exec_command; cwd=/fixture; yield_time_ms=10000"
                val outputHeader = "output(exit_code=0; wall_time=0.0s; original_token_count=2):"
                scene.settle { scene.hasText(metadata) && scene.hasText("raw\n  output") }
                assertEquals(scheme.onSurfaceVariant, scene.hierarchyLayout(metadata).layoutInput.style.color)
                assertEquals(scheme.onSurfaceVariant, scene.hierarchyLayout(outputHeader).layoutInput.style.color)
                assertEquals(scheme.onSurface, scene.hierarchyLayout("raw\n  output").layoutInput.style.color)
                assertEquals(FontFamily.Monospace, scene.hierarchyLayout("raw\n  output").layoutInput.style.fontFamily)
            } finally { scene.close() }
        } }
        test("running title and media failure preserve status and error semantics dark=$dark") { offscreenTest {
            val scheme = if (dark) darkColorScheme() else lightColorScheme()
            val scene = OffscreenScene.create(width = 360, height = 1000) {
                MaterialTheme(colorScheme = scheme) {
                    val renderer = rememberComposeHistoryItemRenderer()
                    renderer.Text("Body reference", HistoryTextStyle.Normal)
                    HistoryEventContent(PendingAcpToolCall("running", title = "Running external", kind = "external", status = "in_progress"), renderer)
                    HistoryEventContent(PendingAcpToolCall("waiting", title = "Waiting external", status = "pending"), renderer)
                    HistoryEventContent(StableReadMedia("media", arguments = ReadMediaToolArguments("sample.png"),
                        result = StableReadMediaResult.Failure("fixture failed")), renderer)
                }
            }
            try {
                scene.settle { scene.hasDescription("History tool: Running external") && scene.hasDescription("History tool: Read media: sample.png") }
                val title = scene.hierarchyLayout("Running external").layoutInput.style
                assertTrue(title.fontSize.value >= scene.hierarchyLayout("Body reference").layoutInput.style.fontSize.value)
                assertTrue((title.fontWeight?.weight ?: 0) >= FontWeight.SemiBold.weight)
                assertEquals(scheme.tertiary, title.color)
                val waiting = scene.hierarchyLayout("Waiting external").layoutInput.style.color
                assertTrue(waiting != title.color && waiting != scheme.onSurface)
                scene.clickDescription("History tool: Read media: sample.png")
                scene.settle { scene.hasText("error: fixture failed") }
                assertEquals(scheme.onSurfaceVariant, scene.hierarchyLayout("read_media").layoutInput.style.color)
                assertEquals(scheme.onSurface, scene.hierarchyLayout("error: fixture failed").layoutInput.style.color)
            } finally { scene.close() }
        } }
    }
}
