package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.app.ui.browser.BrowserTheme
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryContentRenderer
import io.github.stream29.kodex.cli.history.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.spawnterminal.*
import kotlin.test.*
import kotlin.time.Duration.Companion.microseconds

val offscreenHistoryToolsTest by testSuite {
    for (width in listOf(160, 360)) for (scale in listOf(1f, 1.5f)) {
        test("Plan status columns stay aligned and compact width=$width scale=$scale") { offscreenTest {
            val longStep = "核对 app/web/renderer/src/wasmJsMain/kotlin/HistoryContentRenderer.kt " +
                "并确认长路径和中文步骤能够自然折行"
            val event = StablePlanUpdate("plan", arguments = UpdatePlanArgs(null, listOf(
                PlanItemArg("FIRST_PLAN_STEP", StepStatus.Completed),
                PlanItemArg(longStep, StepStatus.InProgress),
                PlanItemArg("FINAL_PLAN_STEP", StepStatus.Pending),
            )))
            val scene = OffscreenScene.create(width = width, height = 2000) {
                BrowserTheme {
                    CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                        HistoryPlanContent(event, rememberComposeHistoryContentRenderer())
                    }
                }
            }
            try {
                scene.settle { scene.hasText("FINAL_PLAN_STEP") }
                val heading = scene.text("Update Plan").boundsInRoot
                val first = scene.text("FIRST_PLAN_STEP").boundsInRoot
                val middle = scene.text(longStep).boundsInRoot
                val last = scene.text("FINAL_PLAN_STEP").boundsInRoot
                assertTrue(first.left > heading.left)
                assertEquals(first.left, middle.left)
                assertEquals(first.left, last.left)
                assertTrue(middle.top - first.bottom in 1f..6f)
                assertTrue(last.top - middle.bottom in 1f..6f)
                assertTrue(listOf(first, middle, last).all { it.right <= width })
                assertTrue(listOf("[x]", ">", "x").none(scene::hasText))

                val statuses = listOf("Completed", "In progress", "Pending")
                val statusRows = scene.nodes().filter {
                    it.config.getOrNull(SemanticsProperties.StateDescription) in statuses
                }
                assertEquals(statuses, statusRows.map { it.config.getOrNull(SemanticsProperties.StateDescription) })
                assertTrue(statusRows.all { it.config.getOrNull(SemanticsActions.OnClick) == null })
                assertEquals(
                    listOf("history-plan-icon-completed", "history-plan-icon-in-progress", "history-plan-icon-pending"),
                    scene.nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
                        .filter { it.startsWith("history-plan-icon-") },
                )
                with(scene.planTextLayout("Update Plan").layoutInput.style) {
                    assertEquals(14.sp, fontSize)
                    assertEquals(21.sp, lineHeight)
                    assertEquals(FontWeight.Bold, fontWeight)
                }
                for ((step, weight) in listOf(
                    "FIRST_PLAN_STEP" to FontWeight.Normal,
                    longStep to FontWeight.SemiBold,
                    "FINAL_PLAN_STEP" to FontWeight.Normal,
                )) {
                    val layout = scene.planTextLayout(step)
                    with(layout.layoutInput.style) {
                        assertEquals(13.sp, fontSize)
                        assertEquals(19.sp, lineHeight)
                        assertEquals(weight, fontWeight)
                    }
                    if (step == longStep) assertTrue(layout.lineCount > 1)
                    assertFalse(layout.hasVisualOverflow)
                }
            } finally { scene.close() }
        } }
    }
    test("Plan progress count and elapsed time share the heading without a middle dot") { offscreenTest {
        val event = StablePlanUpdate("plan", arguments = UpdatePlanArgs("  Explanation  ", listOf(
            PlanItemArg("First", StepStatus.Completed), PlanItemArg("Second", StepStatus.InProgress), PlanItemArg("Third", StepStatus.Pending),
        )))
        val scene = OffscreenScene.create { BrowserTheme { HistoryPlanContent(event, rememberComposeHistoryContentRenderer(1_500.microseconds)) } }
        try {
            scene.settle { scene.hasText("1/3") && scene.hasText(" +2ms") }
            val heading = scene.text("Update Plan").boundsInRoot
            val explanation = scene.text("Explanation").boundsInRoot
            val count = scene.text("1/3").boundsInRoot
            val elapsed = scene.text(" +2ms").boundsInRoot
            assertTrue(heading.right < explanation.left && explanation.right < count.left && count.right < elapsed.left)
            assertTrue(listOf(explanation, count, elapsed).all { it.center.y in heading.top..heading.bottom })
            for (label in listOf("1/3", " +2ms")) {
                with(scene.planTextLayout(label).layoutInput.style) {
                    assertEquals(12.sp, fontSize)
                    assertEquals("tnum", fontFeatureSettings)
                }
            }
            assertEquals(FontWeight.SemiBold, scene.planTextLayout("1/3").layoutInput.style.fontWeight)
            val renderedText = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
            assertTrue(renderedText.none { text -> text.text.any { it.code == 0x00B7 } })
        } finally { scene.close() }
    } }

    test("single-line Plan explanation ellipsizes inline and expands to selectable wrapped text") { offscreenTest {
        val note = "Review the full plan explanation. ".repeat(8).trim()
        val event = StablePlanUpdate("plan", arguments = UpdatePlanArgs(note, listOf(
            PlanItemArg("First step", StepStatus.InProgress),
        )))
        val scene = OffscreenScene.create(width = 160) {
            BrowserTheme { HistoryPlanContent(event, rememberComposeHistoryContentRenderer()) }
        }
        try {
            scene.settle { scene.hasText(note) }
            val heading = scene.text("Update Plan").boundsInRoot
            val collapsed = scene.text(note)
            assertTrue(collapsed.boundsInRoot.left > heading.right)
            assertTrue(collapsed.boundsInRoot.center.y in heading.top..heading.bottom)
            assertEquals("Expand plan explanation", collapsed.config.getOrNull(SemanticsActions.OnClick)?.label)
            val collapsedLayout = scene.planTextLayout(note)
            assertEquals(1, collapsedLayout.lineCount)
            assertEquals(1, collapsedLayout.layoutInput.maxLines)
            assertEquals(TextOverflow.Ellipsis, collapsedLayout.layoutInput.overflow)
            assertTrue(
                collapsedLayout.isLineEllipsized(0) || collapsedLayout.hasVisualOverflow ||
                    collapsedLayout.getLineEnd(0, visibleEnd = true) < note.length,
            )
            assertEquals(12.sp, collapsedLayout.layoutInput.style.fontSize)

            scene.click(note)
            scene.settle { scene.hasText(note) && scene.text(note).boundsInRoot.top >= heading.bottom }
            val expanded = scene.text(note)
            assertTrue(expanded.boundsInRoot.bottom < scene.text("First step").boundsInRoot.top)
            assertEquals("Collapse plan explanation", expanded.config.getOrNull(SemanticsActions.OnClick)?.label)
            val expandedLayout = scene.planTextLayout(note)
            assertTrue(expandedLayout.lineCount > 1)
            assertFalse(expandedLayout.hasVisualOverflow)
            assertEquals(note, expandedLayout.layoutInput.text.text)

            scene.click(note)
            scene.settle { scene.text(note).boundsInRoot.center.y in heading.top..heading.bottom }
            val recollapsed = scene.planTextLayout(note)
            assertEquals(1, recollapsed.lineCount)
            assertEquals(TextOverflow.Ellipsis, recollapsed.layoutInput.overflow)
            assertTrue(
                recollapsed.isLineEllipsized(0) || recollapsed.hasVisualOverflow ||
                    recollapsed.getLineEnd(0, visibleEnd = true) < note.length,
            )
        } finally { scene.close() }
    } }

    test("multiline Plan explanation stays below the heading and above its steps") { offscreenTest {
        val note = "Plan details\nSkipped: optional follow-up"
        val event = StablePlanUpdate("plan", arguments = UpdatePlanArgs(note, listOf(
            PlanItemArg("First step", StepStatus.Completed),
        )))
        val scene = OffscreenScene.create(width = 160) {
            BrowserTheme { HistoryPlanContent(event, rememberComposeHistoryContentRenderer()) }
        }
        try {
            scene.settle { scene.hasText(note) }
            val explanation = scene.text(note)
            assertTrue(scene.text("Update Plan").boundsInRoot.bottom < explanation.boundsInRoot.top)
            assertTrue(explanation.boundsInRoot.bottom < scene.text("First step").boundsInRoot.top)
            assertNull(explanation.config.getOrNull(SemanticsActions.OnClick))
            val layout = scene.planTextLayout(note)
            assertEquals(12.sp, layout.layoutInput.style.fontSize)
            assertEquals(note, layout.layoutInput.text.text)
            assertTrue(layout.lineCount >= 2)
            assertFalse(layout.hasVisualOverflow)
        } finally { scene.close() }
    } }

    test("failed Plan update shows one inline error and does not emphasize draft progress") { offscreenTest {
        val message = "Update rejected: the previous plan is still active."
        val explanation = "Draft explanation"
        val event = StablePlanUpdate("plan", arguments = UpdatePlanArgs(explanation, listOf(
            PlanItemArg("Draft step", StepStatus.InProgress),
        )), result = StablePlanUpdateResult.Failure(message))
        val scene = OffscreenScene.create {
            BrowserTheme { HistoryPlanContent(event, rememberComposeHistoryContentRenderer()) }
        }
        try {
            scene.settle { scene.hasText("Plan update failed") && scene.hasText(message) }
            assertTrue(scene.hasText("Unapplied"))
            assertFalse(scene.hasText("0/1"))
            val rows = listOf(message, "Not applied; previous plan unchanged.", explanation, "Draft step")
            assertEquals(rows, rows.sortedBy { scene.text(it).boundsInRoot.top })
            assertTrue(scene.text(message).boundsInRoot.top > scene.text("Plan update failed").boundsInRoot.bottom)
            assertNull(scene.text(explanation).config.getOrNull(SemanticsActions.OnClick))
            with(scene.planTextLayout(message).layoutInput.style) {
                assertEquals(14.sp, fontSize)
                assertEquals(21.sp, lineHeight)
            }
            assertEquals(FontWeight.Normal, scene.planTextLayout("Draft step").layoutInput.style.fontWeight)
            assertEquals(1, scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .count { it.text == message })
        } finally { scene.close() }
    } }

    for (pending in listOf(false, true)) {
        test("empty Plan is explicit rather than a missing body pending=$pending") { offscreenTest {
            val arguments = UpdatePlanArgs(plan = emptyList())
            val scene = OffscreenScene.create {
                BrowserTheme {
                    val renderer = rememberComposeHistoryContentRenderer()
                    if (pending) HistoryPlanContent(PendingPlanUpdate("plan", arguments = arguments), renderer)
                    else HistoryPlanContent(StablePlanUpdate("plan", arguments = arguments), renderer)
                }
            }
            try {
                scene.settle { scene.hasText("(no steps provided)") }
                assertTrue(scene.hasText(if (pending) "Updating Plan" else "Update Plan"))
                assertFalse(scene.hasText("0/0"))
            } finally { scene.close() }
        } }
    }

    for (width in listOf(160, 360)) for (scale in listOf(1f, 1.5f)) {
        for (exitCode in listOf<Int?>(0, 7, null)) {
            test("recorded spawn_terminal output wraps as monospace width=$width scale=$scale exit=$exitCode") { offscreenTest {
                val output = "  EXEC_路径\t" + "long output ".repeat(18) + "\n[output truncated]\n"
                val run = StableSpawnTerminal(
                    "recorded-spawn",
                    arguments = SpawnTerminalArguments("fixture-command", name = "Read recorded output", timeout = 1),
                    result = StableSpawnTerminalResult.Output(SpawnTerminalOutput(
                        "private-spawn-chunk", 0.5, exitCode = exitCode, originalTokenCount = 7, output = output,
                    )),
                )
                val scene = OffscreenScene.create(width = width, height = 3000) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                        val renderer = rememberComposeHistoryContentRenderer()
                        HistorySpawnTerminalContent(run, renderer)
                    }
                }
                try {
                    scene.settle { scene.hasDescription("History tool: Read recorded output") }
                    scene.clickDescription("History tool: Read recorded output")
                    scene.settle { scene.hasText(output) }
                    val results = mutableListOf<TextLayoutResult>()
                    assertTrue(assertNotNull(scene.text(output).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(results))
                    val runLayout = results.single()
                    assertEquals(FontFamily.Monospace, runLayout.layoutInput.style.fontFamily)
                    assertTrue(runLayout.lineCount > 2)
                    assertFalse(runLayout.hasVisualOverflow)
                    assertEquals(output, runLayout.layoutInput.text.text)
                    assertFalse(scene.hasText("private-spawn-chunk"))
                } finally { scene.close() }
            } }
        }
    }
    test("command disclosure preserves multiline input and output and omits private chunk identifiers") { offscreenTest {
        val command = "printf first\n  " + "x".repeat(180) + "\nlast"
        val output = "  output\n[output truncated]\n"
        val event = StableSpawnTerminal(
            "recorded",
            arguments = SpawnTerminalArguments(
                command, name = "Read multiline input", timeout = 10, workdir = "/repo", maxOutputTokens = 42,
            ),
            result = StableSpawnTerminalResult.Output(SpawnTerminalOutput("private-chunk", 0.0, exitCode = 0, originalTokenCount = 0, output = output)),
        )
        val scene = OffscreenScene.create { HistorySpawnTerminalContent(event, rememberComposeHistoryContentRenderer()) }
        try {
            scene.settle { scene.hasDescription("History tool: Read multiline input") }
            assertFalse(scene.hasText(command))
            assertFalse(scene.hasText(output))
            val before = scene.frame()
            scene.clickDescription("History tool: Read multiline input")
            scene.settle { scene.hasText(output) }
            assertTrue(scene.hasText(command))
            assertTrue(scene.hasText("spawn_terminal; cwd=/repo; timeout=10 seconds; max_output_tokens=42"))
            assertTrue(scene.hasText("output(exit_code=0; wall_time=0.0s; original_token_count=0):"))
            assertFalse(scene.hasText("private-chunk"))
            assertFalse(before.contentEquals(scene.frame()))
            scene.clickDescription("History tool: Read multiline input")
            scene.settle { !scene.hasText(output) }
        } finally { scene.close() }
    } }

    val outcomes = listOf(
        StableSpawnTerminalResult.Failure("No receipt") to "error: No receipt",
        StableSpawnTerminalResult.Output(SpawnTerminalOutput("private", 0.0, exitCode = 42, originalTokenCount = 7, output = "failed output")) to
            "output(exit_code=42; wall_time=0.0s; original_token_count=7):",
        StableSpawnTerminalResult.Output(SpawnTerminalOutput("private", 0.0, originalTokenCount = 0, output = "running output")) to
            "output(wall_time=0.0s; original_token_count=0):",
    )
    for ((index, entry) in outcomes.withIndex()) {
        test("recorded result status remains distinct and never invents an exit code branch=$index") { offscreenTest {
            val event = StableSpawnTerminal(
                "outcome-$index",
                arguments = SpawnTerminalArguments("tail -f build.log", name = "Follow build log", timeout = 0),
                result = entry.first,
            )
            var observedStatus: String? = null
            val scene = OffscreenScene.create {
                val graphical = rememberComposeHistoryContentRenderer()
                val renderer = object : HistoryContentRenderer by graphical {
                    @Composable override fun Tool(
                        summary: String, rawName: String?, status: String, expansionKey: Any,
                        detailStyle: HistoryTextStyle, expandedSummary: String?,
                        content: @Composable (HistoryToolDetails) -> Unit,
                    ) {
                        observedStatus = status
                        graphical.Tool(summary, rawName, status, expansionKey, detailStyle, expandedSummary, content)
                    }
                }
                HistorySpawnTerminalContent(event, renderer)
            }
            try {
                scene.settle { scene.hasDescription("History tool: Follow build log") }
                scene.clickDescription("History tool: Follow build log")
                scene.settle { scene.hasText(entry.second) }
                assertEquals(if (index < 2) "failed" else "completed", observedStatus)
                assertTrue(scene.hasText("spawn_terminal; timeout=0 seconds"))
                if (index == 2) assertFalse(scene.hasText("output(exit_code=0; wall_time=0.0s; original_token_count=0):"))
                scene.frame()
            } finally { scene.close() }
        } }
    }

    test("empty output is still rendered while chunk metadata remains private") { offscreenTest {
        val event = StableSpawnTerminal(
            "empty-output",
            arguments = SpawnTerminalArguments("sleep 5", name = "Wait quietly", timeout = 0, notifyOnExit = false, maxOutputTokens = 42),
            result = StableSpawnTerminalResult.Output(SpawnTerminalOutput("private-chunk", 0.0, originalTokenCount = 0, output = "")),
        )
        val values = mutableListOf<String>()
        val scene = OffscreenScene.create {
            val graphical = rememberComposeHistoryContentRenderer()
            val renderer = object : HistoryContentRenderer by graphical {
                @Composable override fun Tool(
                    summary: String, rawName: String?, status: String, expansionKey: Any,
                    detailStyle: HistoryTextStyle, expandedSummary: String?,
                    content: @Composable (HistoryToolDetails) -> Unit,
                ) {
                    graphical.Tool(summary, rawName, status, expansionKey, detailStyle, expandedSummary) { details ->
                        content(object : HistoryToolDetails by details {
                            @Composable override fun Text(value: String, style: HistoryTextStyle) {
                                values += value
                                details.Text(value, style)
                            }
                            @Composable override fun RecordedOutput(value: String, style: HistoryTextStyle) {
                                values += value
                                details.RecordedOutput(value, style)
                            }
                        })
                    }
                }
            }
            HistorySpawnTerminalContent(event, renderer)
        }
        try {
            scene.settle { scene.hasDescription("History tool: Wait quietly") }
            scene.clickDescription("History tool: Wait quietly")
            scene.settle { scene.hasText("spawn_terminal; timeout=0 seconds; notify_on_exit=false; max_output_tokens=42") }
            assertTrue("" in values)
            assertFalse(scene.hasText("private-chunk"))
            scene.frame()
        } finally { scene.close() }
    } }
}

private fun OffscreenScene.planTextLayout(value: String): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    val action = assertNotNull(text(value).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)
    assertTrue(action(layouts))
    return layouts.single()
}
