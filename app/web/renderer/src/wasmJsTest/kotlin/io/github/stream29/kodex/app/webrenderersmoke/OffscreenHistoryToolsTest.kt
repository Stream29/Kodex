package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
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
    test("Plan status columns stay aligned and wrap cleanly at narrow enlarged scale") { offscreenTest {
        val longStep = "核对 app/web/renderer/src/wasmJsMain/kotlin/HistoryContentRenderer.kt " +
            "并确认长路径和中文步骤能够自然折行"
        val event = StablePlanUpdate("plan", arguments = UpdatePlanArgs(null, listOf(
            PlanItemArg("FIRST_PLAN_STEP", StepStatus.Completed),
            PlanItemArg(longStep, StepStatus.InProgress),
            PlanItemArg("FINAL_PLAN_STEP", StepStatus.Pending),
        )))
        val scene = OffscreenScene.create(width = 160, height = 2000) {
            BrowserTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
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
            assertTrue(listOf(first, middle, last).all { it.right <= 160 })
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
            val longLayout = scene.textLayout(longStep)
            assertTrue(longLayout.lineCount > 1)
            assertFalse(longLayout.hasVisualOverflow)
        } finally { scene.close() }
    } }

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
                assertEquals("tnum", scene.textLayout(label).layoutInput.style.fontFeatureSettings)
            }
            scene.assertNoHistoryMiddleDot()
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
            val collapsedLayout = scene.textLayout(note)
            assertEquals(1, collapsedLayout.lineCount)
            assertEquals(1, collapsedLayout.layoutInput.maxLines)
            assertEquals(TextOverflow.Ellipsis, collapsedLayout.layoutInput.overflow)
            assertTrue(
                collapsedLayout.isLineEllipsized(0) || collapsedLayout.hasVisualOverflow ||
                    collapsedLayout.getLineEnd(0, visibleEnd = true) < note.length,
            )

            scene.click(note)
            scene.settle { scene.hasText(note) && scene.text(note).boundsInRoot.top >= heading.bottom }
            val expanded = scene.text(note)
            assertTrue(expanded.boundsInRoot.bottom < scene.text("First step").boundsInRoot.top)
            assertEquals("Collapse plan explanation", expanded.config.getOrNull(SemanticsActions.OnClick)?.label)
            val expandedLayout = scene.textLayout(note)
            assertTrue(expandedLayout.lineCount > 1)
            assertFalse(expandedLayout.hasVisualOverflow)
            assertEquals(note, expandedLayout.layoutInput.text.text)

            scene.click(note)
            scene.settle { scene.text(note).boundsInRoot.center.y in heading.top..heading.bottom }
            val recollapsed = scene.textLayout(note)
            assertEquals(1, recollapsed.lineCount)
            assertEquals(TextOverflow.Ellipsis, recollapsed.layoutInput.overflow)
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
            val layout = scene.textLayout(note)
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
            assertEquals(
                1,
                scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.count { it.text == message },
            )
        } finally { scene.close() }
    } }

    test("empty Plan is explicit rather than a missing body for pending and stable entries") { offscreenTest {
        val arguments = UpdatePlanArgs(plan = emptyList())
        val scene = OffscreenScene.create {
            BrowserTheme {
                Column {
                    val renderer = rememberComposeHistoryContentRenderer()
                    HistoryPlanContent(PendingPlanUpdate("plan-pending", arguments = arguments), renderer)
                    HistoryPlanContent(StablePlanUpdate("plan-stable", arguments = arguments), renderer)
                }
            }
        }
        try {
            scene.settle { scene.hasText("Updating Plan") && scene.hasText("Update Plan") }
            assertEquals(
                2,
                scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.count { it.text == "(no steps provided)" },
            )
            assertFalse(scene.hasText("0/0"))
        } finally { scene.close() }
    } }

    test("recorded spawn_terminal output wraps as monospace at narrow enlarged scale") { offscreenTest {
        val output = "  EXEC_路径\t" + "long output ".repeat(18) + "\n[output truncated]\n"
        val run = StableSpawnTerminal(
            "recorded-spawn",
            arguments = SpawnTerminalArguments("fixture-command", name = "Read recorded output", timeout = 1),
            result = StableSpawnTerminalResult.Output(SpawnTerminalOutput(
                "private-spawn-chunk", 0.5, exitCode = 7, originalTokenCount = 7, output = output,
            )),
        )
        val scene = OffscreenScene.create(width = 160, height = 3000) {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                HistorySpawnTerminalContent(run, rememberComposeHistoryContentRenderer())
            }
        }
        try {
            scene.settle { scene.hasDescription("History tool: Read recorded output") }
            scene.clickDescription("History tool: Read recorded output")
            scene.settle { scene.hasText(output) }
            val runLayout = scene.textLayout(output)
            assertEquals(FontFamily.Monospace, runLayout.layoutInput.style.fontFamily)
            assertTrue(runLayout.lineCount > 2)
            assertFalse(runLayout.hasVisualOverflow)
            assertEquals(output, runLayout.layoutInput.text.text)
            assertFalse(scene.hasText("private-spawn-chunk"))
        } finally { scene.close() }
    } }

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

    test("recorded spawn_terminal outcomes keep distinct status, omit invented exit code, and emit empty output") { offscreenTest {
        val entries = listOf(
            Triple(
                "Follow failed",
                StableSpawnTerminal(
                    "outcome-fail",
                    arguments = SpawnTerminalArguments("tail -f build.log", name = "Follow failed", timeout = 0),
                    result = StableSpawnTerminalResult.Failure("No receipt"),
                ),
                "error: No receipt",
            ),
            Triple(
                "Follow nonzero",
                StableSpawnTerminal(
                    "outcome-exit",
                    arguments = SpawnTerminalArguments("tail -f build.log", name = "Follow nonzero", timeout = 0),
                    result = StableSpawnTerminalResult.Output(SpawnTerminalOutput("private-1", 0.0, exitCode = 42, originalTokenCount = 7, output = "failed output")),
                ),
                "output(exit_code=42; wall_time=0.0s; original_token_count=7):",
            ),
            Triple(
                "Follow quiet",
                StableSpawnTerminal(
                    "outcome-quiet",
                    arguments = SpawnTerminalArguments("sleep 5", name = "Follow quiet", timeout = 0, notifyOnExit = false, maxOutputTokens = 42),
                    result = StableSpawnTerminalResult.Output(SpawnTerminalOutput("private-chunk", 0.0, originalTokenCount = 0, output = "")),
                ),
                "output(wall_time=0.0s; original_token_count=0):",
            ),
        )
        val observedStatuses = mutableMapOf<String, String>()
        val emittedValues = mutableListOf<String>()
        val scene = OffscreenScene.create(height = 1400) {
            val graphical = rememberComposeHistoryContentRenderer()
            val renderer = object : HistoryContentRenderer by graphical {
                @Composable override fun Tool(
                    summary: String, rawName: String?, status: String, expansionKey: Any,
                    detailStyle: HistoryTextStyle, expandedSummary: String?,
                    content: @Composable (HistoryToolDetails) -> Unit,
                ) {
                    observedStatuses[summary] = status
                    graphical.Tool(summary, rawName, status, expansionKey, detailStyle, expandedSummary) { details ->
                        content(object : HistoryToolDetails by details {
                            @Composable override fun Text(value: String, style: HistoryTextStyle) {
                                emittedValues += value
                                details.Text(value, style)
                            }
                            @Composable override fun RecordedOutput(value: String, style: HistoryTextStyle) {
                                emittedValues += value
                                details.RecordedOutput(value, style)
                            }
                        })
                    }
                }
            }
            Column {
                entries.forEach { (_, event, _) -> HistorySpawnTerminalContent(event, renderer) }
            }
        }
        try {
            scene.settle { entries.all { (name, _, _) -> scene.hasDescription("History tool: $name") } }
            for ((name, _, expected) in entries) {
                val description = "History tool: $name"
                scene.clickDescription(description)
                scene.settle { scene.hasText(expected) }
                if (name == "Follow quiet") {
                    assertTrue(scene.hasText("spawn_terminal; timeout=0 seconds; notify_on_exit=false; max_output_tokens=42"))
                    assertFalse(scene.hasText("output(exit_code=0; wall_time=0.0s; original_token_count=0):"))
                    assertTrue("" in emittedValues)
                }
                scene.clickDescription(description)
                scene.settle { !scene.hasText(expected) }
            }
            assertEquals("failed", observedStatuses["Follow failed"])
            assertEquals("failed", observedStatuses["Follow nonzero"])
            assertEquals("completed", observedStatuses["Follow quiet"])
            assertFalse(scene.hasText("private-chunk"))
        } finally { scene.close() }
    } }
}
