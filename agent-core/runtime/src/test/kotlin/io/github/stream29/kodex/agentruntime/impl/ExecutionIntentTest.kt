package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ArchivedLog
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.ResponsesPreferences
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Target
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Workspace
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.agentturn.contract.PromptCacheKeyChange
import io.github.stream29.kodex.agentturn.contract.SwitchDecision
import io.github.stream29.kodex.agentturn.contract.SwitchDecisionStatus
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.asEvidence
import io.github.stream29.kodex.agentturn.contract.switchIdentity
import io.github.stream29.kodex.openai.ContentItem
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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

    test("reconfigureReceipt enforces historical privateInvalidThrough allowance relation across cross-binding cases") {
        val codexA = LlmConfig.Codex("p", OpenAiModelId("m1"), ReasoningEffort.Medium)
        val codexATuned = codexA.copy(effort = ReasoningEffort.High, tier = ServiceTier.Fast)
        val deepSeek = LlmConfig.DeepSeek("ds", OpenAiModelId("d1"), ReasoningEffort.High)
        val reasoning = StableReasoning(ResponseItem.Reasoning(encryptedContent = "opaque-cipher"))
        val trailing = StableUserMessage(listOf(ContentItem.InputText("trailing")))

        fun maxBound(first: HistoryPosition?, second: HistoryPosition): HistoryPosition =
            if (first != null && first >= second) first else second

        fun expectedAllowedBounds(
            bindingCompatible: Boolean,
            compactionHasPrivateContent: Boolean,
            hasNonPrivateReplacementCheckpoint: Boolean,
            hasUnmaskedPrivate: Boolean,
            prevBound: HistoryPosition?,
            handoffThrough: HistoryPosition,
        ): Set<HistoryPosition?> = when {
            bindingCompatible -> setOf(prevBound)
            compactionHasPrivateContent -> emptySet()
            !hasUnmaskedPrivate -> setOf(prevBound)
            hasNonPrivateReplacementCheckpoint -> setOf(prevBound, maxBound(prevBound, handoffThrough))
            else -> setOf(maxBound(prevBound, handoffThrough))
        }

        suspend fun checkBound(
            label: String,
            previous: KodexAgentSettings,
            targetConfig: LlmConfig,
            seed: suspend (InMemoryKodexAgentStorage) -> Unit,
            pending: List<PendingAwait> = emptyList(),
            compaction: CompactionPoint? = null,
            candidate: HistoryPosition?,
            allowed: Set<HistoryPosition?>,
        ) {
            val storage = InMemoryKodexAgentStorage(previous, testAgent)
            val stored = storage.getSettingsAt(1L)
            seed(storage)
            val frontier = storage.currentMainTrackFrontier()
            val cmd = TurnControl.ReconfigureExecution(
                "cmd-$label-$candidate",
                frontier.revertClock,
                Target(config = targetConfig),
                resume = false,
            )
            val admitted = stored.copy(runner = AgentRunnerSettings.fresh(targetConfig))
            val applied = if (compaction == null) {
                admitted.copy(privateInvalidThrough = candidate)
            } else {
                admitted.copy(
                    windowNumber = stored.windowNumber + 1,
                    previousWindowId = stored.windowId,
                    windowId = "w-next",
                    privateInvalidThrough = candidate,
                )
            }
            val group = buildList<AgentCommit> {
                if (pending.isNotEmpty()) {
                    add(Snapshot.PendingTools(emptyList()))
                    for (wait in pending) {
                        add(
                            StableAwait(
                                wait.callId,
                                wait.itemId,
                                wait.arguments,
                                StableAwaitEventResult.Output(AwaitEventOutput(testNow, interrupted = true)),
                            ),
                        )
                    }
                }
                add(applied)
                if (compaction != null) add(compaction)
            }
            val settingsPart = if (pending.isEmpty()) 0 else pending.size + 1
            storage.commitIfAt(
                frontier.revertClock,
                frontier.turnClock,
                frontier.mainTrackIndex,
                group,
                sourceEventIds = mapOf(settingsPart to "control:${cmd.commandId}"),
            )
            val withAdmitted = assertNotNull(storage.reconfigureReceipt(cmd, frontier.revertClock, admitted))
            val withoutAdmitted = assertNotNull(storage.reconfigureReceipt(cmd, frontier.revertClock))
            if (candidate in allowed) {
                assertEquals(ReconfigureReceiptOutcome.Confirmed, withAdmitted.outcome, "$label candidate=$candidate")
                val change = assertNotNull(withAdmitted.change)
                assertEquals(candidate, change.applied.privateInvalidThrough, "$label candidate=$candidate")
                assertEquals(compaction != null, change.compacted, "$label candidate=$candidate")
                assertNull(withAdmitted.decision, "$label candidate=$candidate")
                assertNull(withAdmitted.diagnostic, "$label candidate=$candidate")
                assertEquals(withAdmitted, withoutAdmitted, "$label candidate=$candidate")
            } else {
                assertEquals(ReconfigureReceiptOutcome.Malformed, withAdmitted.outcome, "$label candidate=$candidate")
                assertNull(withAdmitted.change, "$label candidate=$candidate")
                assertNull(withAdmitted.decision, "$label candidate=$candidate")
                assertNotNull(withAdmitted.diagnostic, "$label candidate=$candidate")
                assertEquals(ReconfigureReceiptOutcome.Malformed, withoutAdmitted.outcome, "$label candidate=$candidate")
                assertNull(withoutAdmitted.change, "$label candidate=$candidate")
                assertNull(withoutAdmitted.decision, "$label candidate=$candidate")
                assertNotNull(withoutAdmitted.diagnostic, "$label candidate=$candidate")
            }
        }

        // Cross-binding non-private replacement checkpoints historically accept both prevBound (including null)
        // and max(prevBound, handoffThrough), rejecting every other coordinate (including intermediate positions).
        val nonPrivateCheckpoints = listOf(
            "summary" to CompactionPoint.Summary("summary"),
            "handoff" to CompactionPoint.Handoff(2L, 1),
            "pruned" to CompactionPoint.Pruned(listOf(trailing)),
            "repaired" to CompactionPoint.Repaired(listOf(trailing)),
        )
        for (prevBound in listOf(null, HistoryPosition(1L, 0))) {
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = prevBound)
            val handoffThrough = HistoryPosition(2L, 1)
            val allowed = expectedAllowedBounds(
                bindingCompatible = false,
                compactionHasPrivateContent = false,
                hasNonPrivateReplacementCheckpoint = true,
                hasUnmaskedPrivate = true,
                prevBound = prevBound,
                handoffThrough = handoffThrough,
            )
            val candidates = listOf(
                null,
                HistoryPosition(1L, 0),
                HistoryPosition(2L, 0),
                HistoryPosition(2L, 1),
                HistoryPosition(3L, 0),
                HistoryPosition(4L, 0),
            )
            for ((kind, checkpoint) in nonPrivateCheckpoints) {
                for (candidate in candidates) {
                    checkBound(
                        label = "cross-nonprivate-$kind-prev-$prevBound",
                        previous = previous,
                        targetConfig = deepSeek,
                        seed = { storage ->
                            val f1 = storage.beginTurn().second
                            storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reasoning, trailing))
                        },
                        compaction = checkpoint,
                        candidate = candidate,
                        allowed = allowed,
                    )
                }
            }
        }

        // Unmasked private content coming solely from an existing Native checkpoint falls back to checkpoint position.
        for (prevBound in listOf(null, HistoryPosition(1L, 0))) {
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = prevBound)
            val handoffThrough = HistoryPosition(2L, 0)
            val allowed = expectedAllowedBounds(
                bindingCompatible = false,
                compactionHasPrivateContent = false,
                hasNonPrivateReplacementCheckpoint = true,
                hasUnmaskedPrivate = true,
                prevBound = prevBound,
                handoffThrough = handoffThrough,
            )
            for (candidate in listOf(null, HistoryPosition(1L, 0), HistoryPosition(2L, 0), HistoryPosition(2L, 1), HistoryPosition(3L, 0))) {
                checkBound(
                    label = "cross-replace-native-prev-$prevBound",
                    previous = previous,
                    targetConfig = deepSeek,
                    seed = { storage ->
                        val f1 = storage.beginTurn().second
                        storage.commitIfAt(
                            f1.revertClock,
                            f1.turnClock,
                            f1.mainTrackIndex,
                            listOf(CompactionPoint.Native(encryptedContent = "opaque")),
                        )
                    },
                    compaction = CompactionPoint.Summary("summary"),
                    candidate = candidate,
                    allowed = allowed,
                )
            }
        }

        // With non-empty pending awaits, handoffThrough is (sourceCommitIndex, pending.size).
        for (prevBound in listOf(null, HistoryPosition(1L, 0))) {
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = prevBound)
            val wait = pendingAwait("aw-hist")
            val handoffThrough = HistoryPosition(3L, 1)
            val allowed = expectedAllowedBounds(
                bindingCompatible = false,
                compactionHasPrivateContent = false,
                hasNonPrivateReplacementCheckpoint = true,
                hasUnmaskedPrivate = true,
                prevBound = prevBound,
                handoffThrough = handoffThrough,
            )
            val candidates = listOf(
                null,
                HistoryPosition(1L, 0),
                HistoryPosition(2L, 0),
                HistoryPosition(2L, 1),
                HistoryPosition(3L, 0),
                HistoryPosition(3L, 1),
                HistoryPosition(3L, 2),
                HistoryPosition(4L, 0),
            )
            for (candidate in candidates) {
                checkBound(
                    label = "cross-nonprivate-pending-prev-$prevBound",
                    previous = previous,
                    targetConfig = deepSeek,
                    seed = { storage ->
                        val f1 = storage.beginTurn().second
                        storage.commitIfAt(
                            f1.revertClock,
                            f1.turnClock,
                            f1.mainTrackIndex,
                            listOf(reasoning, Snapshot.PendingTools(listOf(wait))),
                        )
                    },
                    pending = listOf(wait),
                    compaction = CompactionPoint.Summary("summary"),
                    candidate = candidate,
                    allowed = allowed,
                )
            }
        }

        // Without unmasked private content, even a non-private replacement checkpoint preserves prevBound exactly.
        run {
            val prevBound = HistoryPosition(2L, 0)
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = prevBound)
            val allowed = expectedAllowedBounds(
                bindingCompatible = false,
                compactionHasPrivateContent = false,
                hasNonPrivateReplacementCheckpoint = true,
                hasUnmaskedPrivate = false,
                prevBound = prevBound,
                handoffThrough = HistoryPosition(3L, 0),
            )
            for (candidate in listOf(null, HistoryPosition(1L, 0), HistoryPosition(2L, 0), HistoryPosition(3L, 0), HistoryPosition(4L, 0))) {
                checkBound(
                    label = "cross-masked-nonprivate",
                    previous = previous,
                    targetConfig = deepSeek,
                    seed = { storage ->
                        val f1 = storage.beginTurn().second
                        storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reasoning))
                        val f2 = storage.currentMainTrackFrontier()
                        storage.commitIfAt(f2.revertClock, f2.turnClock, f2.mainTrackIndex, listOf(trailing))
                    },
                    compaction = CompactionPoint.Summary("summary"),
                    candidate = candidate,
                    allowed = allowed,
                )
            }
        }
        run {
            val prevBound = HistoryPosition(3L, 0)
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = prevBound)
            val allowed = expectedAllowedBounds(
                bindingCompatible = false,
                compactionHasPrivateContent = false,
                hasNonPrivateReplacementCheckpoint = true,
                hasUnmaskedPrivate = false,
                prevBound = prevBound,
                handoffThrough = HistoryPosition(2L, 0),
            )
            for (candidate in listOf(null, HistoryPosition(2L, 0), HistoryPosition(3L, 0), HistoryPosition(4L, 0))) {
                checkBound(
                    label = "cross-prev-ahead-nonprivate",
                    previous = previous,
                    targetConfig = deepSeek,
                    seed = { storage ->
                        val f1 = storage.beginTurn().second
                        storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reasoning))
                    },
                    compaction = CompactionPoint.Summary("summary"),
                    candidate = candidate,
                    allowed = allowed,
                )
            }
        }
        run {
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = null)
            val allowed = expectedAllowedBounds(
                bindingCompatible = false,
                compactionHasPrivateContent = false,
                hasNonPrivateReplacementCheckpoint = true,
                hasUnmaskedPrivate = false,
                prevBound = null,
                handoffThrough = HistoryPosition(2L, 0),
            )
            for (candidate in listOf(null, HistoryPosition(1L, 0), HistoryPosition(2L, 0), HistoryPosition(3L, 0))) {
                checkBound(
                    label = "cross-clean-nonprivate",
                    previous = previous,
                    targetConfig = deepSeek,
                    seed = { storage ->
                        val f1 = storage.beginTurn().second
                        storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(trailing))
                    },
                    compaction = CompactionPoint.Summary("summary"),
                    candidate = candidate,
                    allowed = allowed,
                )
            }
        }

        // Strict boundaries: no replacement checkpoint requires max(prevBound, handoffThrough); private checkpoints reject all bounds;
        // compatible bindings never advance or clear prevBound even with a replacement checkpoint.
        for (prevBound in listOf(null, HistoryPosition(1L, 0))) {
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = prevBound)
            val handoffThrough = HistoryPosition(2L, 1)
            val allowed = expectedAllowedBounds(
                bindingCompatible = false,
                compactionHasPrivateContent = false,
                hasNonPrivateReplacementCheckpoint = false,
                hasUnmaskedPrivate = true,
                prevBound = prevBound,
                handoffThrough = handoffThrough,
            )
            for (candidate in listOf(null, HistoryPosition(1L, 0), HistoryPosition(2L, 0), HistoryPosition(2L, 1), HistoryPosition(3L, 0))) {
                checkBound(
                    label = "cross-no-checkpoint-prev-$prevBound",
                    previous = previous,
                    targetConfig = deepSeek,
                    seed = { storage ->
                        val f1 = storage.beginTurn().second
                        storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reasoning, trailing))
                    },
                    compaction = null,
                    candidate = candidate,
                    allowed = allowed,
                )
            }
        }
        val privateCheckpoints = listOf(
            "native" to CompactionPoint.Native(encryptedContent = "opaque"),
            "pruned-reasoning" to CompactionPoint.Pruned(listOf(reasoning)),
            "repaired-native" to CompactionPoint.Repaired(listOf(CompactionPoint.Native(encryptedContent = "opaque"))),
        )
        for (prevBound in listOf(null, HistoryPosition(1L, 0))) {
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = prevBound)
            val allowed = expectedAllowedBounds(
                bindingCompatible = false,
                compactionHasPrivateContent = true,
                hasNonPrivateReplacementCheckpoint = false,
                hasUnmaskedPrivate = true,
                prevBound = prevBound,
                handoffThrough = HistoryPosition(2L, 0),
            )
            val candidates = listOf(null, prevBound, HistoryPosition(2L, 0)).distinct()
            for ((kind, checkpoint) in privateCheckpoints) {
                for (candidate in candidates) {
                    checkBound(
                        label = "cross-private-$kind-prev-$prevBound",
                        previous = previous,
                        targetConfig = deepSeek,
                        seed = { storage ->
                            val f1 = storage.beginTurn().second
                            storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reasoning))
                        },
                        compaction = checkpoint,
                        candidate = candidate,
                        allowed = allowed,
                    )
                }
            }
        }
        run {
            val prevBound = HistoryPosition(1L, 0)
            val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA), privateInvalidThrough = prevBound)
            val allowed = expectedAllowedBounds(
                bindingCompatible = true,
                compactionHasPrivateContent = false,
                hasNonPrivateReplacementCheckpoint = true,
                hasUnmaskedPrivate = true,
                prevBound = prevBound,
                handoffThrough = HistoryPosition(2L, 0),
            )
            for (candidate in listOf(null, HistoryPosition(1L, 0), HistoryPosition(2L, 0), HistoryPosition(3L, 0))) {
                checkBound(
                    label = "compat-checkpoint",
                    previous = previous,
                    targetConfig = codexATuned,
                    seed = { storage ->
                        val f1 = storage.beginTurn().second
                        storage.commitIfAt(f1.revertClock, f1.turnClock, f1.mainTrackIndex, listOf(reasoning))
                    },
                    compaction = CompactionPoint.Summary("summary"),
                    candidate = candidate,
                    allowed = allowed,
                )
            }
        }
    }

    test("reconfigureReceipt distinguishes absent, confirmed, Conflict from other controls, and Malformed same-source corruption") {
        val codexA = LlmConfig.Codex("p", OpenAiModelId("m1"), ReasoningEffort.Medium)
        val deepSeek = LlmConfig.DeepSeek("ds", OpenAiModelId("d1"), ReasoningEffort.High)
        val otherDeepSeek = deepSeek.copy(model = OpenAiModelId("d2"))
        val previous = testSettings.copy(runner = AgentRunnerSettings.fresh(codexA))

        suspend fun setupStorage(): Pair<InMemoryKodexAgentStorage, KodexAgentSettings> {
            val storage = InMemoryKodexAgentStorage(previous, testAgent)
            return storage to storage.getSettingsAt(1L)
        }

        fun decisionFor(
            command: TurnControl.ReconfigureExecution,
            revertClock: RevertClock,
            status: SwitchDecisionStatus,
            settingsIndex: Long = 1L,
            rejectionCode: String? = null,
            identity: String = command.switchIdentity(),
        ) = SwitchDecision(
            agentId = testAgent,
            revertClock = revertClock,
            commandId = command.commandId,
            identity = identity,
            settingsIndex = settingsIndex,
            status = status,
            rejectionCode = rejectionCode,
        )

        // Absent record returns null.
        run {
            val (storage, _) = setupStorage()
            val f1 = storage.beginTurn().second
            val cmd = TurnControl.ReconfigureExecution("cmd-absent", f1.revertClock, Target(config = deepSeek), resume = false)
            assertNull(storage.reconfigureReceipt(cmd, f1.revertClock))
        }

        // Legitimate receipts: legacy change (no decision), Applied group, standalone Unchanged and Rejected.
        run {
            val (storage, stored) = setupStorage()
            val f1 = storage.beginTurn().second
            val cmd = TurnControl.ReconfigureExecution("cmd-ok-legacy", f1.revertClock, Target(config = deepSeek), resume = false)
            val applied = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek))
            storage.commitIfAt(
                f1.revertClock, f1.turnClock, f1.mainTrackIndex,
                listOf(applied),
                sourceEventIds = mapOf(0 to "control:${cmd.commandId}"),
            )
            val receipt = assertNotNull(storage.reconfigureReceipt(cmd, f1.revertClock))
            assertEquals(ReconfigureReceiptOutcome.Confirmed, receipt.outcome)
            assertEquals(applied, assertNotNull(receipt.change).applied)
            assertNull(receipt.decision)
            assertNull(receipt.diagnostic)
        }
        run {
            val (storage, stored) = setupStorage()
            val f1 = storage.beginTurn().second
            val cmd = TurnControl.ReconfigureExecution("cmd-ok-applied", f1.revertClock, Target(config = deepSeek), resume = false)
            val applied = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek))
            val decision = decisionFor(cmd, f1.revertClock, SwitchDecisionStatus.Applied)
            storage.commitIfAt(
                f1.revertClock, f1.turnClock, f1.mainTrackIndex,
                listOf(applied, decision.asEvidence()),
                sourceEventIds = mapOf(0 to "control:${cmd.commandId}"),
            )
            val receipt = assertNotNull(storage.reconfigureReceipt(cmd, f1.revertClock))
            assertEquals(ReconfigureReceiptOutcome.Confirmed, receipt.outcome)
            assertEquals(applied, assertNotNull(receipt.change).applied)
            assertEquals(decision, receipt.decision)
            assertNull(receipt.diagnostic)
        }
        for ((status, code) in listOf(
            SwitchDecisionStatus.Unchanged to null,
            SwitchDecisionStatus.Rejected to SwitchLlmRejection.Unsupported.name,
        )) {
            val (storage, _) = setupStorage()
            val f1 = storage.beginTurn().second
            val cmd = TurnControl.ReconfigureExecution("cmd-ok-$status", f1.revertClock, Target(config = deepSeek), resume = false)
            val decision = decisionFor(cmd, f1.revertClock, status, rejectionCode = code)
            storage.commitIfAt(
                f1.revertClock, f1.turnClock, f1.mainTrackIndex,
                listOf(decision.asEvidence()),
                sourceEventIds = mapOf(0 to "control:${cmd.commandId}"),
            )
            val receipt = assertNotNull(storage.reconfigureReceipt(cmd, f1.revertClock))
            assertEquals(ReconfigureReceiptOutcome.Confirmed, receipt.outcome)
            assertNull(receipt.change)
            assertEquals(decision, receipt.decision)
            assertNull(receipt.diagnostic)
        }

        // Conflict: source is proven occupied by another control commit or a valid SwitchEvidence with a different identity.
        run {
            val (storage, _) = setupStorage()
            val f1 = storage.beginTurn().second
            val cmd = TurnControl.ReconfigureExecution("cmd-conflict-steer", f1.revertClock, Target(config = deepSeek), resume = false)
            storage.commitIfAt(
                f1.revertClock, f1.turnClock, f1.mainTrackIndex,
                listOf(StableUserMessage(listOf(ContentItem.InputText("other-control")))),
                sourceEventIds = mapOf(0 to "control:${cmd.commandId}"),
            )
            val receipt = assertNotNull(storage.reconfigureReceipt(cmd, f1.revertClock))
            assertEquals(ReconfigureReceiptOutcome.Conflict, receipt.outcome)
            assertNull(receipt.change)
            assertNull(receipt.decision)
            assertNull(receipt.diagnostic)
        }
        for ((status, code) in listOf(
            SwitchDecisionStatus.Unchanged to null,
            SwitchDecisionStatus.Rejected to SwitchLlmRejection.Unsupported.name,
        )) {
            val (storage, _) = setupStorage()
            val f1 = storage.beginTurn().second
            val cmd = TurnControl.ReconfigureExecution("cmd-conflict-decision-$status", f1.revertClock, Target(config = deepSeek), resume = false)
            val other = cmd.copy(intent = Target(config = otherDeepSeek))
            val otherDecision = decisionFor(other, f1.revertClock, status, rejectionCode = code)
            storage.commitIfAt(
                f1.revertClock, f1.turnClock, f1.mainTrackIndex,
                listOf(otherDecision.asEvidence()),
                sourceEventIds = mapOf(0 to "control:${cmd.commandId}"),
            )
            val receipt = assertNotNull(storage.reconfigureReceipt(cmd, f1.revertClock))
            assertEquals(ReconfigureReceiptOutcome.Conflict, receipt.outcome)
            assertNull(receipt.change)
            assertNull(receipt.decision)
            assertNull(receipt.diagnostic)
        }
        run {
            val (storage, stored) = setupStorage()
            val f1 = storage.beginTurn().second
            val cmd = TurnControl.ReconfigureExecution("cmd-conflict-applied", f1.revertClock, Target(config = deepSeek), resume = false)
            val other = cmd.copy(intent = Target(config = otherDeepSeek))
            val applied = stored.copy(runner = AgentRunnerSettings.fresh(otherDeepSeek))
            val otherDecision = decisionFor(other, f1.revertClock, SwitchDecisionStatus.Applied)
            storage.commitIfAt(
                f1.revertClock, f1.turnClock, f1.mainTrackIndex,
                listOf(applied, otherDecision.asEvidence()),
                sourceEventIds = mapOf(0 to "control:${cmd.commandId}"),
            )
            val receipt = assertNotNull(storage.reconfigureReceipt(cmd, f1.revertClock))
            assertEquals(ReconfigureReceiptOutcome.Conflict, receipt.outcome)
            assertNull(receipt.change)
            assertNull(receipt.decision)
            assertNull(receipt.diagnostic)
        }

        // Malformed: same-source structural or metadata corruption must never be misclassified as Conflict.
        suspend fun assertMalformed(
            label: String,
            resume: Boolean = false,
            build: (stored: KodexAgentSettings, cmd: TurnControl.ReconfigureExecution, revertClock: RevertClock) -> Pair<List<AgentCommit>, Int>,
        ) {
            val (storage, stored) = setupStorage()
            val f1 = storage.beginTurn().second
            val cmd = TurnControl.ReconfigureExecution("cmd-malformed-$label", f1.revertClock, Target(config = deepSeek), resume = resume)
            val (commits, sourcePart) = build(stored, cmd, f1.revertClock)
            storage.commitIfAt(
                f1.revertClock, f1.turnClock, f1.mainTrackIndex,
                commits,
                sourceEventIds = mapOf(sourcePart to "control:${cmd.commandId}"),
            )
            val receipt = assertNotNull(storage.reconfigureReceipt(cmd, f1.revertClock))
            assertEquals(ReconfigureReceiptOutcome.Malformed, receipt.outcome, label)
            assertNull(receipt.change, label)
            assertNull(receipt.decision, label)
            assertNotNull(receipt.diagnostic, label)
        }

        assertMalformed("standalone-invalid-schema") { _, _, _ ->
            listOf(ArchivedLog.SwitchEvidence(buildJsonObject { put("status", "Applied") })) to 0
        }
        assertMalformed("standalone-applied-status") { _, cmd, rc ->
            listOf(decisionFor(cmd, rc, SwitchDecisionStatus.Applied).asEvidence()) to 0
        }
        assertMalformed("standalone-clock-mismatch") { _, cmd, rc ->
            listOf(decisionFor(cmd, RevertClock(rc.value + 1L), SwitchDecisionStatus.Unchanged, identity = cmd.switchIdentity()).asEvidence()) to 0
        }
        assertMalformed("standalone-settings-index-mismatch") { _, cmd, rc ->
            listOf(decisionFor(cmd, rc, SwitchDecisionStatus.Unchanged, settingsIndex = 2L).asEvidence()) to 0
        }
        assertMalformed("standalone-nonzero-part") { _, cmd, rc ->
            listOf(
                StableUserMessage(listOf(ContentItem.InputText("prefix"))),
                decisionFor(cmd, rc, SwitchDecisionStatus.Unchanged).asEvidence(),
            ) to 1
        }
        assertMalformed("group-invalid-evidence-schema") { stored, _, _ ->
            val applied = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek))
            listOf(applied, ArchivedLog.SwitchEvidence(buildJsonObject { put("corrupt", true) })) to 0
        }
        assertMalformed("group-rejected-status") { stored, cmd, rc ->
            val applied = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek))
            listOf(applied, decisionFor(cmd, rc, SwitchDecisionStatus.Rejected, rejectionCode = SwitchLlmRejection.Unsupported.name).asEvidence()) to 0
        }
        assertMalformed("group-command-id-mismatch") { stored, cmd, rc ->
            val applied = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek))
            val wrongCmd = cmd.copy(commandId = "other-${cmd.commandId}")
            listOf(applied, decisionFor(wrongCmd, rc, SwitchDecisionStatus.Applied, identity = cmd.switchIdentity()).asEvidence()) to 0
        }
        assertMalformed("group-settings-index-mismatch") { stored, cmd, rc ->
            val applied = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek))
            listOf(applied, decisionFor(cmd, rc, SwitchDecisionStatus.Applied, settingsIndex = 2L).asEvidence()) to 0
        }
        assertMalformed("group-duplicate-evidence") { stored, cmd, rc ->
            val applied = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek))
            val evidence = decisionFor(cmd, rc, SwitchDecisionStatus.Applied).asEvidence()
            listOf(applied, evidence, evidence) to 0
        }
        assertMalformed("group-misplaced-evidence") { stored, cmd, rc ->
            val applied = stored.copy(
                runner = AgentRunnerSettings.fresh(deepSeek),
                windowNumber = stored.windowNumber + 1,
                previousWindowId = stored.windowId,
                windowId = "w-next",
            )
            val evidence = decisionFor(cmd, rc, SwitchDecisionStatus.Applied).asEvidence()
            listOf(applied, CompactionPoint.Summary("summary"), evidence) to 0
        }
        assertMalformed("group-missing-resume", resume = true) { stored, _, _ ->
            val applied = stored.copy(runner = AgentRunnerSettings.fresh(deepSeek))
            listOf(applied) to 0
        }
    }
}
