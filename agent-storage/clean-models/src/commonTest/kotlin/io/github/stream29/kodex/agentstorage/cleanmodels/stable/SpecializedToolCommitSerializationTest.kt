package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.FunctionCallOutputContentItem
import io.github.stream29.kodex.openai.ImageDetail
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalArguments
import io.github.stream29.kodex.tool.unifiedexec.TerminalExecutionStatus
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecOutput
import io.github.stream29.kodex.tool.unifiedexec.WriteStdinArguments
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

private val specializedToolJson = Json

val stableSpecializedToolEventSerializationTest by testSuite {
    test("round trips read_media and await_event tool events") {
        val readMedia = StableReadMedia(
            callId = "call_read_media",
            itemId = ResponseItemId("item_read_media"),
            arguments = ReadMediaToolArguments(
                path = "/tmp/chart.png",
                detail = MediaDetail.Original,
            ),
            result = StableReadMediaResult.Success(
                ReadMediaToolOutput(
                    imageUrl = "data:image/png;base64,aW1hZ2U=",
                    detail = MediaDetail.Original,
                ),
            ),
        )
        val awaitEvent = StableAwait(
            callId = "call_await_event",
            itemId = ResponseItemId("item_await_event"),
            arguments = AwaitEventArguments(listOf(1, 3).map { AwaitEventInput.TerminalExited(it) }, name = "Wait for either terminal"),
            result = StableAwaitEventResult.Output(
                AwaitEventOutput(Instant.parse("2026-11-16T00:00:00Z")),
            ),
        )
        val events: List<AgentCommit.CompletedTool> = listOf(readMedia, awaitEvent)

        events.forEach(::assertStableToolEventRoundTrip)
        events.forEach { event -> assertIs<WorkCommit>(event) }
        assertEquals(
            listOf("read_media", "await_event"),
            events.map { event -> event.projectedFunctionName() },
        )
        val mediaOutput = assertIs<ResponseItem.FunctionCallOutput>(readMedia.toResponseHistoryItems().last())
        assertEquals(
            FunctionCallOutputBody.ContentItems(
                listOf(
                    FunctionCallOutputContentItem.InputImage(
                        imageUrl = "data:image/png;base64,aW1hZ2U=",
                        detail = ImageDetail.Original,
                    ),
                ),
            ),
            mediaOutput.output.body,
        )
    }

    test("round trips command execution actions") {
        val events = listOf(
            StableCommandExecution(
                callId = "call_exec_command",
                itemId = ResponseItemId("item_exec_command"),
                action = StableCommandExecutionAction.ExecCommand(
                    ExecCommandArguments(
                        command = "./gradlew check",
                        name = "Verify project checks",
                        workdir = "Kodex",
                        yieldTimeMillis = 10_000,
                        maxOutputTokens = 20_000,
                    ),
                ),
                result = StableCommandExecutionResult.Output(
                    UnifiedExecOutput(
                        chunkId = "chunk-1",
                        wallTimeSeconds = 1.25,
                        exitCode = 0,
                        originalTokenCount = 120,
                        output = "BUILD SUCCESSFUL",
                    ),
                ),
            ),
            StableCommandExecution(
                callId = "call_write_stdin",
                itemId = ResponseItemId("item_write_stdin"),
                action = StableCommandExecutionAction.WriteStdin(
                    WriteStdinArguments(sessionId = 42, chars = "\u0003", yieldTimeMillis = 250),
                ),
                result = StableCommandExecutionResult.Failure("Session 42 is not running."),
            ),
        )

        events.forEach(::assertStableToolEventRoundTrip)
        events.forEach { event -> assertIs<WorkCommit>(event) }
        assertEquals(
            listOf("exec_command", "write_stdin"),
            events.map { event -> event.projectedFunctionName() },
        )
        val execFunctionCall = assertIs<ResponseItem.FunctionCall>(
            events[0].toResponseHistoryItems().first(),
        )
        val writeFunctionCall = assertIs<ResponseItem.FunctionCall>(
            events[1].toResponseHistoryItems().first(),
        )
        assertTrue(""""yield_time_ms":10000""" in execFunctionCall.arguments)
        assertTrue(""""yield_time_ms":250""" in writeFunctionCall.arguments)

        assertFailsWith<SerializationException> {
            specializedToolJson.decodeFromString<WorkCommit>(
                """{"type":"command_execution_tool_event","call_id":"call_exec_command","action":{"type":"exec_command","arguments":{"cmd":"./gradlew check","name":"Verify project checks"}},"result":{"type":"failure","message":"failed"}}""",
            )
        }
        assertFailsWith<SerializationException> {
            specializedToolJson.decodeFromString<WorkCommit>(
                """{"type":"command_execution_tool_event","call_id":"call_write_stdin","action":{"type":"write_stdin","arguments":{"session_id":42}},"result":{"type":"failure","message":"failed"}}""",
            )
        }
    }

    test("round trips plan update event") {
        val event = StablePlanUpdate(
            callId = "call_update_plan",
            itemId = ResponseItemId("item_update_plan"),
            arguments = UpdatePlanArgs(
                explanation = "Current plan",
                plan = listOf(
                    PlanItemArg("Migrate clean tools", StepStatus.InProgress),
                ),
            ),
        )

        assertStableToolEventRoundTrip(event)
        assertIs<IndexCommit>(event)
        assertEquals("update_plan", event.projectedFunctionName())
    }

    test("round trips a completed spawn and replays its function call and output") {
        val terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val args = SpawnTerminalArguments("echo ready", "Run fixture", timeout = 5, notifyOnExit = false)
        val outcome = UnifiedExecOutput(
            chunkId = "chunk",
            wallTimeSeconds = 5.0,
            terminalId = terminalId,
            originalTokenCount = 1,
            output = "ready",
            status = TerminalExecutionStatus.Running,
            timedOut = true,
        )
        val event = StableCommandExecution(
            callId = "spawn",
            itemId = ResponseItemId("item_spawn"),
            action = StableCommandExecutionAction.SpawnTerminal(args),
            result = StableCommandExecutionResult.Output(outcome),
        )
        assertStableToolEventRoundTrip(event)
        val type = AgentCommitType.ToolCommandExecution
        assertEquals(type, event.commitType)
        val payload = event.encodePayloadJson()
        val action = specializedToolJson.parseToJsonElement(payload).jsonObject.getValue("action").jsonObject
        assertEquals(JsonPrimitive("spawn_terminal"), action["type"])
        assertEquals(event, type.decodePayloadJson(payload))
        val (call, output) = event.toResponseHistoryItems()
        val function = assertIs<ResponseItem.FunctionCall>(call)
        assertEquals("spawn_terminal", function.name)
        assertEquals(event.itemId, function.id)
        val arguments = specializedToolJson.parseToJsonElement(function.arguments).jsonObject
        assertEquals(JsonPrimitive(5), arguments["timeout"])
        assertEquals(JsonPrimitive(false), arguments["notify_on_exit"])
        assertEquals(args, specializedToolJson.decodeFromString<SpawnTerminalArguments>(function.arguments))
        val result = assertIs<ResponseItem.FunctionCallOutput>(output)
        val body = assertIs<FunctionCallOutputBody.Text>(result.output.body)
        assertEquals(outcome, specializedToolJson.decodeFromString<UnifiedExecOutput>(body.text))
    }
}

private fun assertStableToolEventRoundTrip(event: AgentCommit.CompletedTool) {
    val encoded = when (event) {
        is IndexCommit ->
            specializedToolJson.encodeToString<IndexCommit>(event)

        is WorkCommit ->
            specializedToolJson.encodeToString<WorkCommit>(event)
    }
    val element = specializedToolJson.parseToJsonElement(encoded).jsonObject
    val items = event.toResponseHistoryItems()
    val call = assertIs<ResponseItem.ToolCall>(items.first())
    val output = assertIs<ResponseItem.ToolCallOutput>(items.last())

    val decoded = when (event) {
        is IndexCommit ->
            specializedToolJson.decodeFromString<IndexCommit>(encoded)

        is WorkCommit ->
            specializedToolJson.decodeFromString<WorkCommit>(encoded)
    }
    assertEquals(event, decoded)
    assertEquals(2, items.size)
    assertEquals(call.callId, output.callId)
    assertTrue("type" in element)
    assertTrue("call" !in element)
    assertTrue("output" !in element)
}

private fun AgentCommit.CompletedTool.projectedFunctionName(): String =
    assertIs<ResponseItem.FunctionCall>(toResponseHistoryItems().first()).name
