package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertTrue
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

private val terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
private val terminalType = CommitType.WorkEvent

val stableTerminalExitedEventTest by testSuite {
    test("observed events and timeouts round-trip as steerable work and project only their notice") {
        val id = "agent:7:stopped:1"
        val events = listOf(
            Work.Event.DynamicEventObserved(id, "Agent stopped", JsonObject(mapOf("turn" to JsonPrimitive(1)))),
            Work.Event.DynamicEventObserved(id, "Agent stopped"),
            Work.Event.AwaitTimedOut("Wait for agent", listOf(id)),
            Work.Event.AwaitTimedOut(),
        )
        for (event in events) {
            val wire = event.encodePayloadJson()
            val fields = OpenAiJsonCodec.parseToJsonElement(wire).jsonObject
            val type = assertIs<JsonPrimitive>(fields["type"]).content
            assertTrue(type.startsWith("Work.Event."))
            assertEquals(CommitType.WorkEvent, event.commitType)
            assertEquals(event, CommitType.WorkEvent.decodePayloadJson(wire))
            assertEquals(event, OpenAiJsonCodec.decodeFromString(AgentCommit.Steerable.serializer(), wire))
            assertEquals(event, OpenAiJsonCodec.decodeFromString(WorkCommit.serializer(), wire))
            val expected = when (event) {
                is Work.Event.DynamicEventObserved -> {
                    assertEquals(JsonPrimitive(id), fields["event_id"])
                    assertEquals(event.payload, fields["payload"])
                    "Agent stopped"
                }
                is Work.Event.AwaitTimedOut -> {
                    assertTrue("event_ids" in fields)
                    if (event.eventIds.isEmpty()) "Event wait timed out" else "Event wait timed out for $id: Wait for agent"
                }
            }
            assertEquals(listOf(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText(expected)))),
                event.toResponseHistoryItems())
        }
    }

    test("timeout outcomes round-trip with a message and omit it when absent") {
        val json = Json { encodeDefaults = true }
        val serializer = EventOutcome.serializer()
        for (message in listOf(null, "Wait for build")) {
            val timeout = EventOutcome.TimedOut("await.timeout", Instant.fromEpochSeconds(123), message)
            val wire = json.encodeToJsonElement(serializer, timeout).jsonObject
            assertEquals(message?.let(::JsonPrimitive), wire["message"])
            assertEquals(timeout, json.decodeFromJsonElement(serializer, wire))
        }
    }

    test("legacy ACP timeout anchors retain ordered targets and decode missing targets") {
        val serializer = AwaitTimeoutAnchor.serializer()
        val anchor = AwaitTimeoutAnchor.Acp(0, 4, 1, listOf("agent:7:stopped:1", "agent:8:completed"))
        val encoded = OpenAiJsonCodec.encodeToString(serializer, anchor)
        assertEquals(anchor, OpenAiJsonCodec.decodeFromString(serializer, encoded))
        val decodedAnchor = OpenAiJsonCodec.decodeFromString(serializer,
            """{"type":"acp","revertClock":0,"turnClock":4,"promptSeq":1}""")
        assertEquals(emptyList(), assertIs<AwaitTimeoutAnchor.Acp>(decodedAnchor).eventIds)
    }

    test("terminal exit and disconnect preserve status and share their notice with Responses replay") {
        val exited = StableTerminalExitedEvent(
            terminalId = terminalId, sessionId = 37, name = "Run fixture", command = "fixture", exitCode = 7,
        )
        val disconnected = exited.copy(
            sessionId = null, status = StableTerminalExitedEvent.Status.Disconnected, exitCode = null,
        )
        val cases = listOf(
            Triple(exited, "exited", "exited with code 7"),
            Triple(disconnected, "disconnected", "disconnected (exit code unknown)"),
        )
        for ((event, wireStatus, outcome) in cases) {
            val source = event.encodePayloadJson()
            val encoded = OpenAiJsonCodec.parseToJsonElement(source).jsonObject
            assertEquals(JsonPrimitive(terminalId.value), encoded["terminal_id"])
            assertEquals(JsonPrimitive(wireStatus), encoded["status"])
            assertEquals(event.exitCode?.let(::JsonPrimitive), encoded["exit_code"])
            assertEquals(event, terminalType.decodePayloadJson(source))
            assertEquals(event, OpenAiJsonCodec.decodeFromString(AgentCommit.Steerable.serializer(), source))
            assertEquals("terminal ${terminalId.value} (Run fixture) $outcome: fixture", event.notice)
            assertResponsesNotice(event)
        }
    }

    test("legacy payloads without terminal_id or status decode as exited with their integer session ID") {
        val source =
            """{"type":"Work.Event.TerminalExited","session_id":37,"name":"Run fixture","command":"fixture","exit_code":7}"""
        val event = assertIs<StableTerminalExitedEvent>(terminalType.decodePayloadJson(source))
        assertEquals(StableTerminalExitedEvent(37, "Run fixture", "fixture", 7), event)
        assertEquals(StableTerminalExitedEvent.Status.Exited, event.status)
        assertNull(event.terminalId)
        assertEquals("terminal #37 (Run fixture) exited with code 7: fixture", event.notice)
        assertResponsesNotice(event)
    }

    test("rejects payloads with neither identifier and requires a valid intent name for opaque IDs") {
        assertFailsWith<IllegalArgumentException> {
            terminalType.decodePayloadJson(
                """{"type":"Work.Event.TerminalExited","name":"Run fixture","command":"fixture","status":"disconnected"}""",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            StableTerminalExitedEvent(terminalId = terminalId, name = "Run\nfixture", command = "fixture")
        }
    }
}

private fun assertResponsesNotice(event: StableTerminalExitedEvent) {
    val message = assertIs<ResponseItem.Message>((event as AgentCommit).toResponseHistoryItems().single())
    assertEquals(MessageRole.User, message.role)
    assertEquals(ContentItem.InputText(event.notice), message.content.single())
}
