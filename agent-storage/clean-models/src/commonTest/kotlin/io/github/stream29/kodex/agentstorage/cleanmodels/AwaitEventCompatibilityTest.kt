package io.github.stream29.kodex.agentstorage.cleanmodels

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Instant

val awaitEventCompatibilityTest by testSuite {
    test("historical integer and new opaque terminal identifiers decode in pending and stable history") {
        val stableType = AgentCommitType.ToolAwaitEvent
        val ref = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        for ((id, legacy) in listOf("\"session_id\":7" to true, "\"terminal_id\":\"${ref.value}\"" to false)) {
            val args = """{"name":"Wait for terminal","events":[{"type":"terminal_exited",$id}]}"""
            val pending = OpenAiJsonCodec.decodeFromString(
                PendingAwait.serializer(), """{"call_id":"fixture","arguments":$args}""",
            )
            val stable = assertIs<StableAwait>(stableType.decodePayloadJson(
                """{"type":"await_event_tool_event","call_id":"fixture","arguments":$args,"result":{"type":"output","value":{"timestamp":"2026-12-06T00:00:00Z"}}}""",
            ))
            assertEquals(pending.arguments, stable.arguments)
            val target = assertIs<AwaitEventInput.TerminalExited>(pending.arguments.events.single())
            assertEquals(if (legacy) 7 else null, target.sessionId)
            assertEquals(if (legacy) emptySet() else setOf(ref), pending.arguments.terminalIds)
            assertEquals(stable, stableType.decodePayloadJson(stable.encodePayloadJson()))
            assertEquals(pending, OpenAiJsonCodec.decodeFromString(
                PendingAwait.serializer(), OpenAiJsonCodec.encodeToString(PendingAwait.serializer(), pending),
            ))
        }
    }

    test("historical duplicate events and timeouts survive pending, stable, and snapshot round trips") {
        val args = """
            {"name":"Wait for work","events":[
                {"type":"user_message"},{"type":"user_message"},{"type":"user_message"},
                {"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},
                {"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},
                {"type":"timeout","duration_ms":5000},{"type":"timeout","duration_ms":250}
            ]}
        """.trimIndent()
        val pendingFields =
            """"call_id":"fixture","arguments":$args,"timeout_at":"2026-12-06T00:00:00.250Z","armed_for_agent_id":4"""
        val pending = OpenAiJsonCodec.decodeFromString(PendingAwait.serializer(), "{$pendingFields}")
        val stableType = AgentCommitType.ToolAwaitEvent
        val stable = assertIs<StableAwait>(stableType.decodePayloadJson(
            """{"type":"await_event_tool_event","call_id":"fixture","arguments":$args,"result":{"type":"failure","message":"fixture"}}""",
        ))
        val snapshotType = AgentCommitType.UnstableSnapshot
        val snapshot = assertIs<UnstableSnapshot>(snapshotType.decodePayloadJson(
            """[{"type":"await_event",$pendingFields}]""",
        ))

        val exit = AwaitEventInput.TerminalExited(EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"))
        assertEquals(
            List(3) { AwaitEventInput.UserMessage } + listOf(exit, exit, AwaitEventInput.Timeout(5000), AwaitEventInput.Timeout(250)),
            pending.arguments.events,
        )
        assertEquals(Instant.parse("2026-12-06T00:00:00.250Z"), pending.timeoutAt)
        assertEquals(pending.timeoutAt, pending.arguments.timeoutAt(Instant.parse("2026-12-06T00:00:00Z")))
        assertEquals(pending.arguments, stable.arguments)
        assertEquals(pending, snapshot.events.single())
        assertEquals(pending, OpenAiJsonCodec.decodeFromString(
            PendingAwait.serializer(), OpenAiJsonCodec.encodeToString(PendingAwait.serializer(), pending),
        ))
        assertEquals(stable, stableType.decodePayloadJson(stable.encodePayloadJson()))
        assertEquals(snapshot, snapshotType.decodePayloadJson(snapshot.encodePayloadJson()))
    }

    test("old pending and stable await arguments require migration before decoding") {
        val legacy = listOf(
            "{}",
            """{"terminals":[]}""",
            """{"terminals":[7,9]}""",
            """{"events":[{"type":"user_message"}]}""",
            """{"name":null,"events":[{"type":"user_message"}]}""",
        )
        for (args in legacy) {
            assertFailsWith<IllegalArgumentException> {
                AgentCommitType.ToolAwaitEvent.decodePayloadJson(
                    """{"type":"await_event_tool_event","call_id":"fixture","arguments":$args,"result":{"type":"failure","message":"fixture"}}""",
                )
            }
            assertFailsWith<IllegalArgumentException> {
                OpenAiJsonCodec.decodeFromString(PendingAwait.serializer(), """{"call_id":"fixture","arguments":$args}""")
            }
        }
        val compatible = """{"name":"Wait for input","events":[{"type":"user_message"}]}"""
        val stable = assertIs<StableAwait>(AgentCommitType.ToolAwaitEvent.decodePayloadJson(
            """{"type":"await_event_tool_event","call_id":"fixture","arguments":$compatible,"result":{"type":"failure","message":"fixture"}}""",
        ))
        assertEquals("Wait for input", stable.arguments.name)
    }

    test("persisted deadline and arming round-trip cleanly") {
        val encoded = """[{"type":"await_event","call_id":"fixture","arguments":{"name":"Wait for deadline","events":[{"type":"timeout","duration_ms":1000}]},"timeout_at":"2026-11-17T00:00:01Z","armed_for_agent_id":4}]"""
        val snapshot = assertIs<UnstableSnapshot>(AgentCommitType.UnstableSnapshot.decodePayloadJson(encoded))
        val pending = assertIs<PendingAwait>(snapshot.events.single())
        assertEquals(Instant.parse("2026-11-17T00:00:01Z"), pending.timeoutAt)
        assertEquals(AgentId(4), pending.armedForAgentId)
        assertEquals(snapshot, AgentCommitType.UnstableSnapshot.decodePayloadJson(snapshot.encodePayloadJson()))
        assertFailsWith<IllegalArgumentException> {
            AgentCommitType.UnstableSnapshot.decodePayloadJson(encoded.replace(""","timeout_at":"2026-11-17T00:00:01Z","armed_for_agent_id":4""", ""))
        }
    }
}
