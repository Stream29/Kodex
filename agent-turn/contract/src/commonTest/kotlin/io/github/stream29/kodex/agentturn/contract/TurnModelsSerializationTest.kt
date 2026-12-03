package io.github.stream29.kodex.agentturn.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val turnModelsSerializationTest by testSuite {
    test("TurnLeaseState JSON round-trip") {
        val states = listOf(
            TurnLeaseState(turnId = "turn-1", cancelling = false),
            TurnLeaseState(turnId = "turn-2", cancelling = true),
        )
        for (state in states) {
            val encoded = TurnControlJson.encodeToString(TurnLeaseState.serializer(), state)
            val decoded = TurnControlJson.decodeFromString(TurnLeaseState.serializer(), encoded)
            assertEquals(state, decoded)
        }
    }

    test("TurnControl polymorphic serialization round-trip including AgentCommit.Steerable and 64-bit targetEpoch") {
        val userMsg = StableUserMessage(content = listOf(ContentItem.InputText("hello steer")))
        val agentMsg = StableAgentMessage(
            author = "agent-1",
            recipient = "agent-2",
            content = listOf(AgentMessageInputContent.InputText("ping")),
        )
        val terminalEvt = StableTerminalExitedEvent(
            sessionId = 7,
            name = "build",
            command = "gradle test",
            exitCode = 0,
        )

        val controls: List<TurnControl> = listOf(
            TurnControl.Steer(
                commandId = "cmd-steer",
                targetEpoch = 9_007_199_254_740_993L,
                events = listOf<AgentCommit.Steerable>(userMsg, agentMsg, terminalEvt),
            ),
            TurnControl.Resume(commandId = "cmd-resume", targetEpoch = null),
            TurnControl.Resume(commandId = "cmd-resume-ep", targetEpoch = 4L),
        )

        for (control in controls) {
            val encoded = TurnControlJson.encodeToString(TurnControl.serializer(), control)
            val decoded = TurnControlJson.decodeFromString(TurnControl.serializer(), encoded)
            assertEquals(control, decoded)
            if (control.targetEpoch != null) {
                assertTrue(encoded.contains("\"targetEpoch\":${control.targetEpoch}"), encoded)
            } else {
                assertFalse(encoded.contains("\"targetEpoch\""), encoded)
            }
        }
    }

    test("TurnWakeupEvent, TurnLease, and WatchdogEntry round-trip") {
        val wakeup = TurnWakeupEvent(agentId = AgentId(17))
        assertEquals(
            wakeup,
            TurnControlJson.decodeFromString(
                TurnWakeupEvent.serializer(),
                TurnControlJson.encodeToString(TurnWakeupEvent.serializer(), wakeup),
            ),
        )

        val lease = TurnLease(turnId = "turn-1", deadlineEpochMs = 123456L)
        assertEquals(
            lease,
            TurnControlJson.decodeFromString(
                TurnLease.serializer(),
                TurnControlJson.encodeToString(TurnLease.serializer(), lease),
            ),
        )

        val watchdog = WatchdogEntry(agentId = AgentId(3), expectedDeadlineMs = 999999L)
        assertEquals(
            watchdog,
            TurnControlJson.decodeFromString(
                WatchdogEntry.serializer(),
                TurnControlJson.encodeToString(WatchdogEntry.serializer(), watchdog),
            ),
        )
    }
}
