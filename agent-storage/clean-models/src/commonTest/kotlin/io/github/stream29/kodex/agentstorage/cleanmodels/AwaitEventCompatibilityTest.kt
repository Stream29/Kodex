package io.github.stream29.kodex.agentstorage.cleanmodels

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
            assertEquals(if (legacy) setOf(7) else emptySet(), pending.arguments.legacyTerminalIds)
            assertEquals(if (legacy) emptySet() else setOf(ref), pending.arguments.terminalIds)
            assertEquals(stable, stableType.decodePayloadJson(stable.encodePayloadJson()))
            assertEquals(pending, OpenAiJsonCodec.decodeFromString(
                PendingAwait.serializer(), OpenAiJsonCodec.encodeToString(PendingAwait.serializer(), pending),
            ))
        }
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

    test("persisted deadline and arming round-trip without reaching model arguments") {
        val encoded = """[{"type":"await_event","call_id":"fixture","arguments":{"name":"Wait for deadline","events":[{"type":"timeout","duration_ms":1000}]},"timeout_at":"2026-11-17T00:00:01Z","armed_for_agent_id":4}]"""
        val snapshot = assertIs<UnstableSnapshot>(AgentCommitType.UnstableSnapshot.decodePayloadJson(encoded))
        val pending = assertIs<PendingAwait>(snapshot.events.single())
        assertEquals(Instant.parse("2026-11-17T00:00:01Z"), pending.timeoutAt)
        assertEquals(AgentId(4), pending.armedForAgentId)
        val providerArgs = assertIs<ResponseItem.FunctionCall>(pending.toResponseHistoryItems().single()).arguments
        assertEquals(setOf("name", "events"), OpenAiJsonCodec.parseToJsonElement(providerArgs).jsonObject.keys)
        assertFalse("timeout_at" in providerArgs)
        assertFalse("armed_for_agent_id" in providerArgs)
        assertFailsWith<IllegalArgumentException> {
            AgentCommitType.UnstableSnapshot.decodePayloadJson(encoded.replace(""","timeout_at":"2026-11-17T00:00:01Z","armed_for_agent_id":4""", ""))
        }
    }

    test("ACP turn anchors are optional in storage and never forwarded to model arguments") {
        val payload = """[{"type":"await_event","call_id":"fixture","arguments":{"name":"Wait for ACP","events":[{"type":"acp_session_stopped","acp_session_id":5}]}}]"""
        val type = AgentCommitType.UnstableSnapshot
        val snapshot = assertIs<UnstableSnapshot>(type.decodePayloadJson(payload))
        val pending = assertIs<PendingAwait>(snapshot.events.single())
        assertEquals(emptyMap(), pending.acpTargets)
        assertFalse("acp_targets" in snapshot.encodePayloadJson())

        val anchored = pending.copy(acpTargets = mapOf(5 to "turn-1"))
        val anchoredSnapshot = UnstableSnapshot(listOf(anchored))
        assertEquals(anchoredSnapshot, type.decodePayloadJson(anchoredSnapshot.encodePayloadJson()))
        val providerArgs = assertIs<ResponseItem.FunctionCall>(anchored.toResponseHistoryItems().single()).arguments
        assertEquals(setOf("name", "events"), OpenAiJsonCodec.parseToJsonElement(providerArgs).jsonObject.keys)
        assertFalse("turn-1" in providerArgs)
    }
}
