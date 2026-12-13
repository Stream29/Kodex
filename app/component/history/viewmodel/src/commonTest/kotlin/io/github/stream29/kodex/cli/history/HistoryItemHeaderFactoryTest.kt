package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableImageGenerationCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemStatus
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemTarget
import io.github.stream29.kodex.app.history.contract.item.SpawnTerminalHistoryResult
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemHeader
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.WebSearchAction
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.UpdateFileHunk
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

val historyItemHeaderFactoryTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("spawn terminal calls retain their specialized read-only headings and legacy archived names remain readable") {
        val output = SpawnTerminalOutput("chunk", 0.1, originalTokenCount = 0, output = "")
        val spawn = StableSpawnTerminal(
            "spawn",
            arguments = SpawnTerminalArguments("printf ok", "Check output", 7),
            result = StableSpawnTerminalResult.Output(output),
        )
        val header = assertIs<ToolHistoryItemHeader.SpawnTerminal>(spawn.toHistoryHeader(8.milliseconds))
        assertEquals("Check output", header.intentName)
        assertEquals(SpawnTerminalHistoryResult.Output(null), header.result)
        assertEquals(
            SpawnTerminalHistoryResult.Failure,
            assertIs<ToolHistoryItemHeader.SpawnTerminal>(spawn.copy(
                result = StableSpawnTerminalResult.Output(output.copy(status = TerminalExecutionStatus.Disconnected)),
            ).toHistoryHeader(8.milliseconds)).result,
        )
        val legacyWriteStdin = StableFallbackJsonTool(
            callId = "legacy-stdin",
            name = "write_stdin",
            arguments = JsonObject(emptyMap()),
            result = JsonObject(emptyMap()),
            success = true,
        )
        assertEquals(
            ToolHistoryItemHeader.Summary("Interact with a terminal session", "completed", 8.milliseconds),
            legacyWriteStdin.toHistoryHeader(8.milliseconds),
        )
    }

    test("mailbox await headings use the display message") {
        val args = AwaitEventArguments(message = "Wait for a mailbox event", timeoutSeconds = 30)
        val await = StableAwait("call", arguments = args, result = StableAwaitEventResult.Failure("timeout"))
        assertEquals(ToolHistoryItemHeader.Summary(args.displayMessage, "failed", 2.milliseconds), await.toHistoryHeader(2.milliseconds))
    }

    test("ACP tool titles are semantic, bounded, and relative only inside the workspace") {
        fun input(vararg fields: Pair<String, String>) = JsonObject(fields.associate { it.first to JsonPrimitive(it.second) })
        fun title(kind: String, raw: JsonObject, summary: String? = null) =
            acpHistoryTitle("Legacy title", kind, summary, raw, null)
        val command = input("Command" to "\n  git status\r\ngit diff", "toolSummary" to "Check\r\nchanges")
        assertEquals("Check  changes", title("execute", command).display())
        assertEquals("Preferred summary", title("execute", command, "Preferred summary").display())
        assertEquals("git status", title("execute", input("Command" to "\n  git status\r\ngit diff")).display())
        val read = title("read", input("Path" to "/work/repo/src/Main.kt", "StartLine" to "2", "EndLine" to "8"))
        assertEquals("Read src/Main.kt:2-8", read.display("/work/repo/"))
        assertEquals("Read /work/repo/src/Main.kt:2-8", read.display("/work/rep"))
        assertEquals("Edit ~/elsewhere", title("edit", input("Path" to "~/elsewhere")).display("/work"))
        assertEquals("Read src/Main.kt:7", acpHistoryTitle("", "read", null, null,
            listOf(input("path" to "/work/repo/src/Main.kt", "line" to "7"))).display("/work/repo"))
        assertEquals("Search needle", title("search", input("query" to "\\\"needle\\\"")).display())
        assertEquals(240, title("execute", input("command" to "x".repeat(300))).display().length)
        assertEquals("cancelled", acpHistoryStatus("failed", "cancelled", "completed"))
    }

    test("readMediaHeaderUsesBoundedPathAndMapsFailureStatus") {
        val success = assertIs<ToolHistoryItemHeader.Summary>(
            StableReadMedia(
                callId = "media-1",
                arguments = ReadMediaToolArguments("/tmp/diagram.png"),
                result = StableReadMediaResult.Success(
                    ReadMediaToolOutput("data:image/png;base64,AAAA", MediaDetail.High),
                ),
            ).toHistoryHeader(1.milliseconds),
        )
        assertEquals("Read media: /tmp/diagram.png", success.summary)
        assertEquals("completed", success.status)

        val failure = assertIs<ToolHistoryItemHeader.Summary>(
            StableReadMedia(
                callId = "media-2",
                arguments = ReadMediaToolArguments("/tmp/missing.png"),
                result = StableReadMediaResult.Failure("image file does not exist"),
            ).toHistoryHeader(1.milliseconds),
        )
        assertEquals("Read media: /tmp/missing.png", failure.summary)
        assertEquals("failed", failure.status)

        val blankPath = assertIs<ToolHistoryItemHeader.Summary>(
            StableReadMedia(
                callId = "media-3",
                arguments = ReadMediaToolArguments("   "),
                result = StableReadMediaResult.Failure("blank path"),
            ).toHistoryHeader(1.milliseconds),
        )
        assertEquals("Read media", blankPath.summary)
        assertEquals("failed", blankPath.status)
    }

    test("webSearchHeaderMatchesExpandedOperationTitleForSuccessAndFailure") {
        fun header(action: WebSearchAction?, status: String = "completed") = assertIs<ToolHistoryItemHeader.Summary>(
            StableWebSearchCall(
                ResponseItem.WebSearchCall(status = status, action = action),
            ).toHistoryHeader(2.milliseconds),
        )
        assertEquals("Search kotlin", header(WebSearchAction.Search(query = "kotlin")).summary)
        assertEquals("Search kotlin", header(WebSearchAction.Search(query = "kotlin"), status = "failed").summary)
        assertEquals("failed", header(WebSearchAction.Search(query = "kotlin"), status = "failed").status)
        assertEquals("Open https://example.test", header(WebSearchAction.OpenPage("https://example.test")).summary)
        assertEquals("Find \"needle\" in https://example.test", header(WebSearchAction.FindInPage("https://example.test", "needle")).summary)
        assertEquals("Search the web", header(WebSearchAction.Other).summary)
        assertEquals("Search the web", header(null).summary)
    }

    test("migratedFunctionHeaderMapsSuccessAndFailureSummary") {
        fun header(success: Boolean?) = assertIs<ToolHistoryItemHeader.Summary>(
            StableFallbackJsonTool(
                callId = "mcp",
                name = "inspect",
                namespace = "filesystem",
                arguments = JsonObject(emptyMap()),
                result = JsonObject(emptyMap()),
                success = success,
            ).toHistoryHeader(1.milliseconds),
        )

        assertEquals("completed", header(success = true).status)
        assertEquals("filesystem.inspect", header(success = true).summary)
        assertEquals("completed", header(success = null).status)
        assertEquals("failed", header(success = false).status)
        assertEquals("Failed to run filesystem.inspect", header(success = false).summary)
    }

    test("acpToolHeaderUsesTitleKindAndStatus") {
        val titled = assertIs<ToolHistoryItemHeader.Summary>(
            StableAcpToolCall(
                toolCallId = "acp-1",
                title = "Read build.gradle.kts",
                kind = "read",
                status = "completed",
            ).toHistoryHeader(4.milliseconds),
        )
        assertEquals("Read build.gradle.kts", titled.summary)
        assertEquals("completed", titled.status)

        val fallback = assertIs<ToolHistoryItemHeader.Summary>(
            StableAcpToolCall(
                toolCallId = "acp-2",
                title = "",
                kind = "execute",
                status = "failed",
            ).toHistoryHeader(5.milliseconds),
        )
        assertEquals("execute", fallback.summary)
        assertEquals("failed", fallback.status)
    }

    test("command header retains only its own intent name and outcome discriminators") {
        val event = StableSpawnTerminal(
            callId = "command",
            arguments = SpawnTerminalArguments(
                cmd = "printf first\n" + "x".repeat(300),
                name = "读取 测试日志 🧪",
                timeout = 10,
            ),
            result = StableSpawnTerminalResult.Output(
                SpawnTerminalOutput(
                    chunkId = "chunk",
                    wallTimeSeconds = 1.0,
                    exitCode = 0,
                    originalTokenCount = 10,
                    output = "large output that must not enter the header",
                ),
            ),
        )

        val header = assertIs<ToolHistoryItemHeader.SpawnTerminal>(
            event.toHistoryHeader(12.milliseconds),
        )
        assertEquals("读取 测试日志 🧪", header.intentName)
        assertFalse("printf" in header.toString())
        assertFalse("large output" in header.toString())
        assertEquals(
            SpawnTerminalHistoryResult.Output(exitCode = 0),
            header.result,
        )
        assertEquals(12.milliseconds, header.elapsed)
    }

    test("await headers keep the recorded name for both outcomes and a generic title for invalid calls") {
        val elapsed = 12.milliseconds
        val arguments = AwaitEventArguments(events = listOf(AwaitEventInput.UserMessage), name = "等待用户回复 🧪")
        for ((result, status) in listOf(
            StableAwaitEventResult.Output(AwaitEventOutput(Instant.fromEpochMilliseconds(0))) to "completed",
            StableAwaitEventResult.Failure("fixture failure") to "failed",
        )) {
            val event = StableAwait("await", arguments = arguments, result = result)
            assertEquals(ToolHistoryItemHeader.Summary(arguments.name, status, elapsed), event.toHistoryHeader(elapsed))
        }
        for ((tool, title) in listOf("await_event" to "Wait for events", "spawn_terminal" to "Run a command", "exec_command" to "Run a command")) {
            val event = StableInvalidToolCall(
                "invalid",
                invocation = InvalidToolInvocation.Function(tool, arguments = "{BROKEN"),
                message = "fixture validation error",
            )
            assertEquals(ToolHistoryItemHeader.Summary(title, "failed", elapsed), event.toHistoryHeader(elapsed))
        }
    }

    test("materialized command disclosure does not read storage when projected or toggled") {
        coroutineScope {
            var reads = 0
            fun unexpectedRead(): Nothing {
                reads++
                error("A materialized command must not read storage")
            }
            val storage = object : KodexAgentStorage {
                override suspend fun currentHead() = unexpectedRead()
                override suspend fun currentMainTrackFrontier() = unexpectedRead()
                override suspend fun latestIndex() = unexpectedRead()
                override suspend fun cacheNonce() = unexpectedRead()
                override suspend fun countCommitsIn(range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?) = unexpectedRead()
                override suspend fun getFirstCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?) =
                    unexpectedRead()
                override suspend fun getLastCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?) =
                    unexpectedRead()
            }
            val context = HistoryItemLoadContext(
                AgentHistorySource(storage, MutableStateFlow(6), MutableStateFlow(false)),
                this,
                isGenerationCurrent = { true },
            )
            for (name in listOf("Run a command", "Inspect fixture output")) {
                val event = StableSpawnTerminal(
                    callId = "command",
                    arguments = SpawnTerminalArguments(cmd = "printf first\nprintf last", name = name, timeout = 1),
                    result = StableSpawnTerminalResult.Failure("fixture failure"),
                )
                val item = ToolHistoryItemViewModelImpl(
                    6,
                    event.toHistoryItemDescriptor(6, HistoryItemSource.Work, 1.milliseconds),
                    context,
                )
                val collapsed = assertIs<ToolHistoryItemState.Collapsed>(item.state.value)
                assertEquals(
                    name,
                    assertIs<ToolHistoryItemHeader.SpawnTerminal>(collapsed.header).intentName,
                )
                item.expand()
                val expanded = assertIs<ToolHistoryItemState.Expanded>(item.state.value)
                assertSame(event, expanded.event)
                assertSame(collapsed.header, expanded.header)
                item.collapse()
                assertEquals(collapsed, item.state.value)
            }
            assertEquals(0, reads)
        }
    }

    test("serverToolSearchHeaderDoesNotContainBodyInputs") {
        val event = StableServerToolSearch(
            call = ResponseItem.ServerToolSearchCall(
                status = "completed",
                arguments = JsonObject(
                    mapOf(
                        "paths" to JsonArray(
                            listOf(JsonPrimitive("crm"), JsonPrimitive("billing")),
                        ),
                    ),
                ),
            ),
            output = ResponseItem.ServerToolSearchOutput(
                status = "completed",
                tools = emptyList(),
            ),
        )

        val header = assertIs<ToolHistoryItemHeader.Summary>(
            event.toHistoryHeader(3.milliseconds),
        )
        assertEquals("Search available tools", header.summary)
    }

    test("customWebSummaryIncludesTheSearchQuery") {
        assertEquals(
            "Search the web: Kotlin Duration",
            customToolSummary(
                name = "run",
                namespace = "web",
                input = """{"search_query":[{"q":"Kotlin Duration"}]}""",
                failed = false,
            ),
        )
    }

    test("patchHeaderUsesBasenameForOneFileAndCountForMultipleFiles") {
        val single = StablePatch(
            callId = "single",
            diff = Patch(
                patch = "",
                hunks = listOf(UpdateFileHunk(path = "src/Main.kt", chunks = emptyList())),
            ),
            result = StablePatchToolExecutionResult.Failure("not applied"),
        ).toHistoryHeader(1.milliseconds)
        val multiple = StablePatch(
            callId = "multiple",
            diff = Patch(
                patch = "",
                hunks = listOf(
                    UpdateFileHunk(path = "src/Main.kt", chunks = emptyList()),
                    UpdateFileHunk(path = "test/MainTest.kt", chunks = emptyList()),
                ),
            ),
            result = StablePatchToolExecutionResult.Failure("not applied"),
        ).toHistoryHeader(2.milliseconds)

        assertEquals(PatchHistoryItemTarget.SingleFile("Main.kt"), single.target)
        assertEquals(PatchHistoryItemTarget.FileCount(2), multiple.target)
        assertEquals(PatchHistoryItemStatus.Failed, single.status)
        assertEquals(PatchHistoryItemStatus.Failed, multiple.status)
    }

    test("server tool search, invalid tool calls, spawn outcomes, and utility headers follow domain truth table") {
        val elapsed = 5.milliseconds
        val failedSearch = assertIs<ToolHistoryItemHeader.Summary>(
            StableServerToolSearch(
                call = ResponseItem.ServerToolSearchCall(arguments = JsonObject(emptyMap())),
                output = ResponseItem.ServerToolSearchOutput(status = "failed", tools = emptyList()),
            ).toHistoryHeader(elapsed),
        )
        assertEquals("Failed to search available tools", failedSearch.summary)
        assertEquals("failed", failedSearch.status)

        val blankStatusSearch = assertIs<ToolHistoryItemHeader.Summary>(
            StableServerToolSearch(
                call = ResponseItem.ServerToolSearchCall(arguments = JsonObject(emptyMap())),
                output = ResponseItem.ServerToolSearchOutput(status = "", tools = emptyList()),
            ).toHistoryHeader(elapsed),
        )
        assertEquals("Search available tools", blankStatusSearch.summary)
        assertEquals("completed", blankStatusSearch.status)

        for ((invocation, expectedTitle) in listOf(
            InvalidToolInvocation.Function("exec_command", arguments = "{") to "Run a command",
            InvalidToolInvocation.Function("spawn_terminal", arguments = "{") to "Run a command",
            InvalidToolInvocation.Function("await_event", arguments = "{") to "Wait for events",
            InvalidToolInvocation.Function("tool_search", arguments = "{}") to "Model emitted an invalid tool call",
            InvalidToolInvocation.Function("external_fn", arguments = "{}") to "Model emitted an invalid tool call",
            InvalidToolInvocation.Custom("apply_patch", input = "RAW") to "Model emitted an invalid tool call",
            InvalidToolInvocation.Custom("external_custom", input = "RAW") to "Model emitted an invalid tool call",
        )) {
            val header = assertIs<ToolHistoryItemHeader.Summary>(
                StableInvalidToolCall("inv", invocation = invocation, message = "bad").toHistoryHeader(elapsed),
            )
            assertEquals(expectedTitle, header.summary)
            assertEquals("failed", header.status)
        }

        val spawnArgs = SpawnTerminalArguments("tail -f build.log", name = "Follow log", timeout = 0)
        for ((result, expectedResult) in listOf(
            StableSpawnTerminalResult.Output(SpawnTerminalOutput("c", 0.0, exitCode = 0, originalTokenCount = 0, output = "")) to
                SpawnTerminalHistoryResult.Output(0),
            StableSpawnTerminalResult.Output(SpawnTerminalOutput("c", 0.0, exitCode = 42, originalTokenCount = 1, output = "err")) to
                SpawnTerminalHistoryResult.Output(42),
            StableSpawnTerminalResult.Output(SpawnTerminalOutput("c", 0.0, exitCode = null, originalTokenCount = 0, output = "")) to
                SpawnTerminalHistoryResult.Output(null),
            StableSpawnTerminalResult.Output(SpawnTerminalOutput("c", 0.0, status = TerminalExecutionStatus.Killed, originalTokenCount = 0, output = "")) to
                SpawnTerminalHistoryResult.Failure,
            StableSpawnTerminalResult.Failure("No receipt") to SpawnTerminalHistoryResult.Failure,
        )) {
            val header = assertIs<ToolHistoryItemHeader.SpawnTerminal>(
                StableSpawnTerminal("sp", arguments = spawnArgs, result = result).toHistoryHeader(elapsed),
            )
            assertEquals("Follow log", header.intentName)
            assertEquals(expectedResult, header.result)
        }

        val imageHeader = assertIs<ToolHistoryItemHeader.Summary>(
            StableImageGenerationCall(
                ResponseItem.ImageGenerationCall(status = "completed", result = "BASE64", revisedPrompt = "prompt"),
            ).toHistoryHeader(elapsed),
        )
        assertEquals("Generate image", imageHeader.summary)
        assertEquals("completed", imageHeader.status)

        val contextUtility = assertIs<ToolHistoryItemHeader.Summary>(
            StableFallbackJsonTool(
                callId = "ctx",
                name = "get_context_remaining",
                arguments = JsonObject(emptyMap()),
                result = JsonPrimitive("ok"),
                success = true,
            ).toHistoryHeader(elapsed),
        )
        assertEquals("Check remaining context", contextUtility.summary)
        assertEquals("completed", contextUtility.status)
    }

    test("tool and patch item view models enforce generation currency, release, and invalid event failure") {
        coroutineScope {
            val storage = object : KodexAgentStorage {
                override suspend fun currentHead() = error("unused")
                override suspend fun currentMainTrackFrontier() = error("unused")
                override suspend fun latestIndex() = error("unused")
                override suspend fun cacheNonce() = error("unused")
                override suspend fun countCommitsIn(range: IntRange, types: Set<AgentCommitType>, expectedRevertClock: RevertClock?) = error("unused")
                override suspend fun getFirstCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?) = error("unused")
                override suspend fun getLastCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?) = error("unused")
            }
            var current = false
            val cleared = mutableListOf<String>()
            val context = HistoryItemLoadContext(
                AgentHistorySource(storage, MutableStateFlow(1), MutableStateFlow(false)),
                this,
                isGenerationCurrent = { current },
                clearAcpExpansion = { cleared += it },
            )
            val toolEvent = StableFallbackJsonTool("call-1", name = "demo", arguments = JsonObject(emptyMap()), result = JsonPrimitive("ok"), success = true)
            val toolVm = ToolHistoryItemViewModelImpl(1, toolEvent.toHistoryItemDescriptor(1, HistoryItemSource.Work, 2.milliseconds), context)
            toolVm.expand()
            assertIs<ToolHistoryItemState.Collapsed>(toolVm.state.value)
            current = true
            toolVm.expand()
            assertIs<ToolHistoryItemState.Expanded>(toolVm.state.value)
            toolVm.collapse()
            assertIs<ToolHistoryItemState.Collapsed>(toolVm.state.value)
            assertEquals(listOf("call-1"), cleared)

            val patchEvent = StablePatch(
                callId = "patch-1",
                diff = Patch(patch = "", hunks = listOf(UpdateFileHunk(path = "a.kt", chunks = emptyList()))),
                result = StablePatchToolExecutionResult.Failure("conflict"),
            )
            current = false
            val patchVm = PatchHistoryItemViewModelImpl(2, patchEvent.toHistoryItemDescriptor(2, HistoryItemSource.Work, 3.milliseconds), context)
            patchVm.expand()
            assertIs<PatchHistoryItemState.Collapsed>(patchVm.state.value)
            current = true
            patchVm.expand()
            assertIs<PatchHistoryItemState.Expanded>(patchVm.state.value)
            patchVm.collapse()
            assertIs<PatchHistoryItemState.Collapsed>(patchVm.state.value)
            assertEquals(listOf("call-1", "patch-1"), cleared)

            val wrongDescriptor = StableUserMessage(listOf(ContentItem.InputText("not a tool")))
                .toHistoryItemDescriptor(3, HistoryItemSource.Work, 1.milliseconds)
            assertIs<ToolHistoryItemState.Failed>(ToolHistoryItemViewModelImpl(3, wrongDescriptor, context).state.value)
            assertIs<PatchHistoryItemState.Failed>(PatchHistoryItemViewModelImpl(3, wrongDescriptor, context).state.value)
        }
    }
}
