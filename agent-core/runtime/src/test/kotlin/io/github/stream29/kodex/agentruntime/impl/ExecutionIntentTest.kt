package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ArchivedLog
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.ResponsesPreferences
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Target
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Workspace
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.agentturn.contract.PromptCacheKeyChange
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

private val acp = LlmConfig.Acp("client", mapOf("keep" to "x", "change" to "old", "remove" to "y"))
private val acpSettings = testSettings.copy(runner = AgentRunnerSettings.fresh(acp))

private suspend fun KodexAgentSettings.admitWithStatus(
    intent: ExecutionConfigurationIntent,
    resolveResponses: suspend (Recorded<LlmConfig.Responses, FixedLegacyResponses>) -> LlmConfig.Responses? = { recorded ->
        when (recorded) {
            is Recorded.Current -> recorded.value
            is Recorded.Legacy -> null
        }
    },
    resolveGemini: suspend (LlmConfig.Gemini) -> LlmConfig.Gemini? = { it },
    acpDefaultModel: suspend (clientId: String, environmentId: String) -> String? = { _, _ -> null },
): Pair<KodexAgentSettings, Boolean> {
    val admission = ExecutionAdmission(
        resolveResponses = resolveResponses,
        resolveGemini = resolveGemini,
        acpDefaultModel = acpDefaultModel,
        guardDirectory = { _, target -> target to {} },
    )
    val admitted = admission.resolve(this, intent)
    return try {
        admitted.settings to admitted.unchanged
    } finally {
        admitted.releaseGuard?.invoke()
    }
}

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
): KodexAgentSettings = admitWithStatus(
    intent = intent,
    resolveResponses = resolveResponses,
    resolveGemini = resolveGemini,
    acpDefaultModel = acpDefaultModel,
).first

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
                parallelToolCalls = false,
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
        assertFalse(tunedRunner.parallelToolCalls)
        assertEquals("cache-1", tunedRunner.promptCacheKey)
        assertNull(tunedRunner.installationId)
        assertNull(tunedRunner.sessionId)

        val sameCwdTuned = withPrefs.admit(Target(config = tunedConfig)).runner as AgentRunnerSettings.Responses
        assertFalse(sameCwdTuned.parallelToolCalls)
        assertEquals("inst-1", sameCwdTuned.installationId)
        assertEquals("sess-1", sameCwdTuned.sessionId)

        val workspaceOnly = withPrefs.admit(Workspace(ExecutionWorkspace("child"))).runner as AgentRunnerSettings.Responses
        assertFalse(workspaceOnly.parallelToolCalls)

        val deepSeekConfig = LlmConfig.DeepSeek("deepseek", OpenAiModelId("deepseek-flash"), ReasoningEffort.High)
        val switched = withPrefs.admit(Target(config = deepSeekConfig))
        assertEquals(bound, switched.privateInvalidThrough)
        val switchedRunner = switched.runner as AgentRunnerSettings.Responses
        assertEquals(Recorded.Current(deepSeekConfig), switchedRunner.providerConfig)
        assertEquals(emptySet(), switchedRunner.include)
        assertTrue(switchedRunner.parallelToolCalls)
        assertNull(switchedRunner.promptCacheKey)
        assertNull(switchedRunner.installationId)
        assertNull(switchedRunner.sessionId)

        assertEquals(SwitchLlmRejection.TargetUnavailable.name, assertFailsWith<RejectedControl> {
            acpSettings.admit(Target(config = deepSeekConfig), resolveResponses = { null })
        }.code)
        assertEquals(SwitchLlmRejection.Unsupported.name, assertFailsWith<RejectedControl> {
            withPrefs.admit(Target(config = deepSeekConfig), resolveResponses = { null })
        }.code)

        val defaultCodex = testSettings.copy(
            privateInvalidThrough = bound,
            runner = AgentRunnerSettings.Responses(
                providerConfig = Recorded.Current(codexBase),
                promptCacheKey = "cache-1",
            ),
        )
        assertTrue((defaultCodex.runner as AgentRunnerSettings.Responses).parallelToolCalls)
        val (keepTrue, keepTrueUnchanged) = defaultCodex.admitWithStatus(ResponsesPreferences(parallelToolCalls = null))
        assertTrue(keepTrueUnchanged)
        assertTrue((keepTrue.runner as AgentRunnerSettings.Responses).parallelToolCalls)
        val (disabled, disabledUnchanged) = defaultCodex.admitWithStatus(
            ResponsesPreferences(parallelToolCalls = false, promptCacheKey = PromptCacheKeyChange.Clear),
        )
        assertFalse(disabledUnchanged)
        assertEquals(bound, disabled.privateInvalidThrough)
        val disabledRunner = disabled.runner as AgentRunnerSettings.Responses
        assertFalse(disabledRunner.parallelToolCalls)
        assertNull(disabledRunner.promptCacheKey)
        assertEquals(Recorded.Current(codexBase), disabledRunner.providerConfig)
        val (keepFalse, keepFalseUnchanged) = disabled.admitWithStatus(ResponsesPreferences(parallelToolCalls = null))
        assertTrue(keepFalseUnchanged)
        assertFalse((keepFalse.runner as AgentRunnerSettings.Responses).parallelToolCalls)
        val (reenabled, reenabledUnchanged) = disabled.admitWithStatus(ResponsesPreferences(parallelToolCalls = true))
        assertFalse(reenabledUnchanged)
        assertTrue((reenabled.runner as AgentRunnerSettings.Responses).parallelToolCalls)
        assertEquals(bound, reenabled.privateInvalidThrough)
        assertEquals("INVALID_PAYLOAD", assertFailsWith<RejectedControl> {
            acpSettings.admit(ResponsesPreferences(parallelToolCalls = false))
        }.code)
    }

    test("legacy recorded Responses resolve strictly via resolveResponses without mutating intent semantics") {
        val legacy = FixedLegacyResponses("legacy-p", OpenAiModelId("legacy-m"), ReasoningEffort.High, ServiceTier.Fast)
        val legacySettings = testSettings.copy(
            runner = AgentRunnerSettings.Responses(Recorded.Legacy(legacy)),
        )
        assertTrue((legacySettings.runner as AgentRunnerSettings.Responses).parallelToolCalls)
        val resolved = LlmConfig.Codex("legacy-p", OpenAiModelId("legacy-m"), ReasoningEffort.High, ServiceTier.Fast)
        val (updated, unchanged) = legacySettings.admitWithStatus(
            ResponsesPreferences(parallelToolCalls = false),
            resolveResponses = { recorded ->
                assertEquals(Recorded.Legacy(legacy), recorded)
                resolved
            },
        )
        assertFalse(unchanged)
        val runner = updated.runner as AgentRunnerSettings.Responses
        assertEquals(Recorded.Current(resolved), runner.providerConfig)
        assertFalse(runner.parallelToolCalls)

        val wrongTier = resolved.copy(tier = null)
        assertEquals(SwitchLlmRejection.Unsupported.name, assertFailsWith<RejectedControl> {
            legacySettings.admit(
                ResponsesPreferences(parallelToolCalls = false),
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

    test("PG33 archived switch payload remains opaque even for an unknown historical shape") {
        val payload = """{"status":"Applied","blocked":true,"settings_index":52195,"extra":[1,null]}"""
        val row = CommitType.LogOther.decodePayloadJson(
            """{"type":"Log.Other.SwitchEvidence","evidence":$payload}""",
        )
        assertEquals(Json.parseToJsonElement(payload), assertIs<ArchivedLog.SwitchEvidence>(row).evidence)
    }

    test("redelivery resolves a relative workspace against the current directory") {
        val relative = Workspace(ExecutionWorkspace("child"))
        val first = testSettings.admit(relative)
        assertEquals("/test/child/child", first.admit(relative).cwd.path)
    }
}
