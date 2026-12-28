package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.ResponsesPreferences
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Target
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Workspace
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.agentturn.contract.PromptCacheKeyChange
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val acp = LlmConfig.Acp("client", mapOf("keep" to "x", "change" to "old", "remove" to "y"))
private val acpSettings = testSettings.copy(runner = AgentRunnerSettings.fresh(acp))

private suspend fun KodexAgentSettings.admit(
    intent: ExecutionConfigurationIntent,
    resolveResponses: suspend (Recorded<LlmConfig.Responses, FixedLegacyResponses>) -> LlmConfig.Responses? = { recorded ->
        when (recorded) {
            is Recorded.Current -> recorded.value
            is Recorded.Legacy -> null
        }
    },
    resolveGemini: suspend (LlmConfig.Gemini) -> LlmConfig.Gemini? = { it },
    acpDefaultModel: suspend (clientId: String, environmentId: String) -> String? = { _, _ -> null },
): KodexAgentSettings {
    val admission = ExecutionAdmission(
        resolveResponses = resolveResponses,
        resolveGemini = resolveGemini,
        acpDefaultModel = acpDefaultModel,
        guardDirectory = { _, target -> target to {} },
    )
    val admitted = admission.resolve(this, intent)
    return try {
        admitted.settings
    } finally {
        admitted.releaseGuard?.invoke()
    }
}

val executionIntentTest by testSuite {
    test("full-config targets enforce provider availability, preserve preferences only on same binding, and keep privateInvalidThrough") {
        val bound = HistoryPosition(2L, 0)
        val codexBase = LlmConfig.Codex("test-provider", OpenAiModelId("test-model"), ReasoningEffort.Medium)
        val withPrefs = testSettings.copy(
            privateInvalidThrough = bound,
            runner = AgentRunnerSettings.Responses(
                providerConfig = Recorded.Current(codexBase),
                reasoningSummary = ReasoningSummary.Concise,
                include = setOf(ResponseInclude.ReasoningEncryptedContent),
                parallelToolCalls = true,
                promptCacheKey = "cache-1",
                installationId = "inst-1",
                sessionId = "sess-1",
            ),
        )
        val tunedConfig = codexBase.copy(effort = ReasoningEffort.High, tier = ServiceTier.Fast)
        val tuned = withPrefs.admit(Target(withPrefs.cwd.copy(path = "child"), tunedConfig))
        assertEquals("/test/child", tuned.cwd.path)
        assertEquals(bound, tuned.privateInvalidThrough)
        val tunedRunner = tuned.runner as AgentRunnerSettings.Responses
        assertEquals(Recorded.Current(tunedConfig), tunedRunner.providerConfig)
        assertEquals(ReasoningSummary.Concise, tunedRunner.reasoningSummary)
        assertEquals(setOf(ResponseInclude.ReasoningEncryptedContent), tunedRunner.include)
        assertTrue(tunedRunner.parallelToolCalls)
        assertEquals("cache-1", tunedRunner.promptCacheKey)
        assertNull(tunedRunner.installationId)
        assertNull(tunedRunner.sessionId)

        val sameCwdTuned = withPrefs.admit(Target(config = tunedConfig)).runner as AgentRunnerSettings.Responses
        assertEquals("inst-1", sameCwdTuned.installationId)
        assertEquals("sess-1", sameCwdTuned.sessionId)

        val deepSeekConfig = LlmConfig.DeepSeek("deepseek", OpenAiModelId("deepseek-flash"), ReasoningEffort.High)
        val switched = withPrefs.admit(Target(config = deepSeekConfig))
        assertEquals(bound, switched.privateInvalidThrough)
        val switchedRunner = switched.runner as AgentRunnerSettings.Responses
        assertEquals(Recorded.Current(deepSeekConfig), switchedRunner.providerConfig)
        assertEquals(emptySet(), switchedRunner.include)
        assertFalse(switchedRunner.parallelToolCalls)
        assertNull(switchedRunner.promptCacheKey)
        assertNull(switchedRunner.installationId)
        assertNull(switchedRunner.sessionId)

        assertEquals(SwitchLlmRejection.TargetUnavailable.name, assertFailsWith<RejectedControl> {
            acpSettings.admit(Target(config = deepSeekConfig), resolveResponses = { null })
        }.code)
        assertEquals(SwitchLlmRejection.Unsupported.name, assertFailsWith<RejectedControl> {
            withPrefs.admit(Target(config = deepSeekConfig), resolveResponses = { null })
        }.code)

        val updatedPrefs = withPrefs.admit(
            ResponsesPreferences(parallelToolCalls = false, promptCacheKey = PromptCacheKeyChange.Clear),
        )
        assertEquals(bound, updatedPrefs.privateInvalidThrough)
        val updatedRunner = updatedPrefs.runner as AgentRunnerSettings.Responses
        assertFalse(updatedRunner.parallelToolCalls)
        assertNull(updatedRunner.promptCacheKey)
        assertEquals(Recorded.Current(codexBase), updatedRunner.providerConfig)
        assertEquals("INVALID_PAYLOAD", assertFailsWith<RejectedControl> {
            acpSettings.admit(ResponsesPreferences(parallelToolCalls = true))
        }.code)
    }

    test("legacy recorded Responses resolve strictly via resolveResponses without mutating intent semantics") {
        val legacy = FixedLegacyResponses("legacy-p", OpenAiModelId("legacy-m"), ReasoningEffort.High, ServiceTier.Fast)
        val legacySettings = testSettings.copy(
            runner = AgentRunnerSettings.Responses(Recorded.Legacy(legacy)),
        )
        val resolved = LlmConfig.Codex("legacy-p", OpenAiModelId("legacy-m"), ReasoningEffort.High, ServiceTier.Fast)
        val updated = legacySettings.admit(
            ResponsesPreferences(parallelToolCalls = true),
            resolveResponses = { recorded ->
                assertEquals(Recorded.Legacy(legacy), recorded)
                resolved
            },
        )
        val runner = updated.runner as AgentRunnerSettings.Responses
        assertEquals(Recorded.Current(resolved), runner.providerConfig)
        assertTrue(runner.parallelToolCalls)

        val wrongTier = resolved.copy(tier = null)
        assertEquals(SwitchLlmRejection.Unsupported.name, assertFailsWith<RejectedControl> {
            legacySettings.admit(
                ResponsesPreferences(parallelToolCalls = true),
                resolveResponses = { wrongTier },
            )
        }.code)
    }

    test("working directory patches resolve relative paths and preserve the runner for both protocols") {
        for (settings in listOf(testSettings, acpSettings)) {
            for ((input, expected) in listOf("child" to "/test/child", "/absolute" to "/absolute", "~/home" to "~/home")) {
                val request = settings.admit(Workspace(ExecutionWorkspace(input)))
                assertEquals(settings.cwd.copy(path = expected), request.cwd)
                assertEquals(settings.runner.providerConfig, request.runner.providerConfig)
            }
        }
        val windows = testSettings.copy(cwd = AgentCwd("windows", "C:\\repo"))
        assertEquals("C:\\repo\\child", windows.admit(Workspace(ExecutionWorkspace("child"))).cwd.path)
    }

    test("workspace changes keep the runner; cross-environment ACP and relative cross-environment paths are rejected") {
        val sameEnvironment = Workspace(acpSettings.cwd.copy(path = "sibling"))
        assertEquals(AgentCwd("test-env", "/test/sibling"), acpSettings.admit(sameEnvironment).cwd)
        for (path in listOf("/dest", "~", "relative")) {
            val target = AgentCwd("other-env", path)
            val intent = Workspace(target)
            assertEquals(SwitchLlmRejection.AcpEnvironmentMismatch.name, assertFailsWith<RejectedControl> {
                acpSettings.admit(intent)
            }.code)
            if (path == "relative") {
                assertEquals(SwitchLlmRejection.InvalidWorkspace.name, assertFailsWith<RejectedControl> {
                    testSettings.admit(intent)
                }.code)
            } else {
                val request = testSettings.admit(intent)
                assertEquals(target, request.cwd)
                assertEquals(testSettings.runner.providerConfig, request.runner.providerConfig)
            }
        }
    }

    test("full ACP targets enforce blank key rejection and frozenDefaultModel transitions") {
        assertEquals("INVALID_PAYLOAD", assertFailsWith<RejectedControl> {
            acpSettings.admit(Target(config = LlmConfig.Acp("client", mapOf(" " to "x"))))
        }.code)

        val frozen = testSettings.copy(
            runner = AgentRunnerSettings.Acp(
                providerConfig = Recorded.Current(LlmConfig.Acp("client", mapOf("keep" to "x"))),
                frozenDefaultModel = "model-a",
            ),
        )
        suspend fun acpTarget(
            change: ExecutionConfigurationIntent,
            defaultModel: String? = "model-new",
        ) = frozen.admit(change, acpDefaultModel = { _, _ -> defaultModel }).runner as AgentRunnerSettings.Acp

        assertEquals("model-a", acpTarget(Workspace(ExecutionWorkspace("child"))).frozenDefaultModel)
        assertEquals("model-a", acpTarget(Target(config = LlmConfig.Acp("client", mapOf("keep" to "y")))).frozenDefaultModel)
        assertNull(acpTarget(Target(config = LlmConfig.Acp("client", mapOf("model" to "model-b")))).frozenDefaultModel)
        assertEquals("model-new", acpTarget(Target(config = LlmConfig.Acp("other-client", mapOf("keep" to "y")))).frozenDefaultModel)

        val explicitModel = frozen.copy(
            runner = AgentRunnerSettings.Acp(
                providerConfig = Recorded.Current(LlmConfig.Acp("client", mapOf("model" to "model-b"))),
                frozenDefaultModel = null,
            ),
        )
        val cleared = explicitModel.admit(
            Target(config = LlmConfig.Acp("client", emptyMap())),
            acpDefaultModel = { _, _ -> "model-refrozen" },
        ).runner as AgentRunnerSettings.Acp
        assertEquals("model-refrozen", cleared.frozenDefaultModel)
    }

    test("reconfigureReceipt constrains derived privateInvalidThrough and replays legacy Responses aliases") {
        val codexA = LlmConfig.Codex("p", OpenAiModelId("m1"), ReasoningEffort.Medium)
        val codexATuned = codexA.copy(effort = ReasoningEffort.High, tier = ServiceTier.Fast)
        val deepSeek = LlmConfig.DeepSeek("ds", OpenAiModelId("d1"), ReasoningEffort.High)
        val reasoning = StableReasoning(ResponseItem.Reasoning(encryptedContent = "opaque-cipher"))

        // Compatible Codex switch must not advance or clear privateInvalidThrough even with unmasked private content.
        run {
            val prevBound = HistoryPosition(1L, 0)
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = prevBound)
            val storage = InMemoryKodexAgentStorage(previous, testAgent)
            val stored = storage.getSettingsAt(1L)
            val f1 = storage.beginTurn().second
            storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reasoning))
            val f2 = storage.currentMainTrackFrontier()
            val cmd = TurnControl.ReconfigureExecution("cmd-compat", f2.revertClock, Target(config = codexATuned), resume = false)
            val validApplied = stored.copy(runner = AgentRunnerSettings.fresh(codexATuned))
            storage.commitIfAt(f2.revertClock, f2.turnClock, f2.mainTrackIndex, listOf(validApplied), sourceEventIds = mapOf(0 to "control:${cmd.commandId}"))
            val receipt = assertNotNull(storage.reconfigureReceipt(cmd, f2.revertClock))
            assertEquals(prevBound, assertNotNull(receipt.change).applied.privateInvalidThrough)
            assertEquals(receipt, storage.reconfigureReceipt(cmd, f2.revertClock, validApplied))
        }
        run {
            val prevBound = HistoryPosition(1L, 0)
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = prevBound)
            val storage = InMemoryKodexAgentStorage(previous, testAgent)
            val stored = storage.getSettingsAt(1L)
            val f1 = storage.beginTurn().second
            storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reasoning))
            val f2 = storage.currentMainTrackFrontier()
            val cmd = TurnControl.ReconfigureExecution("cmd-compat-bad", f2.revertClock, Target(config = codexATuned), resume = false)
            val forged = stored.copy(runner = AgentRunnerSettings.fresh(codexATuned), privateInvalidThrough = HistoryPosition(2L, 0))
            storage.commitIfAt(f2.revertClock, f2.turnClock, f2.mainTrackIndex, listOf(forged), sourceEventIds = mapOf(0 to "control:${cmd.commandId}"))
            assertNull(assertNotNull(storage.reconfigureReceipt(cmd, f2.revertClock)).change)
            assertNull(assertNotNull(storage.reconfigureReceipt(cmd, f2.revertClock, stored.copy(runner = AgentRunnerSettings.fresh(codexATuned)))).change)
            assertNull(assertNotNull(storage.reconfigureReceipt(cmd, f2.revertClock, forged)).change)
        }

        // Cross-binding switch with unmasked private content requires exact handoffThrough bound (empty and non-empty pending).
        run {
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = null)
            val storage = InMemoryKodexAgentStorage(previous, testAgent)
            val stored = storage.getSettingsAt(1L)
            val f1 = storage.beginTurn().second
            storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reasoning))
            val f2 = storage.currentMainTrackFrontier()
            val cmd = TurnControl.ReconfigureExecution("cmd-cross", f2.revertClock, Target(config = deepSeek), resume = false)
            val admitted = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek))
            val applied = admitted.copy(privateInvalidThrough = HistoryPosition(f2.mainTrackIndex, 0))
            storage.commitIfAt(f2.revertClock, f2.turnClock, f2.mainTrackIndex, listOf(applied), sourceEventIds = mapOf(0 to "control:${cmd.commandId}"))
            val receipt = assertNotNull(storage.reconfigureReceipt(cmd, f2.revertClock, admitted))
            assertEquals(HistoryPosition(f2.mainTrackIndex, 0), assertNotNull(receipt.change).applied.privateInvalidThrough)
            assertEquals(receipt, storage.reconfigureReceipt(cmd, f2.revertClock, applied))
            assertEquals(receipt, storage.reconfigureReceipt(cmd, f2.revertClock))
        }
        run {
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = null)
            val wait = pendingAwait("aw-1")
            val storage = InMemoryKodexAgentStorage(previous, testAgent)
            val stored = storage.getSettingsAt(1L)
            val f1 = storage.beginTurn().second
            storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reasoning, Snapshot.PendingTools(listOf(wait))))
            val f2 = storage.currentMainTrackFrontier()
            val cmd = TurnControl.ReconfigureExecution("cmd-cross-pending", f2.revertClock, Target(config = deepSeek), resume = false)
            val admitted = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek))
            val expectedPos = HistoryPosition(f2.mainTrackIndex + 1L, 1)
            val applied = admitted.copy(privateInvalidThrough = expectedPos)
            val settled = StableAwait(wait.callId, wait.itemId, wait.arguments, StableAwaitEventResult.Output(AwaitEventOutput(testNow, interrupted = true)))
            storage.commitIfAt(
                f2.revertClock, f2.turnClock, f2.mainTrackIndex,
                listOf(Snapshot.PendingTools(emptyList()), settled, applied),
                sourceEventIds = mapOf(2 to "control:${cmd.commandId}"),
            )
            val receipt = assertNotNull(storage.reconfigureReceipt(cmd, f2.revertClock, admitted))
            assertEquals(expectedPos, assertNotNull(receipt.change).applied.privateInvalidThrough)
            assertEquals(receipt, storage.reconfigureReceipt(cmd, f2.revertClock))
        }
        for (badBound in listOf(null, HistoryPosition(1L, 0), HistoryPosition(3L, 0))) {
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = null)
            val storage = InMemoryKodexAgentStorage(previous, testAgent)
            val stored = storage.getSettingsAt(1L)
            val f1 = storage.beginTurn().second
            storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reasoning))
            val f2 = storage.currentMainTrackFrontier()
            val cmd = TurnControl.ReconfigureExecution("cmd-cross-bad-$badBound", f2.revertClock, Target(config = deepSeek), resume = false)
            val admitted = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek))
            val forged = admitted.copy(privateInvalidThrough = badBound)
            storage.commitIfAt(f2.revertClock, f2.turnClock, f2.mainTrackIndex, listOf(forged), sourceEventIds = mapOf(0 to "control:${cmd.commandId}"))
            assertNull(assertNotNull(storage.reconfigureReceipt(cmd, f2.revertClock, admitted)).change)
            assertNull(assertNotNull(storage.reconfigureReceipt(cmd, f2.revertClock)).change)
        }
        // Cross-binding switch with a private checkpoint in the switch group is rejected.
        run {
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = null)
            val storage = InMemoryKodexAgentStorage(previous, testAgent)
            val stored = storage.getSettingsAt(1L)
            val f1 = storage.beginTurn().second
            val cmd = TurnControl.ReconfigureExecution("cmd-cross-native", f1.revertClock, Target(config = deepSeek), resume = false)
            val applied = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek), windowNumber = 1, previousWindowId = stored.windowId, windowId = "w-2")
            storage.commitIfAt(
                f1.revertClock, f1.turnClock, f1.mainTrackIndex,
                listOf(applied, CompactionPoint.Native(encryptedContent = "opaque")),
                sourceEventIds = mapOf(0 to "control:${cmd.commandId}"),
            )
            assertNull(assertNotNull(storage.reconfigureReceipt(cmd, f1.revertClock)).change)
        }
        // Cross-binding switch without unmasked private content must not advance privateInvalidThrough.
        run {
            val prevBound = HistoryPosition(1L, 0)
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = prevBound)
            val storage = InMemoryKodexAgentStorage(previous, testAgent)
            val stored = storage.getSettingsAt(1L)
            val f1 = storage.beginTurn().second
            val cmd = TurnControl.ReconfigureExecution("cmd-clean-advance", f1.revertClock, Target(config = deepSeek), resume = false)
            val advanced = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek), privateInvalidThrough = HistoryPosition(2L, 0))
            storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(advanced), sourceEventIds = mapOf(0 to "control:${cmd.commandId}"))
            assertNull(assertNotNull(storage.reconfigureReceipt(cmd, f1.revertClock)).change)
        }

        // Legacy alias replay works only for Codex, never DeepSeek.
        val legacy = FixedLegacyResponses("p", OpenAiModelId("m1"), ReasoningEffort.Custom("ultra"), ServiceTier.Fast)
        val legacyPrev = testSettings.copy(runner = AgentRunnerSettings.Responses(Recorded.Legacy(legacy)))
        val storage = InMemoryKodexAgentStorage(legacyPrev, testAgent)
        val storedLegacy = storage.getSettingsAt(1L)
        val f1 = storage.beginTurn().second
        val prefCmd = TurnControl.ReconfigureExecution(
            "cmd-legacy-alias", f1.revertClock, ResponsesPreferences(parallelToolCalls = true), resume = false,
        )
        val appliedCodex = storedLegacy.copy(
            runner = AgentRunnerSettings.Responses(
                Recorded.Current(LlmConfig.Codex("p", OpenAiModelId("m1"), ReasoningEffort.Max, ServiceTier.Fast)),
                parallelToolCalls = true,
            ),
        )
        storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(appliedCodex), sourceEventIds = mapOf(0 to "control:${prefCmd.commandId}"))
        assertEquals(appliedCodex, assertNotNull(assertNotNull(storage.reconfigureReceipt(prefCmd, f1.revertClock)).change).applied)

        val legacyDs = FixedLegacyResponses("p", OpenAiModelId("m1"), ReasoningEffort.Custom("ultra"), null)
        val dsPrev = testSettings.copy(runner = AgentRunnerSettings.Responses(Recorded.Legacy(legacyDs)))
        val dsStorage = InMemoryKodexAgentStorage(dsPrev, testAgent)
        val storedDs = dsStorage.getSettingsAt(1L)
        val df1 = dsStorage.beginTurn().second
        val dsCmd = TurnControl.ReconfigureExecution(
            "cmd-legacy-ds-bad", df1.revertClock, ResponsesPreferences(parallelToolCalls = true), resume = false,
        )
        val badDs = storedDs.copy(
            runner = AgentRunnerSettings.Responses(
                Recorded.Current(LlmConfig.DeepSeek("p", OpenAiModelId("m1"), ReasoningEffort.Max)),
                parallelToolCalls = true,
            ),
        )
        dsStorage.commitIfAt(df1.revertClock, df1.turnClock, df1.mainTrackIndex, listOf(badDs), sourceEventIds = mapOf(0 to "control:${dsCmd.commandId}"))
        assertNull(assertNotNull(dsStorage.reconfigureReceipt(dsCmd, df1.revertClock)).change)
    }
}
