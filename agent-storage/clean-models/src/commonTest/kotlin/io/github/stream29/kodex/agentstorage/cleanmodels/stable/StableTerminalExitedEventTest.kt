package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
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

private val terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
private val terminalType = AgentCommitType.EventTerminalExited

val stableTerminalExitedEventTest by testSuite {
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
            """{"type":"event_terminal_exited","session_id":37,"name":"Run fixture","command":"fixture","exit_code":7}"""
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
                """{"type":"event_terminal_exited","name":"Run fixture","command":"fixture","status":"disconnected"}""",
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
