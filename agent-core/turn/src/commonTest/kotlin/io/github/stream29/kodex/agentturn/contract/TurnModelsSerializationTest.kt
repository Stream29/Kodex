package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiVerbosity
import io.github.stream29.kodex.openai.ReasoningContext
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ToolChoice
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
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
    test("reconfigure target round-trips all LlmConfig branches and distinguishes full target identity") {
        val codexStandard = LlmConfig.Codex("p-codex", OpenAiModelId("gpt-5"), ReasoningEffort.High, tier = null)
        val codexFast = codexStandard.copy(tier = ServiceTier.Fast)
        val deepSeek = LlmConfig.DeepSeek("p-ds", OpenAiModelId("deepseek-chat"), ReasoningEffort.Max)
        val geminiDefault = LlmConfig.Gemini("p-gem", OpenAiModelId("gemini-2.5-pro"), thinkingLevel = null)
        val geminiLow = geminiDefault.copy(thinkingLevel = ReasoningEffort.Low)
        val acp = LlmConfig.Acp("acp-1", linkedMapOf("b" to "2", "a" to "1"))
        val acpReordered = LlmConfig.Acp("acp-1", linkedMapOf("a" to "1", "b" to "2"))
        val cwd = AgentCwd("env-1", "/repo")

        val targets = listOf(
            ExecutionConfigurationIntent.Target(config = codexStandard),
            ExecutionConfigurationIntent.Target(config = codexFast),
            ExecutionConfigurationIntent.Target(config = deepSeek),
            ExecutionConfigurationIntent.Target(config = geminiDefault),
            ExecutionConfigurationIntent.Target(config = geminiLow),
            ExecutionConfigurationIntent.Target(config = acp),
            ExecutionConfigurationIntent.Target(cwd = cwd, config = codexStandard),
        )
        for (target in targets) {
            val command = TurnControl.ReconfigureExecution("select", RevertClock(2), target, resume = false)
            val wire = TurnControlJson.encodeToString(TurnControl.serializer(), command)
            val decoded = TurnControlJson.decodeFromString(TurnControl.serializer(), wire)
            assertEquals(command, decoded)
            val intentFields = TurnControlJson.parseToJsonElement(wire).jsonObject.getValue("intent").jsonObject
            assertEquals(JsonPrimitive("target"), intentFields["type"])
            val configFields = intentFields.getValue("config").jsonObject
            when (val config = target.config) {
                is LlmConfig.Codex -> {
                    assertEquals(JsonPrimitive("codex"), configFields["type"])
                    assertEquals(config.tier?.let { JsonPrimitive(it.requestValue) }, configFields["tier"])
                }
                is LlmConfig.DeepSeek -> {
                    assertEquals(JsonPrimitive("deepseek"), configFields["type"])
                    assertFalse("tier" in configFields)
                }
                is LlmConfig.Gemini -> {
                    assertEquals(JsonPrimitive("gemini_interactions"), configFields["type"])
                    assertEquals(config.thinkingLevel?.let { JsonPrimitive(it.wireName) }, configFields["thinkingLevel"])
                }
                is LlmConfig.Acp -> assertEquals(JsonPrimitive("acp"), configFields["type"])
            }
        }
        assertEquals(null, ExecutionConfigurationIntent.Target(config = codexStandard).workspaceOrNull())
        assertEquals(
            ExecutionWorkspace("/repo", "env-1"),
            ExecutionConfigurationIntent.Target(cwd = cwd, config = codexStandard).workspaceOrNull(),
        )

        val base = TurnControl.ReconfigureExecution("select", RevertClock(2), ExecutionConfigurationIntent.Target(config = codexStandard), resume = false)
        val acpCmd = base.copy(intent = ExecutionConfigurationIntent.Target(config = acp))
        assertEquals(acpCmd.canonicalIdentity(), base.copy(intent = ExecutionConfigurationIntent.Target(config = acpReordered)).canonicalIdentity())
        assertEquals(acpCmd.canonicalIdentity(), acpCmd.withQueueObservation("trace", 1L).canonicalIdentity())
        assertEquals(
            base.copy(intent = ExecutionConfigurationIntent.Target(cwd = cwd, config = codexStandard)).canonicalIdentity(),
            base.copy(intent = ExecutionConfigurationIntent.Target(cwd = ExecutionWorkspace("/repo", "env-1"), config = codexStandard)).canonicalIdentity(),
        )
        assertNotEquals(base.canonicalIdentity(), base.copy(intent = ExecutionConfigurationIntent.Target(config = codexFast)).canonicalIdentity())
        assertNotEquals(base.canonicalIdentity(), base.copy(intent = ExecutionConfigurationIntent.Target(config = codexStandard.copy(tier = ServiceTier.Flex))).canonicalIdentity())
        assertNotEquals(base.canonicalIdentity(), base.copy(intent = ExecutionConfigurationIntent.Target(config = codexStandard.copy(tier = ServiceTier.Ultrafast))).canonicalIdentity())
        assertNotEquals(base.canonicalIdentity(), base.copy(intent = ExecutionConfigurationIntent.Target(config = codexStandard.copy(effort = ReasoningEffort.Max))).canonicalIdentity())
        assertNotEquals(
            base.canonicalIdentity(),
            base.copy(intent = ExecutionConfigurationIntent.Target(config = LlmConfig.DeepSeek("p-codex", OpenAiModelId("gpt-5"), ReasoningEffort.High))).canonicalIdentity(),
        )
        assertNotEquals(
            base.copy(intent = ExecutionConfigurationIntent.Target(config = geminiDefault)).canonicalIdentity(),
            base.copy(intent = ExecutionConfigurationIntent.Target(config = geminiLow)).canonicalIdentity(),
        )
        assertNotEquals(acpCmd.canonicalIdentity(), base.copy(intent = ExecutionConfigurationIntent.Target(config = LlmConfig.Acp("acp-1", emptyMap()))).canonicalIdentity())
        assertNotEquals(acpCmd.canonicalIdentity(), base.copy(intent = ExecutionConfigurationIntent.Target(config = LlmConfig.Acp("acp-1", mapOf("a" to "2", "b" to "2")))).canonicalIdentity())
        assertNotEquals(base.canonicalIdentity(), base.copy(intent = ExecutionConfigurationIntent.Target(cwd = ExecutionWorkspace("/repo"), config = codexStandard)).canonicalIdentity())
        assertNotEquals(base.canonicalIdentity(), base.copy(intent = ExecutionConfigurationIntent.Target(cwd = cwd, config = codexStandard)).canonicalIdentity())
        assertNotEquals(base.canonicalIdentity(), base.copy(targetRevertClock = RevertClock(3)).canonicalIdentity())
        assertNotEquals(base.canonicalIdentity(), base.copy(resume = true).canonicalIdentity())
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
        val bigRevertClock = RevertClock(9_007_199_254_740_993L)
        val bigIndex = 9_007_199_254_740_995L
        val bigTail = 9_007_199_254_740_994L
        assertFailsWith<IllegalArgumentException> {
            TurnState.Active(lease, workBoundary = TurnWorkBoundary(bigRevertClock, bigIndex))
        }
        assertFailsWith<IllegalArgumentException> { TurnWorkBoundary(bigRevertClock, -1L) }
        assertFailsWith<IllegalArgumentException> { TurnWorkBoundary(bigRevertClock, 0L, -1L) }

        val unbound = TurnState.Active(lease)
        val boundClock = TurnState.Active(lease, turnClock = TurnClock(7L))
        val bounded = boundClock.copy(workBoundary = TurnWorkBoundary(bigRevertClock, bigIndex, bigTail))
        val encoded = TurnControlJson.encodeToString(TurnState.serializer(), bounded)
        assertFalse("workBoundary" in TurnControlJson.parseToJsonElement(encoded).jsonObject)
        assertEquals(boundClock, TurnControlJson.decodeFromString(TurnState.serializer(), encoded))

        assertTrue(canTransitionTurnState(unbound, boundClock))
        assertTrue(canTransitionTurnState(boundClock, bounded))
        assertTrue(canTransitionTurnState(bounded, bounded.copy(workBoundary = TurnWorkBoundary(bigRevertClock, bigIndex, 3L))))
        assertTrue(canTransitionTurnState(bounded, bounded.copy(workBoundary = TurnWorkBoundary(bigRevertClock, bigIndex, null))))
        assertTrue(canTransitionTurnState(bounded, bounded.copy(phase = TurnPhase.ExecuteTool)))
        assertFalse(canTransitionTurnState(bounded, boundClock))
        assertFalse(canTransitionTurnState(bounded, bounded.copy(workBoundary = TurnWorkBoundary(RevertClock(bigRevertClock.value + 1L), bigIndex))))
        assertFalse(canTransitionTurnState(bounded, bounded.copy(workBoundary = TurnWorkBoundary(bigRevertClock, bigIndex + 1L))))
        assertFalse(canTransitionTurnState(bounded, bounded.copy(leaseId = TurnLeaseId("other"))))
        assertFalse(canTransitionTurnState(bounded, bounded.copy(turnClock = TurnClock(8L))))
        assertFalse(canTransitionTurnState(bounded, bounded.copy(phase = TurnPhase.Cancelling())))

        val stopping = unbound.copy(phase = TurnPhase.Cancelling())
        val proposed = stopping.copy(turnClock = TurnClock(bigTail))
        val failed = TurnPhase.Cancelling(TurnStopReason.Failed("failure"))
        val drain = MainTrackFrontier(bigRevertClock, TurnClock(6L), bigIndex)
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

    test("TurnControl polymorphic serialization round-trip including AgentCommit.Steerable and 64-bit targetRevertClock") {
        val userMsg = StableUserMessage(content = listOf(ContentItem.InputText("hello steer")))
        val agentMsg = StableAgentMessage(
            author = "agent-1",
            recipient = "agent-2",
            content = listOf(AgentMessageInputContent.InputText("ping")),
        )
        val terminalEvt = StableScriptRunExitedEvent(
            sessionId = 7,
            name = "build",
            command = "gradle test",
            exitCode = 0,
        )

        val controls: List<TurnControl> = listOf(
            TurnControl.Revert("revert", RevertClock(0), Int.MAX_VALUE + 9L, resume = false),
            TurnControl.Steer(
                commandId = "cmd-steer",
                targetRevertClock = RevertClock(9_007_199_254_740_993L),
                events = listOf<AgentCommit.Steerable>(userMsg, agentMsg, terminalEvt),
            ),
            TurnControl.Resume(commandId = "cmd-resume", targetRevertClock = null),
            TurnControl.Resume(commandId = "cmd-resume-ep", targetRevertClock = RevertClock(4L)),
            TurnControl.ProgressNote(
                commandId = "cmd-progress",
                targetRevertClock = RevertClock(9_007_199_254_740_993L),
                message = "Step 1 complete",
            ),
        )

        for (control in controls) {
            val encoded = TurnControlJson.encodeToString(TurnControl.serializer(), control)
            val decoded = TurnControlJson.decodeFromString(TurnControl.serializer(), encoded)
            assertEquals(control, decoded)
            val fields = TurnControlJson.parseToJsonElement(encoded).jsonObject
            assertEquals(control.targetRevertClock?.let { JsonPrimitive(it.value) }, fields["targetRevertClock"])
        }
    }

    test("traceparent queue compatibility, identity, and wakeups") {
        val legacy = "{\"type\":\"resume\",\"commandId\":\"legacy\",\"targetRevertClock\":2}"
        val legacyDecoded = TurnControlJson.decodeFromString(TurnControl.serializer(), legacy)
        assertEquals(null, legacyDecoded.traceparent)

        val parent = "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01"
        val command = TurnControl.Resume("new", targetRevertClock = RevertClock(2L), traceparent = parent, enqueuedAtEpochMs = 123L)
        val encoded = TurnControlJson.encodeToString(TurnControl.serializer(), command)
        assertEquals(command, TurnControlJson.decodeFromString(TurnControl.serializer(), encoded))
        assertEquals(JsonPrimitive(parent), TurnControlJson.parseToJsonElement(encoded).jsonObject["traceparent"])
        assertEquals(command.copy(traceparent = null, enqueuedAtEpochMs = null).canonicalIdentity(), command.canonicalIdentity())

        val wakeupJson = TurnControlJson.encodeToString(TurnWakeupEvent.serializer(), TurnWakeupEvent(AgentId(1)))
        assertFalse("traceparent" in TurnControlJson.parseToJsonElement(wakeupJson).jsonObject)

        val note = TurnControl.ProgressNote(
            commandId = "pn-1",
            targetRevertClock = RevertClock(5L),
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
        assertNotEquals(note.canonicalIdentity(), note.copy(targetRevertClock = RevertClock(6L)).canonicalIdentity())
    }

    test("timeout controls require a matching anchor and accept the initial revert clock") {
        for (anchor in listOf(AwaitTimeoutAnchor.Builtin(0, "call"), AwaitTimeoutAnchor.Acp(0, 3, 4))) {
            val control = TurnControl.AwaitTimeout("timeout", RevertClock(0), anchor)
            val encoded = TurnControlJson.encodeToString(TurnControl.serializer(), control)
            assertEquals(control, TurnControlJson.decodeFromString(TurnControl.serializer(), encoded))
            assertEquals(control.canonicalIdentity(), control.withQueueObservation("trace", 1L).canonicalIdentity())
            assertFailsWith<IllegalArgumentException> { control.copy(targetRevertClock = RevertClock(1)) }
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

    test("ResponsesPreferences round-trips non-model preferences, applies changes, and preserves clear semantics") {
        val serializer = ExecutionConfigurationIntent.serializer()
        val full = ExecutionConfigurationIntent.ResponsesPreferences(
            reasoningSummary = ReasoningSummary.Detailed,
            reasoningContext = ReasoningContext.AllTurns,
            toolChoice = ToolChoice.Required,
            parallelToolCalls = true,
            include = setOf(ResponseInclude.ReasoningEncryptedContent),
            text = TextControls(verbosity = OpenAiVerbosity.High),
            promptCacheKey = PromptCacheKeyChange.Set("cache-a"),
        )
        val encodedFull = TurnControlJson.encodeToString(serializer, full)
        val fullFields = TurnControlJson.parseToJsonElement(encodedFull).jsonObject
        assertEquals(JsonPrimitive("responses_preferences"), fullFields["type"])
        assertEquals(
            JsonObject(mapOf("type" to JsonPrimitive("set"), "value" to JsonPrimitive("cache-a"))),
            fullFields.getValue("promptCacheKey").jsonObject,
        )
        assertEquals(full, TurnControlJson.decodeFromString(serializer, encodedFull))
        assertEquals(null, full.workspaceOrNull())

        val clearCache = ExecutionConfigurationIntent.ResponsesPreferences(promptCacheKey = PromptCacheKeyChange.Clear)
        val encodedClear = TurnControlJson.encodeToString(serializer, clearCache)
        assertEquals(
            JsonObject(mapOf("type" to JsonPrimitive("clear"))),
            TurnControlJson.parseToJsonElement(encodedClear).jsonObject.getValue("promptCacheKey").jsonObject,
        )
        assertEquals(clearCache, TurnControlJson.decodeFromString(serializer, encodedClear))

        val clearInclude = ExecutionConfigurationIntent.ResponsesPreferences(include = emptySet())
        val encodedClearInclude = TurnControlJson.encodeToString(serializer, clearInclude)
        assertEquals(JsonArray(emptyList()), TurnControlJson.parseToJsonElement(encodedClearInclude).jsonObject["include"])
        assertEquals(clearInclude, TurnControlJson.decodeFromString(serializer, encodedClearInclude))

        val current = AgentRunnerSettings.Responses(
            providerConfig = Recorded.Current(
                LlmConfig.Codex("p-codex", OpenAiModelId("gpt-5"), ReasoningEffort.High, tier = ServiceTier.Fast),
            ),
            reasoningSummary = ReasoningSummary.Concise,
            reasoningContext = ReasoningContext.CurrentTurn,
            toolChoice = ToolChoice.None,
            parallelToolCalls = false,
            include = setOf(ResponseInclude.ReasoningEncryptedContent),
            text = TextControls(verbosity = OpenAiVerbosity.Low),
            promptCacheKey = "cache-old",
            installationId = "install-1",
            sessionId = "session-1",
        )
        val empty = ExecutionConfigurationIntent.ResponsesPreferences()
        assertEquals(current, empty.applyTo(current))
        assertEquals(
            current.copy(
                reasoningSummary = ReasoningSummary.Detailed,
                reasoningContext = ReasoningContext.AllTurns,
                toolChoice = ToolChoice.Required,
                parallelToolCalls = true,
                include = setOf(ResponseInclude.ReasoningEncryptedContent),
                text = TextControls(verbosity = OpenAiVerbosity.High),
                promptCacheKey = "cache-a",
            ),
            full.applyTo(current),
        )
        assertEquals(current.copy(promptCacheKey = null), clearCache.applyTo(current))
        assertEquals(current.copy(include = emptySet()), clearInclude.applyTo(current))
        assertEquals(setOf(ResponseInclude.ReasoningEncryptedContent), full.applyTo(current.copy(include = emptySet())).include)

        val emptyCmd = TurnControl.ReconfigureExecution("prefs", RevertClock(2), empty, resume = false)
        assertNotEquals(emptyCmd.canonicalIdentity(), emptyCmd.copy(intent = clearCache).canonicalIdentity())
        assertNotEquals(emptyCmd.canonicalIdentity(), emptyCmd.copy(intent = clearInclude).canonicalIdentity())
        assertNotEquals(
            emptyCmd.copy(intent = clearCache).canonicalIdentity(),
            emptyCmd.copy(intent = ExecutionConfigurationIntent.ResponsesPreferences(promptCacheKey = PromptCacheKeyChange.Set("cache-a"))).canonicalIdentity(),
        )
    }

    test("Retired execution configuration tags and legacy payloads are rejected") {
        val rejectedPayloads = listOf(
            """{"type":"environment","value":"env-2"}""",
            """{"type":"auto_compaction_token_limit","limit":120000}""",
            """{"type":"auto_compaction_token_limit","limit":null}""",
            """{"type":"patch_responses","providerId":"gateway","model":"gpt-5"}""",
            """{"type":"patch_gemini","model":"gemini-2.5-pro"}""",
            """{"type":"acp_options","overrides":{"model":"new-model","old-override":null}}""",
            """{"type":"target","runner":{"type":"responses","model":"gpt-5"}}""",
            """{"type":"target","config":{"type":"responses","providerId":"p","model":"m","effort":"high"}}""",
            """{"type":"target","config":{"type":"codex","providerId":"p","model":"m","effort":"high","tier":"default"}}""",
            """{"type":"target","config":{"type":"codex","providerId":"p","model":"m","effort":"ultra"}}""",
            """{"type":"target","config":{"type":"acp","clientConfigId":"acp-1","overrides":{"a":null}}}""",
        )
        for (payload in rejectedPayloads) {
            assertFailsWith<SerializationException> {
                TurnControlJson.decodeFromString(ExecutionConfigurationIntent.serializer(), payload)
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
