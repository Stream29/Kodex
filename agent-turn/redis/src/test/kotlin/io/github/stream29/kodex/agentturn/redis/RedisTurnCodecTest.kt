package io.github.stream29.kodex.agentturn.redis

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

val redisTurnCodecTest by testSuite {
    val agent = AgentId(1)
    val key = RedisTurnKeys("test").controlsKey(agent)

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

    test("empty Steer events remain invalid for admissions and stored controls") {
        val emptySteer = TurnControl.Steer("empty", events = emptyList())
        assertFailsWith<IllegalArgumentException> { controlFingerprint(emptySteer) }
        val failure = assertFailsWith<IllegalStateException> { decodeControl(encodeControl(emptySteer), agent, key) }
        assertIs<IllegalArgumentException>(failure.cause)
    }
}
