package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

val turnModelsSerializationTest by testSuite {
    test("queued sparse Responses choices retain omission and raw effort identity") {
        val patch = ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch(
            providerId = "gateway", reasoningEffort = ReasoningEffort.Custom("ultra"),
        )
        val command = TurnControl.ReconfigureExecution("select", RevertClock(2), patch, resume = false)
        val wire = TurnControlJson.encodeToString(TurnControl.serializer(), command)
        assertEquals(command, TurnControlJson.decodeFromString(TurnControl.serializer(), wire))
        assertNotEquals(command.canonicalIdentity(), command.copy(intent = patch.copy(serviceTier = ServiceTier.Default)).canonicalIdentity())
        assertNotEquals(command.canonicalIdentity(), command.copy(intent = patch.copy(reasoningEffort = ReasoningEffort.Max)).canonicalIdentity())
    }

    test("TurnState JSON round-trip") {
        val states = listOf(
            TurnState.Active(leaseId = TurnLeaseId("turn-1")),
            TurnState.Active(leaseId = TurnLeaseId("turn-2"), phase = TurnPhase.Cancelling()),
        )
        for (state in states) {
            val encoded = TurnControlJson.encodeToString(TurnState.serializer(), state)
            val decoded = TurnControlJson.decodeFromString(TurnState.serializer(), encoded)
            assertEquals(state, decoded)
        }
    }

    test("TurnWorkBoundary is excluded from TurnState wire format and enforces CAS constraints") {
        val lease = TurnLeaseId("boundary-turn")
        val bigEpoch = RevertClock(9_007_199_254_740_993L)
        val bigIndex = 9_007_199_254_740_995L
        val bigTail = 9_007_199_254_740_994L
        assertFailsWith<IllegalArgumentException> {
            TurnState.Active(lease, workBoundary = TurnWorkBoundary(bigEpoch, bigIndex))
        }
        assertFailsWith<IllegalArgumentException> { TurnWorkBoundary(bigEpoch, -1L) }
        assertFailsWith<IllegalArgumentException> { TurnWorkBoundary(bigEpoch, 0L, -1L) }

        val unbound = TurnState.Active(lease)
        val boundClock = TurnState.Active(lease, turnClock = TurnClock(7L))
        val bounded = boundClock.copy(workBoundary = TurnWorkBoundary(bigEpoch, bigIndex, bigTail))
        val encoded = TurnControlJson.encodeToString(TurnState.serializer(), bounded)
        assertFalse("workBoundary" in TurnControlJson.parseToJsonElement(encoded).jsonObject)
        assertEquals(boundClock, TurnControlJson.decodeFromString(TurnState.serializer(), encoded))

        assertTrue(canTransitionTurnState(unbound, boundClock))
        assertTrue(canTransitionTurnState(boundClock, bounded))
        assertTrue(canTransitionTurnState(bounded, bounded.copy(workBoundary = TurnWorkBoundary(bigEpoch, bigIndex, 3L))))
        assertTrue(canTransitionTurnState(bounded, bounded.copy(workBoundary = TurnWorkBoundary(bigEpoch, bigIndex, null))))
        assertTrue(canTransitionTurnState(bounded, bounded.copy(phase = TurnPhase.ExecuteTool)))
        assertFalse(canTransitionTurnState(bounded, boundClock))
        assertFalse(canTransitionTurnState(bounded, bounded.copy(workBoundary = TurnWorkBoundary(RevertClock(bigEpoch.value + 1L), bigIndex))))
        assertFalse(canTransitionTurnState(bounded, bounded.copy(workBoundary = TurnWorkBoundary(bigEpoch, bigIndex + 1L))))
        assertFalse(canTransitionTurnState(bounded, bounded.copy(leaseId = TurnLeaseId("other"))))
        assertFalse(canTransitionTurnState(bounded, bounded.copy(turnClock = TurnClock(8L))))
        assertFalse(canTransitionTurnState(bounded, bounded.copy(phase = TurnPhase.Cancelling())))

        val stopping = unbound.copy(phase = TurnPhase.Cancelling())
        val proposed = stopping.copy(turnClock = TurnClock(bigTail))
        val failed = TurnPhase.Cancelling(TurnStopReason.Failed("failure"))
        val drain = MainTrackFrontier(bigEpoch, TurnClock(6L), bigIndex)
        assertTrue(canTransitionTurnState(stopping, proposed))
        assertFalse(canTransitionTurnState(unbound, proposed))
        assertFalse(canTransitionTurnState(stopping, boundClock))
        assertFalse(canTransitionTurnState(stopping, proposed.copy(leaseId = TurnLeaseId("other"))))
        assertFalse(canTransitionTurnState(stopping, proposed.copy(phase = failed)))
        assertFalse(canTransitionTurnState(stopping.copy(phase = failed), proposed.copy(phase = failed)))
        assertFalse(canTransitionTurnState(stopping, proposed.copy(workBoundary = bounded.workBoundary)))
        assertFalse(canTransitionTurnState(stopping, proposed.copy(geminiDrainFrontier = drain)))
        assertFalse(canTransitionTurnState(stopping.copy(geminiDrainFrontier = drain), proposed.copy(geminiDrainFrontier = drain)))
        assertFalse(canTransitionTurnState(proposed, proposed.copy(turnClock = TurnClock(8L))))
        assertFalse(canTransitionTurnState(stopping, stopping))
        assertFalse(canTransitionTurnState(stopping, stopping.copy(turnClock = TurnClock(0L))))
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
            TurnControl.Revert("revert", RevertClock(0), Int.MAX_VALUE + 9L, resume = false),
            TurnControl.Steer(
                commandId = "cmd-steer",
                targetEpoch = RevertClock(9_007_199_254_740_993L),
                events = listOf<AgentCommit.Steerable>(userMsg, agentMsg, terminalEvt),
            ),
            TurnControl.Resume(commandId = "cmd-resume", targetEpoch = null),
            TurnControl.Resume(commandId = "cmd-resume-ep", targetEpoch = RevertClock(4L)),
            TurnControl.ProgressNote(
                commandId = "cmd-progress",
                targetEpoch = RevertClock(9_007_199_254_740_993L),
                message = "Step 1 complete",
            ),
        )

        for (control in controls) {
            val encoded = TurnControlJson.encodeToString(TurnControl.serializer(), control)
            val decoded = TurnControlJson.decodeFromString(TurnControl.serializer(), encoded)
            assertEquals(control, decoded)
            val fields = TurnControlJson.parseToJsonElement(encoded).jsonObject
            assertEquals(control.targetEpoch?.let { JsonPrimitive(it.value) }, fields["targetEpoch"])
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
        assertEquals(JsonPrimitive(parent), TurnControlJson.parseToJsonElement(encoded).jsonObject["traceparent"])
        assertEquals(command.copy(traceparent = null, enqueuedAtEpochMs = null).canonicalIdentity(), command.canonicalIdentity())

        val wakeupJson = TurnControlJson.encodeToString(TurnWakeupEvent.serializer(), TurnWakeupEvent(AgentId(1)))
        assertFalse("traceparent" in TurnControlJson.parseToJsonElement(wakeupJson).jsonObject)

        val note = TurnControl.ProgressNote(
            commandId = "pn-1",
            targetEpoch = RevertClock(5L),
            message = "built",
            traceparent = parent,
            enqueuedAtEpochMs = 456L,
        )
        val noteJson = TurnControlJson.encodeToString(TurnControl.serializer(), note)
        assertEquals(JsonPrimitive("progress_note"), TurnControlJson.parseToJsonElement(noteJson).jsonObject["type"])
        assertEquals(note, TurnControlJson.decodeFromString(TurnControl.serializer(), noteJson))
        assertEquals(
            note.copy(traceparent = null, enqueuedAtEpochMs = null).canonicalIdentity(),
            note.canonicalIdentity(),
        )
        assertEquals(
            note.copy(traceparent = "other", enqueuedAtEpochMs = 999L).canonicalIdentity(),
            note.withQueueObservation("another", 1L).canonicalIdentity(),
        )
        assertNotEquals(note.canonicalIdentity(), note.copy(message = "different").canonicalIdentity())
        assertNotEquals(note.canonicalIdentity(), note.copy(targetEpoch = RevertClock(6L)).canonicalIdentity())
    }

    test("timeout controls require a matching anchor and accept the initial epoch") {
        for (anchor in listOf(AwaitTimeoutAnchor.Builtin(0, "call"), AwaitTimeoutAnchor.Acp(0, 3, 4))) {
            val control = TurnControl.AwaitTimeout("timeout", RevertClock(0), anchor)
            val encoded = TurnControlJson.encodeToString(TurnControl.serializer(), control)
            assertEquals(control, TurnControlJson.decodeFromString(TurnControl.serializer(), encoded))
            assertEquals(control.canonicalIdentity(), control.withQueueObservation("trace", 1L).canonicalIdentity())
            assertFailsWith<IllegalArgumentException> { control.copy(targetEpoch = RevertClock(1)) }
        }
    }

    test("Workspace round-trips as an execution configuration intent") {
        val patch = ExecutionConfigurationIntent.Workspace(AgentCwd("env-2", "/repo"))
        val serializer = ExecutionConfigurationIntent.serializer()
        val encoded = TurnControlJson.encodeToString(serializer, patch)
        val fields = TurnControlJson.parseToJsonElement(encoded).jsonObject
        assertEquals(JsonPrimitive("workspace"), fields["type"])
        assertEquals(
            JsonObject(mapOf("environmentId" to JsonPrimitive("env-2"), "path" to JsonPrimitive("/repo"))),
            fields.getValue("cwd").jsonObject,
        )
        assertEquals(patch, TurnControlJson.decodeFromString(serializer, encoded))
    }

    test("AutoCompactionTokenLimit round-trips set and clear and rejects non-positive values") {
        val serializer = ExecutionConfigurationIntent.serializer()
        for (limit in listOf(120_000L, null)) {
            val intent = ExecutionConfigurationIntent.AutoCompactionTokenLimit(limit)
            val encoded = TurnControlJson.encodeToString(serializer, intent)
            val fields = TurnControlJson.parseToJsonElement(encoded).jsonObject
            assertEquals(JsonPrimitive("auto_compaction_token_limit"), fields["type"])
            assertEquals(intent, TurnControlJson.decodeFromString(serializer, encoded))
        }
        assertFailsWith<IllegalArgumentException> { ExecutionConfigurationIntent.AutoCompactionTokenLimit(0L) }
        assertFailsWith<IllegalArgumentException> { ExecutionConfigurationIntent.AutoCompactionTokenLimit(-1L) }
    }

    test("AcpOptions round-trips set and unset overrides in one patch") {
        val patch = ExecutionConfigurationIntent.RunnerPatch.AcpOptions(
            mapOf("model" to "new-model", "old-override" to null),
        )
        val serializer = ExecutionConfigurationIntent.serializer()
        val encoded = TurnControlJson.encodeToString(serializer, patch)
        val fields = TurnControlJson.parseToJsonElement(encoded).jsonObject
        assertEquals(JsonPrimitive("acp_options"), fields["type"])
        assertEquals(
            JsonObject(mapOf("model" to JsonPrimitive("new-model"), "old-override" to JsonNull)),
            fields.getValue("overrides").jsonObject,
        )
        assertEquals(patch, TurnControlJson.decodeFromString(serializer, encoded))
    }

    test("The former environment-only patch is no longer accepted") {
        assertFailsWith<SerializationException> {
            TurnControlJson.decodeFromString(
                ExecutionConfigurationIntent.serializer(),
                """{"type":"environment","value":"env-2"}""",
            )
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

        val lease = TurnLease(leaseId = TurnLeaseId("turn-1"), deadlineEpochMs = 123456L, ttlMs = 5_000L)
        assertEquals(
            lease,
            TurnControlJson.decodeFromString(
                TurnLease.serializer(),
                TurnControlJson.encodeToString(TurnLease.serializer(), lease),
            ),
        )
        assertFailsWith<IllegalArgumentException> { TurnLease(TurnLeaseId("turn-1"), 123456L, ttlMs = 0L) }
        assertFailsWith<IllegalArgumentException> { TurnLease(TurnLeaseId("turn-1"), 123456L, ttlMs = -10L) }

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

    test("ControlAdmission distinguishes initial acceptance from idempotent duplicates and conflicts") {
        assertTrue(ControlAdmission.Accepted.isAccepted)
        assertTrue(ControlAdmission.AlreadyAccepted.isAccepted)
        assertFalse(ControlAdmission.PayloadConflict.isAccepted)
        for (admission in ControlAdmission.entries) {
            val encoded = TurnControlJson.encodeToString(ControlAdmission.serializer(), admission)
            assertEquals(admission, TurnControlJson.decodeFromString(ControlAdmission.serializer(), encoded))
        }
        for (scope in ControlDeduplicationScope.entries) {
            assertEquals(scope, ControlDeduplicationScope.fromWireName(scope.wireName))
            val encoded = TurnControlJson.encodeToString(ControlDeduplicationScope.serializer(), scope)
            assertEquals("\"${scope.wireName}\"", encoded)
            assertEquals(scope, TurnControlJson.decodeFromString(ControlDeduplicationScope.serializer(), encoded))
        }
        assertFailsWith<IllegalArgumentException> { ControlDeduplicationScope.fromWireName("other") }

    }

    test("StopResult round-trips") {
        for (result in StopResult.entries) {
            val encoded = TurnControlJson.encodeToString(StopResult.serializer(), result)
            assertEquals(result, TurnControlJson.decodeFromString(StopResult.serializer(), encoded))
        }
    }

    test("ParkedStopLeasePrefix identifies only leases in the parked stop namespace") {
        assertEquals("parked-stop:", ParkedStopLeasePrefix)
        assertTrue(TurnLeaseId("${ParkedStopLeasePrefix}abc").isParkedStopLease())
        assertTrue(TurnLeaseId(ParkedStopLeasePrefix).isParkedStopLease())
        assertFalse(TurnLeaseId("parked-stop").isParkedStopLease())
        assertFalse(TurnLeaseId("prefix-${ParkedStopLeasePrefix}abc").isParkedStopLease())
        assertFalse(TurnLeaseId("regular-turn").isParkedStopLease())
    }
}
