package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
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
        val command = TurnControl.ReconfigureExecution("select", RevertClock(2), patch)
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

    test("ClearPending defaults to including awaits on the legacy wire and can explicitly exclude them") {
        val serializer = TurnControl.serializer()
        val legacy = """{"type":"clear_pending","commandId":"clear","targetEpoch":2}"""
        val default = TurnControl.ClearPending("clear", RevertClock(2))
        val decoded = assertIs<TurnControl.ClearPending>(TurnControlJson.decodeFromString(serializer, legacy))
        assertEquals(default, decoded)
        assertTrue(decoded.includeAwaits)
        assertEquals(
            TurnControlJson.parseToJsonElement(legacy),
            TurnControlJson.encodeToJsonElement(serializer, decoded),
        )
        assertEquals("""{"commandId":"clear","targetEpoch":2,"type":"clear_pending"}""", decoded.canonicalIdentity())

        val toolsOnly = default.copy(includeAwaits = false)
        val encoded = TurnControlJson.encodeToJsonElement(serializer, toolsOnly)
        assertEquals(JsonPrimitive(false), encoded.jsonObject["include_awaits"])
        assertEquals(toolsOnly, TurnControlJson.decodeFromJsonElement(serializer, encoded))
        assertNotEquals(default.canonicalIdentity(), toolsOnly.canonicalIdentity())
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

    test("AwaitTimeout serializes its call and epoch and preserves identity when observed") {
        val timeout = TurnControl.AwaitTimeout(
            commandId = "cmd-timeout",
            targetEpoch = RevertClock(9_007_199_254_740_993L),
            callId = "call-42",
        )
        val parent = "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01"
        val observed = timeout.withQueueObservation(parent, 123L)
        assertEquals(timeout.copy(traceparent = parent, enqueuedAtEpochMs = 123L), observed)
        assertEquals(timeout, observed.withQueueObservation(null, null))
        assertEquals(timeout.canonicalIdentity(), observed.canonicalIdentity())
        assertNotEquals(timeout.canonicalIdentity(), timeout.copy(callId = "call-43").canonicalIdentity())
        assertNotEquals(timeout.canonicalIdentity(), timeout.copy(targetEpoch = RevertClock(1L)).canonicalIdentity())

        val serializer = TurnControl.serializer()
        val encoded = TurnControlJson.encodeToString(serializer, observed)
        val fields = TurnControlJson.parseToJsonElement(encoded).jsonObject
        assertEquals(JsonPrimitive("await_timeout"), fields["type"])
        assertEquals(JsonPrimitive("call-42"), fields["call_id"])
        assertEquals(JsonPrimitive(timeout.targetEpoch.value), fields["targetEpoch"])
        assertEquals(JsonPrimitive(parent), fields["traceparent"])
        assertEquals(JsonPrimitive(123L), fields["enqueuedAtEpochMs"])
        assertEquals(observed, TurnControlJson.decodeFromString(serializer, encoded))
    }

    test("ExecutionReconfigured and SubagentCompletionRequired have distinct resume reason wire values") {
        val serializer = ResumeReason.serializer()
        for ((reason, wire) in listOf(
            ResumeReason.ExecutionReconfigured to "\"execution_reconfigured\"",
            ResumeReason.SubagentCompletionRequired to "\"subagent_completion_required\"",
        )) {
            assertEquals(wire, TurnControlJson.encodeToString(serializer, reason))
            assertEquals(reason, TurnControlJson.decodeFromString(serializer, wire))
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

        val failTurn = TurnControl.FailTurn("fail-1", RevertClock(3L), "Turn cancelled.")
        val observed = failTurn.withQueueObservation("00-0123456789abcdef0123456789abcdef-0123456789abcdef-01", 42L)
        assertEquals(failTurn.canonicalIdentity(), observed.canonicalIdentity())
        assertEquals(
            observed,
            TurnControlJson.decodeFromString(
                TurnControl.serializer(),
                TurnControlJson.encodeToString(TurnControl.serializer(), observed),
            ),
        )
    }
}

@kotlinx.serialization.Serializable
private data class LegacyResume(val commandId: String, val targetEpoch: Long?)
