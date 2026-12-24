package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.AutoCompactionTokenLimit
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.AcpOptions
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Target
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Workspace
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private val acp = AgentProviderConfig.Acp("client", mapOf("keep" to "x", "change" to "old", "remove" to "y"))
private val acpSettings = testSettings.copy(runner = AgentRunnerSettings.Acp(acp))

private suspend fun KodexAgentSettings.admit(
    intent: ExecutionConfigurationIntent,
    entry: AgentProviderConfig.Responses? = null,
): KodexAgentSettings {
    val admission = ExecutionAdmission(
        resolveResponses = { previous, patch ->
            previous?.let { patch.applyTo(AgentRunnerSettings.Responses(it)).providerConfig } ?: entry
        },
        resolveGemini = { error("Unexpected Gemini selection") },
        acpDefaultModel = { _, _ -> null },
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
    test("combined changes retain explicit fields and entering from ACP requires a real selection") {
        val effort = ResponsesPatch(reasoningEffort = ReasoningEffort.High)
        val patch = Target(testSettings.cwd.copy(path = "child"), effort)
        val original = testSettings.runner.providerConfig as AgentProviderConfig.Responses
        val request = testSettings.admit(patch)
        assertEquals("/test/child", request.cwd.path)
        assertEquals(original.copy(reasoningEffort = ReasoningEffort.High), request.runner.providerConfig)
        assertEquals(SwitchLlmRejection.TargetUnavailable.name, assertFailsWith<RejectedControl> {
            acpSettings.admit(patch)
        }.code)
        val entry = AgentProviderConfig.Responses("catalog", OpenAiModelId("deepseek-flash"), ReasoningEffort.High)
        val switched = acpSettings.admit(patch, entry)
        assertEquals("/test/child", switched.cwd.path)
        assertEquals(entry, switched.runner.providerConfig)
        val gateway = ResponsesPatch(providerId = "gateway")
        assertEquals(original.copy(providerId = "gateway"), testSettings.admit(gateway).runner.providerConfig)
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

    test("ACP option patches preserve unlisted keys and remove keys set to null") {
        val intent = AcpOptions(mapOf("change" to "new", "remove" to null, "add" to "z"))
        val config = acpSettings.admit(intent).runner.providerConfig
        assertEquals(acp.copy(configOverrides = mapOf("keep" to "x", "change" to "new", "add" to "z")), config)
        assertEquals("INVALID_PAYLOAD", assertFailsWith<RejectedControl> { testSettings.admit(intent) }.code)
        assertEquals(
            acp.copy(configOverrides = acp.configOverrides - "remove"),
            acpSettings.admit(AcpOptions(mapOf("remove" to null))).runner.providerConfig,
        )

        val frozen = testSettings.copy(
            runner = AgentRunnerSettings.Acp(
                providerConfig = AgentProviderConfig.Acp("client", mapOf("keep" to "x")),
                frozenDefaultModel = "model-a",
            ),
        )
        suspend fun acpTarget(change: ExecutionConfigurationIntent) = frozen.admit(change).runner as AgentRunnerSettings.Acp
        // Non-model patches and workspace changes retain frozenDefaultModel.
        assertEquals(
            "model-a",
            acpTarget(AcpOptions(mapOf("thought_level" to "high"))).frozenDefaultModel,
        )
        assertEquals(
            "model-a",
            acpTarget(Workspace(ExecutionWorkspace("child"))).frozenDefaultModel,
        )
        // ACP manages its own context, so neither setting nor clearing a host limit applies.
        for (limit in listOf(180_000L, null)) {
            assertEquals("INVALID_PAYLOAD", assertFailsWith<RejectedControl> {
                frozen.admit(AutoCompactionTokenLimit(limit))
            }.code)
        }
        // Explicit model set or explicit model unset clears frozenDefaultModel.
        val setModel = acpTarget(AcpOptions(mapOf("model" to "model-b")))
        assertEquals(mapOf("keep" to "x", "model" to "model-b"), setModel.providerConfig.configOverrides)
        assertNull(setModel.frozenDefaultModel)
        val unsetModel = acpTarget(AcpOptions(mapOf("model" to null)))
        assertEquals(mapOf("keep" to "x"), unsetModel.providerConfig.configOverrides)
        assertNull(unsetModel.frozenDefaultModel)
        // Same-client ExecutionRunnerTarget keeps frozenDefaultModel only when model is absent.
        assertEquals(
            "model-a",
            acpTarget(Target(runner = ExecutionRunnerTarget.Acp("client", mapOf("keep" to "y")))).frozenDefaultModel,
        )
        assertNull(
            acpTarget(Target(runner = ExecutionRunnerTarget.Acp("client", mapOf("model" to "model-b")))).frozenDefaultModel,
        )
    }

    test("auto-compaction token limit patches preserve cwd and runner while updating or clearing the limit") {
        val setRequest = testSettings.admit(AutoCompactionTokenLimit(180_000L))
        assertEquals(testSettings.cwd, setRequest.cwd)
        assertEquals(testSettings.runner.providerConfig, setRequest.runner.providerConfig)
        assertEquals(testSettings.copy(autoCompactionTokenLimit = 180_000L), setRequest)
        assertEquals(180_000L, setRequest.autoCompactionTokenLimit)

        val clearRequest = setRequest.admit(AutoCompactionTokenLimit(null))
        assertEquals(testSettings, clearRequest)
        assertNull(clearRequest.autoCompactionTokenLimit)
    }
}
