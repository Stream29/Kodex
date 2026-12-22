package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.utils.applypatch.parsePatch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private val pendingHierarchyJson = Json
private val startedAt = Instant.parse("2026-12-11T00:00:00Z")
private val timeoutAt = Instant.parse("2026-12-11T00:00:05Z")
private val spawnArguments = SpawnTerminalArguments(cmd = "echo ready", name = "Run fixture", timeout = 5)
private val terminalRef = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")

val pendingToolEventHierarchySerializationTest by testSuite {
    test("round trips a pending hosted server tool search through the unstable root") {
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
            PendingSpawnTerminal(
                callId = "call_spawn_terminal",
                itemId = ResponseItemId("item_spawn_terminal"),
                arguments = SpawnTerminalArguments(
                    cmd = "./gradlew check",
                    name = "Verify project checks",
                    workdir = "Kodex",
                    timeout = 10,
                    maxOutputTokens = 20_000,
                ),
            ) to "spawn_terminal",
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
            val decoded = pendingHierarchyJson.decodeFromString<PendingRecord>(rootEncoded)
            assertEquals(event, decoded)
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
        val mailboxAwait = assertIs<PendingAwait>(mailboxWait)
        assertEquals(timeoutAt, mailboxAwait.timeoutAt)
        assertNull(mailboxAwait.immediateOutcome)
        assertFalse(mailboxAwait.hasImmediateOutcome)
        val mailboxJson = pendingHierarchyJson.encodeToJsonElement(PendingAwaitRecord.serializer(), mailboxAwait).jsonObject
        assertNull(mailboxJson["immediate_outcome"])

        val frozenOutcome = EventOutcome.Occurred(
            eventId = "agent:42:completed",
            occurredAt = startedAt,
            payloadJson = """{"owner_agent_id":7,"auth_scope":{"agent_id":42},"body":{"type":"subagent_completed","child_agent_id":42,"parent_agent_id":7,"outcome":"success","source_event_id":"completion-commit:9"}}""",
            ownerAgentId = AgentId(7),
        )
        val frozenAwait: PendingAwaitRecord = PendingAwait(
            callId = "await_frozen",
            itemId = ResponseItemId("item_await_frozen"),
            arguments = AwaitEventArguments(message = "Wait for child", timeoutSeconds = 5, eventIds = listOf("agent:42:completed")),
            timeoutAt = timeoutAt,
            immediateOutcome = frozenOutcome,
        )
        assertTrue(frozenAwait.hasImmediateOutcome)
        val frozenEncoded = pendingHierarchyJson.encodeToString<PendingAwaitRecord>(frozenAwait)
        val frozenElement = pendingHierarchyJson.parseToJsonElement(frozenEncoded).jsonObject
        assertTrue("immediate_outcome" in frozenElement)
        assertEquals(frozenAwait, pendingHierarchyJson.decodeFromString<PendingAwaitRecord>(frozenEncoded))
        assertEquals(frozenAwait, pendingHierarchyJson.decodeFromString<PendingRecord>(pendingHierarchyJson.encodeToString<PendingRecord>(frozenAwait)))

        val source = """
            {"type":"spawn_terminal_await","call_id":"spawn","item_id":"item_spawn",
             "arguments":{"cmd":"echo ready","name":"Run fixture","timeout":5},
             "terminal_id":"${terminalRef.value}","started_at":"$startedAt","timeout_at":"$timeoutAt"}
        """.trimIndent()
        val spawnWait: PendingAwaitRecord = pendingHierarchyJson.decodeFromString(source)
        assertEquals(timeoutAt, spawnWait.timeoutAt)
        assertFalse(spawnWait.hasImmediateOutcome)
        assertEquals(
            PendingSpawnTerminalAwait("spawn", ResponseItemId("item_spawn"), spawnArguments, terminalRef, startedAt, timeoutAt),
            assertIs<PendingSpawnTerminalAwait>(spawnWait),
        )
        assertEquals(
            pendingHierarchyJson.parseToJsonElement(source),
            pendingHierarchyJson.encodeToJsonElement(PendingAwaitRecord.serializer(), spawnWait),
        )
    }

    test("round trips pending spawn_terminal wire name without polymorphic action wrapper") {
        val pending = PendingSpawnTerminal(callId = "cmd", arguments = spawnArguments)
        val encoded = pendingHierarchyJson.encodeToString<PendingRecord>(pending)
        val element = pendingHierarchyJson.parseToJsonElement(encoded).jsonObject
        assertEquals(JsonPrimitive("spawn_terminal"), element["type"])
        assertEquals(null, element["action"])
        assertEquals("spawn_terminal", pending.toolName)
        assertEquals(pending, pendingHierarchyJson.decodeFromString<PendingRecord>(encoded))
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
