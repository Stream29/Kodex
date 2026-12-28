package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.FunctionCallOutputContentItem
import io.github.stream29.kodex.openai.ImageDetail
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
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
            arguments = AwaitEventArguments(listOf(1, 3).map { AwaitEventInput.ScriptRunExited(it) }, name = "Wait for either terminal"),
            result = StableAwaitEventResult.Output(
                AwaitEventOutput(Instant.parse("2026-11-16T00:00:00Z")),
            ),
        )
        val events: List<AgentCommit.CompletedTool> = listOf(readMedia, awaitEvent)

        events.forEach(::assertStableToolEventRoundTrip)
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

    test("round trips a completed spawn and replays its function call and output") {
        val terminalId = ScriptRunRef("AAAAAAAAAAAAAAAAAAAAAA")
        val args = SpawnTerminalArguments("echo ready", "Run fixture", timeout = 5, notifyOnExit = false)
        val outcome = SpawnTerminalOutput(
            chunkId = "chunk",
            wallTimeSeconds = 5.0,
            terminalId = terminalId,
            originalTokenCount = 1,
            output = "ready",
            status = TerminalExecutionStatus.Running,
            timedOut = true,
        )
        val event = StableSpawnTerminal(
            callId = "spawn",
            itemId = ResponseItemId("item_spawn"),
            arguments = args,
            result = StableSpawnTerminalResult.Output(outcome),
        )
        assertStableToolEventRoundTrip(event)
        val type = CommitType.WorkCompletedTool
        assertEquals(type, event.commitType)
        val payload = event.encodePayloadJson()
        val payloadObject = specializedToolJson.parseToJsonElement(payload).jsonObject
        assertEquals(JsonPrimitive("Work.CompletedTool.SpawnTerminal"), payloadObject["type"])
        assertTrue("action" !in payloadObject)
        assertTrue("arguments" in payloadObject)
        assertEquals(event, type.decodePayloadJson(payload))
        val (call, output) = event.toResponseHistoryItems()
        val function = assertIs<ResponseItem.FunctionCall>(call)
        assertEquals("spawn_script", function.name)
        assertEquals(event.itemId, function.id)
        val arguments = specializedToolJson.parseToJsonElement(function.arguments).jsonObject
        assertEquals(JsonPrimitive(5), arguments["timeout"])
        assertEquals(JsonPrimitive(false), arguments["notify_on_exit"])
        assertEquals(JsonPrimitive(args.cmd), arguments["script"])
        assertEquals(JsonPrimitive(args.name), arguments["name"])
        assertEquals(null, arguments["cmd"])
        val result = assertIs<ResponseItem.FunctionCallOutput>(output)
        val body = assertIs<FunctionCallOutputBody.Text>(result.output.body)
        val outputJson = specializedToolJson.parseToJsonElement(body.text).jsonObject
        assertEquals(JsonPrimitive(terminalId.value), outputJson["run_id"])
        assertEquals(null, outputJson["terminal_id"])
        assertEquals(JsonPrimitive("ready"), outputJson["output"])
        assertEquals(JsonPrimitive("running"), outputJson["status"])
        assertEquals(JsonPrimitive(true), outputJson["timed_out"])

        assertFailsWith<SerializationException> {
            specializedToolJson.decodeFromString<WorkCommit>(
                """{"type":"Work.CompletedTool.SpawnTerminal","call_id":"call_spawn","arguments":{"cmd":"./gradlew check","name":"Verify project checks"},"result":{"type":"failure","message":"failed"}}""",
            )
        }
    }
}

private fun assertStableToolEventRoundTrip(event: AgentCommit.CompletedTool) {
    val encoded = specializedToolJson.encodeToString<WorkCommit>(event)
    val element = specializedToolJson.parseToJsonElement(encoded).jsonObject
    val items = event.toResponseHistoryItems()
    val call = assertIs<ResponseItem.ToolCall>(items.first())
    val output = assertIs<ResponseItem.ToolCallOutput>(items.last())

    val decoded = specializedToolJson.decodeFromString<WorkCommit>(encoded)
    assertEquals(event, decoded)
    assertEquals(2, items.size)
    assertEquals(call.callId, output.callId)
    assertTrue("type" in element)
    assertTrue("call" !in element)
    assertTrue("output" !in element)
}

private fun AgentCommit.CompletedTool.projectedFunctionName(): String =
    assertIs<ResponseItem.FunctionCall>(toResponseHistoryItems().first()).name
