package io.github.stream29.kodex.agentturn.redis

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.AcpPromptScope
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

val redisTurnCodecTest by testSuite {
    val agent = AgentId(1)
    val key = RedisTurnKeys("test").controlsKey(agent)

    test("ACP routing rejects mismatched proofs, preserves raw JSON and reads legacy turns") {
        val big = 9_007_199_254_740_993L
        val lease = TurnLeaseId("owner")
        val legacy = """{"type":"active","leaseId":"owner","turnClock":"$big","phase":{"type":"running"}}"""
        assertEquals(TurnState.Active(lease, TurnClock(big)), decodeTurn(legacy, agent, key))
        val state = TurnState.Active(lease, TurnClock(big), promptSeq = Long.MAX_VALUE)
        assertEquals(state, decodeTurn(encodeTurn(state), agent, key))
        val p = AcpPromptScope(lease, TurnClock(big), Long.MAX_VALUE, "id", big, RevertClock(big))
        val c = TurnControl.AcpAwaitEvent("winner", p.epoch, AwaitId(big), lease, p.turnClock, p.promptSeq,
            EventOutcome.DeliveryFailed("reason"))
        val inner = encodeControl(c)
        val json = TurnControlJson.parseToJsonElement(inner).jsonObject
        for (field in listOf("targetEpoch", "turn_clock", "await_id")) assertEquals(JsonPrimitive("$big"), json[field])
        assertEquals(JsonPrimitive(Long.MAX_VALUE.toString()), json["prompt_seq"])
        fun seal(scope: AcpPromptScope) =
            """{"type":"sealed_winner","p":${encodeScope(scope)},"raw":${JsonPrimitive(inner)}}"""
        val deliveryId = (json["delivery_id"] as? JsonPrimitive)?.content
        assertEquals(QueuedControlEntry.Valid(seal(p), 2, c, p, deliveryId), decodeQueuedControlEntry(seal(p), 2, agent, key))
        assertIs<QueuedControlEntry.Corrupted>(decodeQueuedControlEntry(seal(p.copy(promptSeq = big)), 2, agent, key))
    }

    test("AwaitTimeout uses its wire type and preserves the exact epoch and call ID") {
        val timeout = TurnControl.AwaitTimeout(
            commandId = "await-timeout:9007199254740993:call",
            targetEpoch = RevertClock(9_007_199_254_740_993L),
            callId = "call",
            traceparent = "trace",
            enqueuedAtEpochMs = 123L,
        )
        val raw = encodeControl(timeout)
        val json = TurnControlJson.parseToJsonElement(raw).jsonObject
        assertEquals(JsonPrimitive("await_timeout"), json["type"])
        assertEquals(JsonPrimitive("9007199254740993"), json["targetEpoch"])
        assertEquals(JsonPrimitive("call"), json["call_id"])
        assertEquals(timeout, decodeControl(raw, agent, key))
    }

    test("BuiltinAwaitEvent encodes targetEpoch and await_id as exact decimal strings above 2^53") {
        val epoch = RevertClock(9_007_199_254_740_993L)
        val awaitId = AwaitId(9_007_199_254_740_997L)
        val event = TurnControl.BuiltinAwaitEvent(
            commandId = "wait:${awaitId.value}",
            targetEpoch = epoch,
            awaitId = awaitId,
            callId = "call-1",
            outcome = EventOutcome.Occurred(
                eventId = "agent:5:completed:0",
                occurredAt = Instant.fromEpochSeconds(1_700_000_000L),
                payloadJson = """{"outcome":"success"}""",
                ownerAgentId = AgentId(1),
            ),
        )
        val raw = encodeControl(event)
        val json = TurnControlJson.parseToJsonElement(raw).jsonObject
        assertEquals(JsonPrimitive("builtin_await_event"), json["type"])
        assertEquals(JsonPrimitive("9007199254740993"), json["targetEpoch"])
        assertEquals(JsonPrimitive("9007199254740997"), json["await_id"])
        assertEquals(event, decodeControl(raw, agent, key))
    }

    test("BuiltinAwaitEvent round-trips Long.MAX_VALUE await_id and targetEpoch across all EventOutcome variants") {
        val maxEpoch = RevertClock(Long.MAX_VALUE)
        val maxAwaitId = AwaitId(Long.MAX_VALUE)
        val outcomes = listOf(
            EventOutcome.Occurred(
                eventId = "agent:5:completed:0",
                occurredAt = Instant.fromEpochSeconds(1_700_000_000L, 123_456_000L),
                payloadJson = """{"outcome":"success"}""",
                ownerAgentId = AgentId(1),
            ),
            EventOutcome.TimedOut(
                eventId = "await:${maxAwaitId.value}:timeout",
                occurredAt = Instant.fromEpochSeconds(1_700_000_010L),
            ),
            EventOutcome.Retired(
                eventId = "agent:9:stopped:1",
                reason = "AGENT_DELETED",
            ),
            EventOutcome.DeliveryFailed(
                reason = "wait_delivery_unresolved",
            ),
        )
        for ((index, outcome) in outcomes.withIndex()) {
            val event = TurnControl.BuiltinAwaitEvent(
                commandId = "wait:${maxAwaitId.value}:$index",
                targetEpoch = maxEpoch,
                awaitId = maxAwaitId,
                callId = "call-$index",
                outcome = outcome,
            )
            val raw = encodeControl(event)
            val json = TurnControlJson.parseToJsonElement(raw).jsonObject
            assertEquals(JsonPrimitive("builtin_await_event"), json["type"])
            assertEquals(JsonPrimitive(Long.MAX_VALUE.toString()), json["targetEpoch"])
            assertEquals(JsonPrimitive(Long.MAX_VALUE.toString()), json["await_id"])
            assertEquals(event, decodeControl(raw, agent, key))
        }
    }

    test("decodeQueuedControlEntry isolates corrupted elements and recovers best-effort commandId and awaitId") {
        val badRaw = """{"type":"builtin_await_event","commandId":"wait:88","await_id":"88","broken":true}"""
        val entry = assertIs<QueuedControlEntry.Corrupted>(decodeQueuedControlEntry(badRaw, 0, agent, key))
        assertEquals(badRaw, entry.rawToken)
        assertEquals(0, entry.index)
        assertEquals("wait:88", entry.commandId)
        assertEquals(AwaitId(88L), entry.awaitId)

        val retryRaw = """{"type":"builtin_await_event","commandId":"wait-retry:9007199254740997:42","broken":true}"""
        val retryEntry = assertIs<QueuedControlEntry.Corrupted>(decodeQueuedControlEntry(retryRaw, 2, agent, key))
        assertEquals(retryRaw, retryEntry.rawToken)
        assertEquals(2, retryEntry.index)
        assertEquals("wait-retry:9007199254740997:42", retryEntry.commandId)
        assertEquals(AwaitId(9_007_199_254_740_997L), retryEntry.awaitId)

        val garbage = "<<<not-json>>>"
        val garbageEntry = assertIs<QueuedControlEntry.Corrupted>(decodeQueuedControlEntry(garbage, 3, agent, key))
        assertEquals(garbage, garbageEntry.rawToken)
        assertEquals(3, garbageEntry.index)
        assertNull(garbageEntry.commandId)
        assertNull(garbageEntry.awaitId)
    }

    test("empty Steer events remain invalid for admissions and stored controls") {
        val emptySteer = TurnControl.Steer("empty", events = emptyList())
        assertFailsWith<IllegalArgumentException> { controlFingerprint(emptySteer) }
        val failure = assertFailsWith<IllegalStateException> { decodeControl(encodeControl(emptySteer), agent, key) }
        assertIs<IllegalArgumentException>(failure.cause)
    }
}
