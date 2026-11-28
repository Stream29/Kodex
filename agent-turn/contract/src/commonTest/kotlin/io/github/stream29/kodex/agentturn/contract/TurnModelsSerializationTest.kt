package io.github.stream29.kodex.agentturn.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val turnModelsSerializationTest by testSuite {
    test("TurnState stateKind, isCancelling, isActive, and JSON round-trip") {
        val states = listOf(
            Triple(TurnState.NotActive, "NotActive", Pair(false, false)),
            Triple(TurnState.RequestLlm.Streaming(epoch = 1, latestIndex = 0), "RequestLlm.Streaming", Pair(false, true)),
            Triple(
                TurnState.RequestLlm.Streaming(
                    epoch = 2,
                    latestIndex = 5,
                    streamingType = TurnStreamingType.AssistantMessage,
                    flowId = "flow-123",
                ),
                "RequestLlm.Streaming",
                Pair(false, true),
            ),
            Triple(TurnState.RequestLlm.Steered(epoch = 2, latestIndex = 5), "RequestLlm.Steered", Pair(false, true)),
            Triple(TurnState.RequestLlm.Cancelling(epoch = 2, latestIndex = 5), "RequestLlm.Cancelling", Pair(true, true)),
            Triple(TurnState.ExecuteTool.Dispatched(epoch = 2, latestIndex = 6), "ExecuteTool.Dispatched", Pair(false, true)),
            Triple(TurnState.ExecuteTool.Executing(epoch = 2, latestIndex = 6), "ExecuteTool.Executing", Pair(false, true)),
            Triple(TurnState.ExecuteTool.Cancelling(epoch = 2, latestIndex = 6), "ExecuteTool.Cancelling", Pair(true, true)),
            Triple(TurnState.Compacting.Running(epoch = 3, latestIndex = 10), "Compacting.Running", Pair(false, true)),
            Triple(TurnState.Compacting.Cancelling(epoch = 3, latestIndex = 10), "Compacting.Cancelling", Pair(true, true)),
        )

        for ((state, expectedKind, flags) in states) {
            val (expectedCancelling, expectedActive) = flags
            assertEquals(expectedKind, state.stateKind)
            assertEquals(expectedCancelling, state.isCancelling)
            assertEquals(expectedActive, state.isActive)

            val encoded = TurnControlJson.encodeToString(TurnState.serializer(), state)
            val decoded = TurnControlJson.decodeFromString(TurnState.serializer(), encoded)
            assertEquals(state, decoded)
        }
    }

    test("TurnControl polymorphic serialization round-trip including AgentCommit.Steerable") {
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
        val settingsA = KodexAgentSettings(model = OpenAiModelId("gpt-5"))
        val settingsB = KodexAgentSettings(model = OpenAiModelId("gpt-5-mini"), name = "updated")

        val controls: List<TurnControl> = listOf(
            TurnControl.Steer(
                commandId = "cmd-steer",
                targetEpoch = 4L,
                events = listOf<AgentCommit.Steerable>(userMsg, agentMsg, terminalEvt),
            ),
            TurnControl.Resume(commandId = "cmd-resume", targetEpoch = null),
            TurnControl.Compact(commandId = "cmd-compact", targetEpoch = 0L),
            TurnControl.ClearPending(commandId = "cmd-clear", targetEpoch = 2L),
            TurnControl.RevertTo(
                commandId = "cmd-revert",
                targetEpoch = 5L,
                expectedEpoch = 5L,
                untilExclusive = 12,
                replyNeeded = true,
            ),
            TurnControl.UpdateSettings(
                commandId = "cmd-settings",
                targetEpoch = null,
                expectedSettings = settingsA,
                newSettings = settingsB,
                replyNeeded = true,
            ),
            TurnControl.AppendUserMessage(
                commandId = "cmd-user",
                targetEpoch = 6L,
                commit = userMsg,
                replyNeeded = true,
            ),
            TurnControl.CompleteAwait(
                commandId = "cmd-await",
                targetEpoch = 7L,
                callId = "call-1",
                reason = "event_fired",
            ),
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

    test("TurnControlReply, TurnWakeupEvent, TurnLease, and WatchdogEntry round-trip") {
        val reply = TurnControlReply(ok = true, newEpoch = 9L, latestIndex = 42)
        assertEquals(
            reply,
            TurnControlJson.decodeFromString(
                TurnControlReply.serializer(),
                TurnControlJson.encodeToString(TurnControlReply.serializer(), reply),
            ),
        )

        val errReply = TurnControlReply(ok = false, errorCode = "CONFLICT", errorMessage = "epoch mismatch")
        assertEquals(
            errReply,
            TurnControlJson.decodeFromString(
                TurnControlReply.serializer(),
                TurnControlJson.encodeToString(TurnControlReply.serializer(), errReply),
            ),
        )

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
