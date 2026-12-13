package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.*
import io.github.stream29.kodex.app.ui.UiTheme
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryContentRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryItemRenderer
import io.github.stream29.kodex.cli.history.*
import io.github.stream29.kodex.cli.patch.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.readmedia.*
import io.github.stream29.kodex.tool.spawnterminal.*
import io.github.stream29.kodex.utils.applypatch.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val emptyHistoryArguments = JsonObject(emptyMap())

val offscreenHistoryEventsTest by testSuite {
    test("generic JSON details use monospace and wrap on narrow width") { offscreenTest {
        val arguments = JsonObject(mapOf("query" to JsonPrimitive("Unicode 漢字 " + "detail ".repeat(30))))
        val result = JsonArray(listOf(JsonPrimitive(42), JsonPrimitive(false)))
        val event = StableFallbackJsonTool("generic-json", name = "external", arguments = arguments, result = result)
        val scene = OffscreenScene.create(width = 180, height = 1800) {
            HistoryEventContent(event, rememberComposeHistoryContentRenderer())
        }
        try {
            scene.settle { scene.hasDescription("History tool: external") }
            scene.clickDescription("History tool: external")
            scene.settle { scene.hasText("Arguments") && scene.hasText("Result") }
            scene.click("Arguments")
            scene.settle { scene.hasText(arguments.toString()) }
            scene.click("Result")
            scene.settle { scene.hasText(result.toString()) }
            assertFalse(scene.hasText("Arguments: $arguments"))
            assertFalse(scene.hasText("Result: $result"))
            for (text in listOf(arguments.toString(), result.toString())) {
                val layout = scene.textLayout(text)
                assertEquals(FontFamily.Monospace, layout.layoutInput.style.fontFamily)
                assertEquals(text, layout.layoutInput.text.text)
                assertFalse(layout.hasVisualOverflow)
                if (text == arguments.toString()) assertTrue(layout.lineCount > 1)
            }
        } finally { scene.close() }
    } }

    test("history headings expand nested tool sections and render turn markers inside buttons") { offscreenTest {
        val scene = OffscreenScene.create(width = 360, height = 1600) {
            UiTheme {
                Column {
                    val renderer = rememberComposeHistoryContentRenderer()
                    renderer.Heading("Outside heading", HistoryTextStyle.Bold)
                    renderer.Tool("Tool heading", "inspect", "succeeded", "tool", HistoryTextStyle.Normal, null) {
                        it.Section("Section heading") { it.Text("Section body", HistoryTextStyle.Normal) }
                    }
                    TextButton(onClick = {}) {
                        rememberComposeHistoryItemRenderer().TurnMarker(2.seconds)
                    }
                }
            }
        }
        try {
            scene.settle { scene.hasText("Outside heading") && scene.hasText("Worked for 2s") }
            assertFalse(scene.hasText("Section heading"))
            scene.clickDescription("History tool: Tool heading")
            scene.settle { scene.hasText("Section heading") }
            assertFalse(scene.hasText("Section body"))
            scene.click("Section heading")
            scene.settle { scene.hasText("Section body") }
            assertTrue(scene.text("Section body").boundsInRoot.top >= scene.text("Section heading").boundsInRoot.bottom)
        } finally { scene.close() }
    } }

    test("empty server tool search retains failed status and arbitrary input") { offscreenTest {
        val event = StableServerToolSearch(
            ResponseItem.ServerToolSearchCall(arguments = Json.parseToJsonElement("""[1,{"flag":false}]""")),
            ResponseItem.ServerToolSearchOutput(status = "failed", tools = emptyList()),
        )
        val summary = "Failed to search available tools"
        val scene = OffscreenScene.create(width = 360) {
            HistoryEventContent(event, rememberComposeHistoryContentRenderer())
        }
        try {
            scene.settle { scene.hasDescription("History tool: $summary") }
            scene.clickDescription("History tool: $summary")
            scene.settle { scene.hasText("""server_tool_search; arguments=[1,{"flag":false}]""") }
            val tool = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History tool: $summary") == true
            }
            assertEquals("failed; Expanded", tool.config.getOrNull(SemanticsProperties.StateDescription))
            assertFalse(scene.hasText("Result"))
            assertFalse(scene.hasText("error"))
        } finally { scene.close() }
    } }

    test("server tool search wraps recorded namespace definition at narrow enlarged scale") { offscreenTest {
        val description = "服務 Unicode " + "long-definition ".repeat(24)
        val tools = Json.decodeFromString<List<LoadableToolSpec>>(
            """[{"type":"namespace","name":"cloud","description":"$description","tools":[
                 {"type":"function","name":"first","description":"recorded",
                  "parameters":{"type":"object","properties":{}}},
                 {"type":"function","name":"second","description":"also recorded",
                  "parameters":{"type":"object","properties":{}}}
               ]},{"type":"function","name":"independent","description":"other",
                  "parameters":{"type":"object","properties":{}}}]""",
        )
        val expected = Json { prettyPrint = true; encodeDefaults = true }
            .encodeToString(LoadableToolSpec.serializer(), tools.first())
        val event = StableServerToolSearch(
            ResponseItem.ServerToolSearchCall(arguments = Json.parseToJsonElement("""{"query":"needle","nested":{"flag":false}}""")),
            ResponseItem.ServerToolSearchOutput(status = "completed", tools = tools),
        )
        val scene = OffscreenScene.create(width = 180, height = 3000) {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                HistoryEventContent(event, rememberComposeHistoryContentRenderer())
            }
        }
        try {
            scene.settle { scene.hasDescription("History tool: Search available tools") }
            scene.key(Key.Tab)
            scene.key(Key.Enter)
            scene.settle { scene.hasText("cloud.first") && scene.hasText("cloud.second") }
            assertTrue(scene.hasText("""server_tool_search; query="needle"; nested={"flag":false}"""))
            assertFalse(scene.hasText(expected))
            scene.click("cloud.first")
            scene.settle { scene.hasText(expected) }
            val layout = scene.textLayout(expected)
            assertEquals(expected, layout.layoutInput.text.text)
            assertEquals(FontFamily.Monospace, layout.layoutInput.style.fontFamily)
            assertTrue(layout.layoutInput.softWrap)
            assertTrue(layout.lineCount > expected.lines().size)
            scene.click("cloud.first")
            scene.settle { !scene.hasText(expected) }
            scene.click("cloud.second")
            scene.settle { scene.hasText(expected) }
        } finally { scene.close() }
    } }

    test("invalid tool calls preserve flat internal rows and nested external disclosures") { offscreenTest {
        val message = "  External failure [preserve]\n  second line  "
        val raw = "  RAW [arguments]\n  trailing  "
        val internal = PendingInvalidToolCall(
            "pending-internal",
            invocation = PendingInvalidToolInvocation.Function("exec_command", arguments = "{BROKEN"),
            message = message,
        )
        val external = StableInvalidToolCall(
            "stable-external",
            invocation = InvalidToolInvocation.Function("external_function", arguments = raw),
            message = message,
        )
        val scene = OffscreenScene.create(width = 360, height = 1600) {
            Column {
                val renderer = rememberComposeHistoryContentRenderer()
                HistoryEventContent(internal, renderer)
                HistoryEventContent(external, renderer)
            }
        }
        try {
            scene.settle {
                scene.hasDescription("History tool: Run a command") &&
                    scene.hasDescription("History tool: Model emitted an invalid tool call")
            }
            scene.clickDescription("History tool: Run a command")
            scene.settle { scene.hasText("error: $message") && scene.hasText("arguments: {BROKEN") }
            assertFalse(scene.hasText("Invocation"))
            assertFalse(scene.hasText("Error"))

            scene.clickDescription("History tool: Model emitted an invalid tool call")
            scene.settle { scene.hasText("Invocation") && scene.hasText("Error") }
            assertFalse(scene.hasText("Error: $message"))
            scene.click("Invocation")
            scene.click("Error")
            scene.settle { scene.hasText("Arguments: $raw") && scene.hasText("Error: $message") }
            assertEquals("Error: $message", scene.textLayout("Error: $message").layoutInput.text.text)
        } finally { scene.close() }
    } }

    test("tool text disclosure aligns at narrow enlarged scale without changing semantics") { offscreenTest {
        val title = "Long tool title with spaces " + "detail ".repeat(12)
        val scene = OffscreenScene.create(width = 160) {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                val renderer = rememberComposeHistoryContentRenderer()
                renderer.Tool(title, "fixture_tool", "failed", "tool-mark", HistoryTextStyle.Normal, null) { details ->
                    details.Section("Arguments") { details.Text("Full private fixture details", HistoryTextStyle.Normal) }
                }
            }
        }
        fun marks(state: String) = scene.nodes().filter {
            it.config.getOrNull(SemanticsProperties.TestTag) == "history-tool-disclosure-$state"
        }
        fun tool() = scene.nodes().first {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History tool: $title") == true
        }
        try {
            scene.settle { scene.hasDescription("History tool: $title") }
            assertEquals(1, marks("Collapsed").size, "Collapsed tool must have a text mark")
            assertEquals("failed; Collapsed", tool().config.getOrNull(SemanticsProperties.StateDescription))
            assertFalse(scene.hasText("> $title"))
            val mark = marks("Collapsed").single().boundsInRoot
            val heading = scene.text(title).boundsInRoot
            assertTrue(mark.width > 0f && mark.right <= heading.left)
            assertTrue(abs(mark.top - heading.top) <= 1f)
            val collapsedLayout = scene.textLayout(title)
            assertEquals(1, collapsedLayout.lineCount)
            assertEquals(TextOverflow.Ellipsis, collapsedLayout.layoutInput.overflow)
            assertTrue(collapsedLayout.hasVisualOverflow)
            assertTrue(collapsedLayout.getLineEnd(0, visibleEnd = true) < title.length)
            scene.key(Key.Tab)
            scene.settle { tool().config.getOrNull(SemanticsProperties.Focused) == true }
            scene.key(Key.Enter)
            scene.settle { marks("Expanded").size == 1 && scene.hasText("Arguments") }
            assertEquals("failed; Expanded", tool().config.getOrNull(SemanticsProperties.StateDescription))
            assertEquals(1, marks("Collapsed").size)
            val expandedLayout = scene.textLayout(title)
            assertTrue(expandedLayout.lineCount > 1)
            assertEquals(expandedLayout.getLineLeft(0), expandedLayout.getLineLeft(1))
            scene.click("Arguments")
            scene.settle { marks("Expanded").size == 2 && scene.hasText("Full private fixture details") }
        } finally { scene.close() }
    } }

    test("compact tool disclosure preserves full content and exposes status without duplicate visible text") { offscreenTest {
        val scene = OffscreenScene.create(width = 480) {
            val renderer = rememberComposeHistoryContentRenderer()
            renderer.Tool("Compact tool", null, "failed", "density", HistoryTextStyle.Normal, null) {
                renderer.Text("Complete recorded detail", HistoryTextStyle.Normal)
            }
            TextButton({}, Modifier.fillMaxWidth()) { Text("Baseline") }
        }
        try {
            scene.settle { scene.hasDescription("History tool: Compact tool") && scene.hasText("Baseline") }
            fun tool() = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History tool: Compact tool") == true
            }
            val baseline = scene.nodes().first {
                it.config.getOrNull(SemanticsActions.OnClick) != null &&
                    it.children.any { child -> child.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Baseline" } == true }
            }
            assertTrue(tool().boundsInRoot.height < baseline.boundsInRoot.height)
            assertEquals("failed; Collapsed", tool().config.getOrNull(SemanticsProperties.StateDescription))
            scene.clickDescription("History tool: Compact tool")
            scene.settle { scene.hasText("Complete recorded detail") }
            assertEquals("failed; Expanded", tool().config.getOrNull(SemanticsProperties.StateDescription))
            assertFalse(scene.hasText("failed"))
        } finally { scene.close() }
    } }

    test("pending tool dispatches expand lazily and show spawn_terminal deadline without extra headers") { offscreenTest {
        val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val began = Instant.fromEpochSeconds(10)
        val deadline = began + 7.seconds
        val cases = listOf(
            Triple(
                PendingAcpToolCall("function", title = "Running external", kind = "external", rawInput = JsonPrimitive("input")),
                "Running external",
                "Input",
            ),
            Triple(
                PendingSpawnTerminalAwait(
                    "spawn", arguments = SpawnTerminalArguments("printf done", "Run fixture", timeout = 7),
                    terminalId = terminal, startedAt = began, timeoutAt = deadline,
                ),
                "Run fixture",
                "spawn_terminal; timeout=7 seconds",
            ),
            Triple(
                PendingReadMedia("media", arguments = ReadMediaToolArguments("/image.png")),
                "Reading media: /image.png",
                "read_media",
            ),
            Triple(
                PendingAwait(
                    "await",
                    arguments = AwaitEventArguments(message = "等待作业完成 🧪", timeoutSeconds = 3),
                    timeoutAt = Instant.fromEpochMilliseconds(3000),
                ),
                "等待作业完成 🧪",
                "await_event",
            ),
            Triple(
                PendingServerToolSearch(ResponseItem.ServerToolSearchCall(arguments = emptyHistoryArguments)),
                "Searching cloud tools",
                "server_tool_search",
            ),
        )
        val scene = OffscreenScene.create(width = 640, height = 1600) {
            Column {
                val renderer = rememberComposeHistoryContentRenderer()
                cases.forEach { (event, _, _) -> HistoryEventContent(event, renderer) }
            }
        }
        try {
            scene.settle { cases.all { (_, title, _) -> scene.hasDescription("History tool: $title") } }
            val spawnToggle = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History tool: Run fixture") == true
            }
            assertEquals("running; Collapsed", spawnToggle.config.getOrNull(SemanticsProperties.StateDescription))
            for ((event, title, expectedDetail) in cases) {
                val description = "History tool: $title"
                assertFalse(scene.hasText(expectedDetail))
                scene.clickDescription(description)
                scene.settle { scene.hasText(expectedDetail) }
                if (event is PendingSpawnTerminalAwait) {
                    assertTrue(scene.hasText("printf done"))
                    assertTrue(scene.hasText("terminal_id: ${terminal.value}"))
                    assertTrue(scene.containsHistoryText("deadline:"))
                    assertFalse(scene.hasText("Tool: spawn_terminal"))
                    assertFalse(scene.hasText("Process"))
                    assertFalse(scene.hasText("Deadline"))
                    assertFalse(scene.containsHistoryText("notify_on_exit"))
                }
                if (event is PendingAwait) {
                    assertTrue(scene.hasText("timeout: 3 seconds"))
                    assertFalse(scene.containsHistoryText("events:"))
                    assertFalse(scene.hasText("Tool: await_event"))
                }
                scene.clickDescription(description)
                scene.settle { !scene.hasText(expectedDetail) }
            }
        } finally { scene.close() }
    } }

    test("recorded built-in tools and JSON fallback expand specific fields and redact inline media") { offscreenTest {
        val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val builtIns = listOf(
            Triple<AgentCommit, String, String>(
                StableImageGenerationCall(ResponseItem.ImageGenerationCall(
                    status = "completed", result = "BASE64SECRET", revisedPrompt = "revised prompt",
                )),
                "Generate image",
                "revised_prompt: revised prompt",
            ),
            Triple(
                StableWebSearchCall(ResponseItem.WebSearchCall(action = WebSearchAction.Search("first", listOf("second", "third")))),
                "Search first",
                "hosted_web_search",
            ),
            Triple(
                StableAwait("await", arguments = AwaitEventArguments(message = "Wait for fixture exit", timeoutSeconds = 7),
                    result = StableAwaitEventResult.Output(AwaitEventOutput(Instant.fromEpochMilliseconds(0)))),
                "Wait for fixture exit",
                "timestamp: 1970-01-01T00:00:00Z",
            ),
            Triple(
                AgentCommitType.ToolAwaitEvent.decodePayloadJson(
                    """{"type":"await_event_tool_event","call_id":"migrated","arguments":{"name":"Wait for events","events":[{"type":"user_message"},{"type":"ask_user_answered"},{"type":"schedule_triggered"}]},"result":{"type":"output","value":{"timestamp":"1970-01-01T00:00:00Z"}}}""",
                ),
                "Wait for events",
                "events: User message\nAsk user answered\nSchedule triggered",
            ),
            Triple(
                StableAwait("await-failed", arguments = AwaitEventArguments(message = "Wait for failed exit", timeoutSeconds = 7),
                    result = StableAwaitEventResult.Failure("fixture wait failed")),
                "Wait for failed exit",
                "error: fixture wait failed",
            ),
            Triple(
                StableFallbackJsonTool("utility", name = "get_context_remaining", arguments = emptyHistoryArguments,
                    result = JsonPrimitive("Original returned sentence."), success = true),
                "Check remaining context",
                "Original returned sentence.",
            ),
            Triple(
                StableReadMedia("media", arguments = ReadMediaToolArguments("/image.png", MediaDetail.Original),
                    result = StableReadMediaResult.Success(ReadMediaToolOutput("data:image/png;base64,SECRET", MediaDetail.High))),
                "Read media: /image.png",
                "output_detail: high",
            ),
            Triple(
                StableSpawnTerminal(
                    "spawn",
                    arguments = SpawnTerminalArguments("printf done", "Run fixture", timeout = 7, notifyOnExit = false),
                    result = StableSpawnTerminalResult.Output(
                        SpawnTerminalOutput("fixture", 1.0, 0, 1, "Recorded output", terminal, TerminalExecutionStatus.Exited),
                    ),
                ),
                "Run fixture",
                "Recorded output",
            ),
        )
        val jsonFallback = StableFallbackJsonTool(
            "json", name = "external", arguments = emptyHistoryArguments,
            result = Json.parseToJsonElement("""{"nested":{"image_url":"data:image/png;base64,SECRET"}}"""),
        )
        val scene = OffscreenScene.create(width = 640, height = 1800) {
            Column {
                val renderer = rememberComposeHistoryContentRenderer()
                builtIns.forEach { (event, _, _) -> HistoryEventContent(event, renderer) }
                HistoryEventContent(jsonFallback, renderer)
            }
        }
        try {
            scene.settle {
                builtIns.all { (_, title, _) -> scene.hasDescription("History tool: $title") } &&
                    scene.hasDescription("History tool: external")
            }
            for ((event, title, expected) in builtIns) {
                val description = "History tool: $title"
                scene.clickDescription(description)
                scene.settle { scene.hasText(expected) }
                assertFalse(scene.containsHistoryText("BASE64SECRET"))
                assertFalse(scene.containsHistoryText("data:image/png;base64,SECRET"))
                assertFalse(scene.hasText("Arguments"))
                if (event is StableAwait && event.arguments.timeoutSeconds != null) {
                    assertTrue(scene.hasText("timeout: 7 seconds"))
                    assertFalse(scene.containsHistoryText("events:"))
                }
                if (event is StableWebSearchCall) {
                    assertTrue(scene.hasText("Search first\nSearch second\nSearch third"))
                    assertFalse(scene.hasText("output"))
                }
                if (event is StableSpawnTerminal) {
                    assertTrue(scene.hasText("spawn_terminal; timeout=7 seconds; notify_on_exit=false"))
                    assertTrue(scene.hasText("printf done"))
                    assertTrue(scene.containsHistoryText("terminal_id=${terminal.value}; exit_code=0"))
                    assertFalse(scene.containsHistoryText("status=exited"))
                    assertFalse(scene.hasText("Process"))
                }
                scene.clickDescription(description)
                scene.settle { !scene.hasText(expected) }
            }

            scene.clickDescription("History tool: external")
            scene.settle { scene.hasText("Result") }
            assertFalse(scene.hasText("[structured data with inline media]"))
            scene.click("Result")
            scene.settle { scene.hasText("[structured data with inline media]") }
            assertFalse(scene.hasText("Result: [structured data with inline media]"))
            assertFalse(scene.containsHistoryText("SECRET"))
        } finally { scene.close() }
    } }

    test("patch diff and long Unicode path wrap as monospace without changing text at narrow enlarged scale") { offscreenTest {
        val path = "目录/" + "long-path/".repeat(20) + "漢字-café.txt"
        val raw = "  前缀 café " + "columns ".repeat(20)
        val diff = Patch(
            "",
            listOf(UpdateFileHunk(path, chunks = listOf(
                UpdateFileChunk(oldLines = listOf("old α"), newLines = listOf(raw)),
            ))),
            workdir = "/workspace/目录",
            environmentId = "环境",
        )
        val stable = StablePatch(
            "styles",
            diff = diff,
            result = StablePatchToolExecutionResult.Failure("context 不匹配"),
        )
        val presentation = stable.toStablePatchPresentation()
        var monoFamily: FontFamily? = null
        val scene = OffscreenScene.create(width = 180, height = 2400) {
            UiTheme {
                monoFamily = browserMonospaceFontFamily()
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        HistoryEventContent(stable, rememberComposeHistoryContentRenderer())
                    }
                }
            }
        }
        try {
            scene.settle { scene.hasDescription("History tool: ${presentation.header}") }
            scene.clickDescription("History tool: ${presentation.header}")
            scene.settle { scene.hasText("apply_patch") && scene.hasText("+ $raw") }
            for (line in presentation.lines) {
                val layout = scene.textLayout(line.text)
                assertEquals(line.text, layout.layoutInput.text.text)
                assertTrue(layout.layoutInput.softWrap)
                assertFalse(layout.hasVisualOverflow)
                if (line.kind in listOf(
                        PatchPresentationLineKind.File,
                        PatchPresentationLineKind.Context,
                        PatchPresentationLineKind.Addition,
                        PatchPresentationLineKind.Removal,
                    )
                ) {
                    assertEquals(monoFamily, layout.layoutInput.style.fontFamily)
                }
            }
            assertTrue(scene.textLayout("M $path").lineCount > 1, "Long path must wrap")
            assertTrue(scene.textLayout("+ $raw").lineCount > 1, "Long diff line must wrap")
        } finally { scene.close() }
    } }

    test("patch keeps a bounded first page and explicit show-more retains original line order") { offscreenTest {
        val diff = Patch(patch = "", hunks = listOf(AddFileHunk("new.txt", (0..430).joinToString("\n") { "line $it" })))
        val event = PendingPatch("patch", diff = diff)
        val scene = OffscreenScene.create {
            UiTheme {
                HistoryEventContent(event, rememberComposeHistoryContentRenderer())
            }
        }
        try {
            scene.settle { scene.hasDescription("History tool: Editing new.txt") }
            scene.clickDescription("History tool: Editing new.txt")
            scene.settle { scene.hasText("+ line 198") }
            assertFalse(scene.hasText("+ line 199"))
            val showMore = scene.nodes().single {
                it.config.contains(SemanticsActions.OnClick) &&
                    it.config.getOrNull(SemanticsProperties.ContentDescription)
                        ?.any { desc -> desc.startsWith("Show next ") && desc.endsWith(" remaining") } == true
            }
            assertTrue(scene.hasText("Show next 200 lines (232 remaining)"))
            assertTrue(assertNotNull(showMore.config[SemanticsActions.OnClick].action).invoke())
            scene.settle { scene.hasText("+ line 398") }
            assertFalse(scene.hasText("+ line 399"))
            val lastPage = scene.nodes().single {
                it.config.contains(SemanticsActions.OnClick) &&
                    it.config.getOrNull(SemanticsProperties.ContentDescription)
                        ?.any { desc -> desc.startsWith("Show next ") && desc.endsWith(" remaining") } == true
            }
            assertTrue(scene.hasText("Show next 32 lines (32 remaining)"))
            assertTrue(assertNotNull(lastPage.config[SemanticsActions.OnClick].action).invoke())
            scene.settle { scene.hasText("+ line 430") }
            assertEquals(
                (0..430).map { "+ line $it" },
                scene.nodes().flatMap {
                    it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text }
                }.filter { it.startsWith("+ line ") },
            )
            assertFalse(scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { value ->
                    value.startsWith("Show next ") && value.endsWith(" remaining")
                } == true
            })
            scene.frame()
        } finally { scene.close() }
    } }

    test("short patch viewport scrolls to the full wrapped diff and back to its title") { offscreenTest {
        val raw = "  前缀 café " + "columns ".repeat(20)
        val line = "+ $raw"
        val event = PendingPatch("patch-short", diff = Patch("", listOf(AddFileHunk("unicode.txt", raw))))
        lateinit var scroll: androidx.compose.foundation.ScrollState
        val scene = OffscreenScene.create(width = 160, height = 240) {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                scroll = rememberScrollState()
                Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                    HistoryEventContent(event, rememberComposeHistoryContentRenderer())
                }
            }
        }
        try {
            scene.settle { scene.hasDescription("History tool: Editing unicode.txt") }
            scene.clickDescription("History tool: Editing unicode.txt")
            scene.settle { scene.hasText(line) && scroll.maxValue > 0 }
            val layout = scene.textLayout(line)
            assertEquals(line, layout.layoutInput.text.text)
            assertFalse(layout.hasVisualOverflow)
            scroll.scrollTo(scroll.maxValue)
            scene.settle { scroll.value == scroll.maxValue }
            assertTrue(scene.text(line).boundsInRoot.bottom <= 240f)
            scroll.scrollTo(0)
            scene.settle { scroll.value == 0 }
            assertTrue(scene.hasDescription("History tool: Editing unicode.txt"))
        } finally { scene.close() }
    } }

    test("streaming tool replay merges exact input deltas behind a lazy section") { offscreenTest {
        val stream = TurnStream(RevertClock(0), TurnClock(1), "streaming-tool", 0)
        val noLegacy = MutableSharedFlow<AgentStreamEvent>()
        val output = HistoryStreamingOutput(
            stream,
            listOf(HistoryStreamingPart.ToolCall(0u, "call", "shell.run", "{\"command\":\"pwd\",\"tty\":true}")),
        )
        val scene = OffscreenScene.create {
            HistoryStreamingContent(
                HistoryStreamingItem.Output(HistoryStreamingKind.ToolCall, noLegacy, output),
                rememberComposeHistoryContentRenderer(),
            )
        }
        try {
            scene.settle { scene.hasDescription("History tool: Running a command") }
            scene.clickDescription("History tool: Running a command")
            scene.settle { scene.hasText("Input") }
            assertFalse(scene.hasText("{\"command\":\"pwd\",\"tty\":true}"))
            scene.click("Input")
            scene.settle { scene.hasText("{\"command\":\"pwd\",\"tty\":true}") }
            scene.frame()
        } finally { scene.close() }
    } }
}

private fun OffscreenScene.containsHistoryText(fragment: String): Boolean =
    nodes().any { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { fragment in it.text } }
