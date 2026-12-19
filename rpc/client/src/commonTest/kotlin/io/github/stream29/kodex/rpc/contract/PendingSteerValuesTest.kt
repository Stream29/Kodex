package io.github.stream29.kodex.rpc.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val pendingSteerValuesTest by testSuite {
    val serializer = ListSerializer(AgentCommit.Steerable.serializer())
    val user = StableUserMessage(listOf(ContentItem.InputText("用户补充\nnext")))

    test("all existing steer variants preserve fields order and duplicates") {
        val queue = listOf(
            user,
            Work.Event.AwaitTimedOut(eventIds = listOf("example")),
            Work.Event.DynamicEventObserved("example", "Observed"),
            StableTerminalExitedEvent(1, "Build", "build", 0),
            StableAgentMessage("sender", "receiver", listOf(AgentMessageInputContent.InputText("Hello"))),
            user,
        )
        assertEquals(queue, Json.decodeFromString(serializer, Json.encodeToString(serializer, queue)))
    }

    test("an empty queue is a value and not an absent snapshot") {
        assertEquals("[]", Json.encodeToString(serializer, emptyList()))
        assertEquals(emptyList(), Json.decodeFromString(serializer, "[]"))
        assertFailsWith<SerializationException> {
            Json.decodeFromString(serializer, "null")
        }
    }

    test("unknown steer types are rejected rather than silently dropped") {
        assertFailsWith<SerializationException> {
            Json.decodeFromString(serializer, """[{"type":"unknown_steer"}]""")
        }
    }
}
