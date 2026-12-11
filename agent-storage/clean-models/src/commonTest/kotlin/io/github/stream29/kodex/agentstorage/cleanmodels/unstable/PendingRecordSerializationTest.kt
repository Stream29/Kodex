package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalArguments
import io.github.stream29.kodex.tool.unifiedexec.WriteStdinArguments
import io.github.stream29.kodex.utils.applypatch.parsePatch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

private val pendingHierarchyJson = Json
private val startedAt = Instant.parse("2026-12-11T00:00:00Z")
private val timeoutAt = Instant.parse("2026-12-11T00:00:05Z")
private val spawnArguments = SpawnTerminalArguments(cmd = "echo ready", name = "Run fixture", timeout = 5)
private val terminalRef = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")

val pendingToolEventHierarchySerializationTest by testSuite {
    test("round trips a pending hosted server tool search") {
        val call = ResponseItem.ServerToolSearchCall(
            id = ResponseItemId("search_call"),
            status = "in_progress",
            arguments = buildJsonObject {
                put("query", "connected drive tools")
            },
        )
        val event: PendingRecord = PendingServerToolSearch(call)

        val encoded = pendingHierarchyJson.encodeToString<PendingRecord>(event)
        val element = pendingHierarchyJson.parseToJsonElement(encoded).jsonObject

        assertEquals(JsonPrimitive("server_tool_search"), element["type"])
        assertEquals(event, pendingHierarchyJson.decodeFromString<PendingRecord>(encoded))
    }

    test("round trips a pending ACP tool call through the unstable root") {
        val event: PendingRecord = PendingAcpToolCall(
            toolCallId = "acp_call_1",
            title = "Search files",
            kind = "search",
            status = "in_progress",
            summary = "Searching codebase",
            rawInput = buildJsonObject { put("query", "TurnDriver") },
        )

        val encoded = pendingHierarchyJson.encodeToString<PendingRecord>(event)
        val element = pendingHierarchyJson.parseToJsonElement(encoded).jsonObject

        assertEquals(JsonPrimitive("acp_tool_call"), element["type"])
        assertEquals(event, pendingHierarchyJson.decodeFromString<PendingRecord>(encoded))
    }

    test("round trips every pending tool event kind") {
        val events: List<Pair<PendingToolCall, String>> = listOf(
            PendingPatch(
                callId = "call_apply_patch",
                itemId = ResponseItemId("item_apply_patch"),
                diff = """
                    *** Begin Patch
                    *** Delete File: obsolete.txt
                    *** End Patch
                """.trimIndent().parsePatch(),
            ) to "apply_patch",
            PendingInvalidToolCall(
                callId = "call_invalid_tool",
                itemId = ResponseItemId("item_invalid_tool"),
                invocation = PendingInvalidToolInvocation.Function(
                    name = "tool_search",
                    arguments = """{"query":"connected drive tools","limit":"invalid"}""",
                ),
                message = "failed to parse function arguments",
            ) to "invalid_tool_call",
            PendingReadMedia(
                callId = "call_read_media",
                itemId = ResponseItemId("item_read_media"),
                arguments = ReadMediaToolArguments(
                    path = "/tmp/chart.png",
                    detail = MediaDetail.Original,
                ),
            ) to "read_media",
            PendingAwait(
                callId = "call_await_event",
                itemId = ResponseItemId("item_await_event"),
                arguments = AwaitEventArguments(message = "Wait for terminal exit", timeoutSeconds = 5),
                timeoutAt = timeoutAt,
            ) to "await_event",
            PendingSpawnTerminalAwait(
                callId = "call_spawn",
                arguments = spawnArguments,
                terminalId = terminalRef,
                startedAt = startedAt,
                timeoutAt = timeoutAt,
            ) to "spawn_terminal_await",
            PendingCommandExecution(
                callId = "call_command_execution",
                itemId = ResponseItemId("item_command_execution"),
                action = PendingCommandExecutionAction.ExecCommand(
                    ExecCommandArguments(
                        command = "./gradlew check",
                        name = "Verify project checks",
                        workdir = "Kodex",
                        yieldTimeMillis = 10_000,
                        maxOutputTokens = 20_000,
                    ),
                ),
            ) to "command_execution",
            PendingPlanUpdate(
                callId = "call_plan_update",
                itemId = ResponseItemId("item_plan_update"),
                arguments = UpdatePlanArgs(
                    explanation = "Current plan",
                    plan = listOf(
                        PlanItemArg("Migrate clean tools", StepStatus.InProgress),
                    ),
                ),
            ) to "plan_update",
        )

        events.forEach { (event, serialName) ->
            val encoded = pendingHierarchyJson.encodeToString<PendingToolCall>(event)
            val element = pendingHierarchyJson.parseToJsonElement(encoded).jsonObject

            assertEquals(JsonPrimitive(serialName), element["type"])
            assertEquals(
                event,
                pendingHierarchyJson.decodeFromString<PendingToolCall>(encoded),
            )
            val rootEncoded = pendingHierarchyJson.encodeToString<PendingRecord>(event)
            assertEquals(event, pendingHierarchyJson.decodeFromString<PendingRecord>(rootEncoded))
        }
    }

    test("decodes both mailbox wait kinds through PendingAwaitRecord and preserves historical waits without deadlines") {
        val legacy: PendingAwaitRecord = pendingHierarchyJson.decodeFromString(
            """{"type":"await_event","call_id":"legacy","arguments":{"name":"Wait for input","events":[{"type":"user_message"}]}}""",
        )
        val await = assertIs<PendingAwait>(legacy)
        assertNull(await.timeoutAt)
        assertEquals("Wait for input", await.arguments.message)
        assertEquals(await, pendingHierarchyJson.decodeFromString<PendingAwaitRecord>(
            pendingHierarchyJson.encodeToString<PendingAwaitRecord>(await),
        ))

        val mailboxWait: PendingAwaitRecord = pendingHierarchyJson.decodeFromString(
            """{"type":"await_event","call_id":"await","arguments":{"message":"Wait for input","timeout":5},"timeout_at":"$timeoutAt"}""",
        )
        assertIs<PendingAwait>(mailboxWait)
        assertEquals(timeoutAt, mailboxWait.timeoutAt)

        val source = """
            {"type":"spawn_terminal_await","call_id":"spawn","item_id":"item_spawn",
             "arguments":{"cmd":"echo ready","name":"Run fixture","timeout":5},
             "terminal_id":"${terminalRef.value}","started_at":"$startedAt","timeout_at":"$timeoutAt"}
        """.trimIndent()
        val spawnWait: PendingAwaitRecord = pendingHierarchyJson.decodeFromString(source)
        assertEquals(timeoutAt, spawnWait.timeoutAt)
        assertEquals(
            PendingSpawnTerminalAwait("spawn", ResponseItemId("item_spawn"), spawnArguments, terminalRef, startedAt, timeoutAt),
            assertIs<PendingSpawnTerminalAwait>(spawnWait),
        )
        assertEquals(
            pendingHierarchyJson.parseToJsonElement(source),
            pendingHierarchyJson.encodeToJsonElement(PendingAwaitRecord.serializer(), spawnWait),
        )
    }

    test("round trips pending command action wire names") {
        val cases = listOf(
            PendingCommandExecutionAction.ExecCommand(ExecCommandArguments("echo old", "Run fixture", yieldTimeMillis = 0)) to "exec_command",
            PendingCommandExecutionAction.WriteStdin(WriteStdinArguments(42, yieldTimeMillis = 250)) to "write_stdin",
            PendingCommandExecutionAction.SpawnTerminal(spawnArguments) to "spawn_terminal",
        )
        for ((action, name) in cases) {
            val pending = PendingCommandExecution(callId = "cmd", action = action)
            val encoded = pendingHierarchyJson.encodeToString<PendingRecord>(pending)
            val element = pendingHierarchyJson.parseToJsonElement(encoded).jsonObject
            assertEquals(JsonPrimitive(name), element.getValue("action").jsonObject["type"])
            assertEquals(name, pending.toolName)
            assertEquals(pending, pendingHierarchyJson.decodeFromString<PendingRecord>(encoded))
        }
    }

    test("round trips every pending invalid tool-call kind") {
        val calls: List<PendingInvalidToolCall> = listOf(
            PendingInvalidToolCall(
                callId = "call_function",
                invocation = PendingInvalidToolInvocation.Function(
                    name = "broken_tool",
                    arguments = """{"missing":""",
                ),
                message = "failed to parse function arguments",
            ),
            PendingInvalidToolCall(
                callId = "call_custom",
                invocation = PendingInvalidToolInvocation.Custom(
                    name = "apply_patch",
                    input = "not a patch",
                ),
                message = "invalid patch",
            ),
        )

        calls.forEach { call ->
            val encoded = pendingHierarchyJson.encodeToString<PendingToolCall>(call)
            val element = pendingHierarchyJson.parseToJsonElement(encoded).jsonObject

            assertEquals(JsonPrimitive("invalid_tool_call"), element["type"])
            assertEquals(
                call,
                pendingHierarchyJson.decodeFromString<PendingToolCall>(encoded),
            )
        }
    }
}
