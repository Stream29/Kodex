package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryContentRenderer
import io.github.stream29.kodex.cli.history.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.spawnterminal.*
import kotlin.test.*
import kotlin.time.Duration.Companion.microseconds

val offscreenHistoryToolsTest by testSuite {
    for (width in listOf(160, 360)) for (scale in listOf(1f, 1.5f)) {
        test("Plan status columns stay aligned and compact width=$width scale=$scale") { offscreenTest {
            val longStep = "Multi-line plan " + "Unicode 步骤 ".repeat(3)
            val event = StablePlanUpdate("plan", arguments = UpdatePlanArgs(null, listOf(
                PlanItemArg("FIRST_PLAN_STEP", StepStatus.Completed),
                PlanItemArg(longStep, StepStatus.InProgress),
                PlanItemArg("FINAL_PLAN_STEP", StepStatus.Pending),
            )))
            val scene = OffscreenScene.create(width = width, height = 2000) {
                CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                    HistoryPlanContent(event, rememberComposeHistoryContentRenderer())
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
                assertEquals(first.bottom, middle.top)
                assertEquals(middle.bottom, last.top)
                assertTrue(scene.hasText("x"))
                assertTrue(scene.hasText(">"))
                assertFalse(scene.hasText("[x]"))
                val statuses = scene.nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.StateDescription) }
                assertEquals(listOf("Completed", "In progress", "Pending"),
                    statuses.filter { it in listOf("Completed", "In progress", "Pending") })
                fun layout(value: String): TextLayoutResult {
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(assertNotNull(scene.text(value).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
                    return layouts.single()
                }
                val middleLayout = layout(longStep)
                assertTrue(middleLayout.lineCount > 1)
                assertFalse(middleLayout.hasVisualOverflow)
            } finally { scene.close() }
        } }
    }
    test("shared Plan shows ordered read-only steps and status semantics with elapsed time") { offscreenTest {
        val event = StablePlanUpdate("plan", arguments = UpdatePlanArgs("  Explanation  ", listOf(
            PlanItemArg("First", StepStatus.Completed), PlanItemArg("Second", StepStatus.InProgress), PlanItemArg("Third", StepStatus.Pending),
        )))
        val scene = OffscreenScene.create { HistoryPlanContent(event, rememberComposeHistoryContentRenderer(1_500.microseconds)) }
        try {
            scene.settle { scene.hasText("Update Plan") && scene.hasText(" +2ms") }
            val rows = listOf("Explanation", "First", "Second", "Third")
            assertTrue(rows.all(scene::hasText))
            assertTrue(scene.text("Explanation").boundsInRoot.left > scene.text("Update Plan").boundsInRoot.left)
            assertEquals(rows, rows.sortedBy { scene.text(it).boundsInWindow.top })
            val statuses = scene.nodes().filter {
                it.config.getOrNull(SemanticsProperties.StateDescription) in listOf("Completed", "In progress", "Pending")
            }
            assertEquals(listOf("Completed", "In progress", "Pending"),
                statuses.map { it.config.getOrNull(SemanticsProperties.StateDescription) })
            assertTrue(statuses.all { it.config.getOrNull(SemanticsActions.OnClick) == null })
            assertFalse(scene.hasText("    [x] First"))
            assertFalse(scene.hasText("Plan updated"))
            scene.frame()
        } finally { scene.close() }
    } }

    for (pending in listOf(false, true)) {
        test("empty Plan is explicit rather than a missing body pending=$pending") { offscreenTest {
            val arguments = UpdatePlanArgs(plan = emptyList())
            val scene = OffscreenScene.create {
                val renderer = rememberComposeHistoryContentRenderer()
                if (pending) HistoryPlanContent(PendingPlanUpdate("plan", arguments = arguments), renderer)
                else HistoryPlanContent(StablePlanUpdate("plan", arguments = arguments), renderer)
            }
            try {
                scene.settle { scene.hasText("(no steps provided)") }
                assertTrue(scene.hasText(if (pending) "Updating Plan" else "Update Plan"))
                scene.frame()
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
