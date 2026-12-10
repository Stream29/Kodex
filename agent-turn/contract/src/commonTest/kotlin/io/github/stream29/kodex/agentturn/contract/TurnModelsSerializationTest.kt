package io.github.stream29.kodex.agentturn.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val turnModelsSerializationTest by testSuite {
    test("TurnState JSON round-trip") {
        val states = listOf(
            TurnState.Active(leaseId = TurnLeaseId("turn-1")),
            TurnState.Active(leaseId = TurnLeaseId("turn-2"), phase = TurnPhase.Cancelling),
        )
        for (state in states) {
            val encoded = TurnControlJson.encodeToString(TurnState.serializer(), state)
            val decoded = TurnControlJson.decodeFromString(TurnState.serializer(), encoded)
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
                targetEpoch = RevertClock(9_007_199_254_740_993L),
                events = listOf<AgentCommit.Steerable>(userMsg, agentMsg, terminalEvt),
            ),
            TurnControl.Resume(commandId = "cmd-resume", targetEpoch = null),
            TurnControl.Resume(commandId = "cmd-resume-ep", targetEpoch = RevertClock(4L)),
        )

        for (control in controls) {
            val encoded = TurnControlJson.encodeToString(TurnControl.serializer(), control)
            val decoded = TurnControlJson.decodeFromString(TurnControl.serializer(), encoded)
            assertEquals(control, decoded)
            val targetEpoch = control.targetEpoch
            if (targetEpoch != null) {
                assertTrue(encoded.contains("\"targetEpoch\":${targetEpoch.value}"), encoded)
            } else {
                assertFalse(encoded.contains("\"targetEpoch\""), encoded)
            }
        }
    }

    test("traceparent queue compatibility, identity, and wakeups") {
        val legacy = "{\"type\":\"resume\",\"commandId\":\"legacy\",\"targetEpoch\":2}"
        val legacyDecoded = TurnControlJson.decodeFromString(TurnControl.serializer(), legacy)
        assertEquals(null, legacyDecoded.traceparent)

        val parent = "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01"
        val command = TurnControl.Resume("new", targetEpoch = RevertClock(2L), traceparent = parent, enqueuedAtEpochMs = 123L)
        val encoded = TurnControlJson.encodeToString(TurnControl.serializer(), command)
        assertEquals(command, TurnControlJson.decodeFromString(TurnControl.serializer(), encoded))
        assertTrue(encoded.contains("\"traceparent\":\"$parent\""))
        val oldReader = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        assertEquals(LegacyResume("new", 2L), oldReader.decodeFromString(LegacyResume.serializer(), encoded))
        assertEquals(command.copy(traceparent = null, enqueuedAtEpochMs = null).canonicalIdentity(), command.canonicalIdentity())

        val wakeupJson = TurnControlJson.encodeToString(TurnWakeupEvent.serializer(), TurnWakeupEvent(AgentId(1)))
        assertFalse(wakeupJson.contains("traceparent"))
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

        val lease = TurnLease(leaseId = TurnLeaseId("turn-1"), deadlineEpochMs = 123456L)
        assertEquals(
            lease,
            TurnControlJson.decodeFromString(
                TurnLease.serializer(),
                TurnControlJson.encodeToString(TurnLease.serializer(), lease),
            ),
        )

        val watchdog = WatchdogEntry(
            agentId = AgentId(3),
            expectedDeadlineMs = 999999L,
            claimId = "watchdog-claim",
            expiredTurn = null,
        )
        assertEquals(
            watchdog,
            TurnControlJson.decodeFromString(
                WatchdogEntry.serializer(),
                TurnControlJson.encodeToString(WatchdogEntry.serializer(), watchdog),
            ),
        )
    }
}

@kotlinx.serialization.Serializable
private data class LegacyResume(val commandId: String, val targetEpoch: Long?)
