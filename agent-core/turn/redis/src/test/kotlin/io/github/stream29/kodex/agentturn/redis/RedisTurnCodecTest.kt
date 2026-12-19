package io.github.stream29.kodex.agentturn.redis

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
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

    test("turn clocks and prompt sequence retain Long precision") {
        val big = 9_007_199_254_740_993L
        val lease = TurnLeaseId("owner")
        val legacy = """{"type":"active","leaseId":"owner","turnClock":"$big","phase":{"type":"running"}}"""
        assertEquals(TurnState.Active(lease, TurnClock(big)), decodeTurn(legacy, agent, key))
        val state = TurnState.Active(lease, TurnClock(big), promptSeq = Long.MAX_VALUE)
        assertEquals(state, decodeTurn(encodeTurn(state), agent, key))
        val command = TurnControl.AwaitTimeout("timeout", RevertClock(0), AwaitTimeoutAnchor.Acp(0, big, big))
        assertEquals(command, decodeControl(encodeControl(command), agent, key))
    }

    test("AwaitTimeout uses its wire type and preserves the exact epoch and call ID") {
        val timeout = TurnControl.AwaitTimeout(
            commandId = "await-timeout:9007199254740993:call",
            targetEpoch = RevertClock(9_007_199_254_740_993L),
            anchor = AwaitTimeoutAnchor.Builtin(9_007_199_254_740_993L, "call"),
            traceparent = "trace",
            enqueuedAtEpochMs = 123L,
        )
        val raw = encodeControl(timeout)
        val json = TurnControlJson.parseToJsonElement(raw).jsonObject
        assertEquals(JsonPrimitive("await_timeout"), json["type"])
        assertEquals(JsonPrimitive("9007199254740993"), json["targetEpoch"])
        assertEquals(timeout, decodeControl(raw, agent, key))
    }

    test("corrupt queue entries retain the command identity") {
        val raw = """{"type":"await_timeout","commandId":"broken"}"""
        val entry = assertIs<QueuedControlEntry.Corrupted>(decodeQueuedControlEntry(raw, 0, agent, key))
        assertEquals("broken", entry.commandId)
    }

    test("empty Steer events remain invalid for admissions and stored controls") {
        val emptySteer = TurnControl.Steer("empty", events = emptyList())
        assertFailsWith<IllegalArgumentException> { controlFingerprint(emptySteer) }
        val failure = assertFailsWith<IllegalStateException> { decodeControl(encodeControl(emptySteer), agent, key) }
        assertIs<IllegalArgumentException>(failure.cause)
    }
}
