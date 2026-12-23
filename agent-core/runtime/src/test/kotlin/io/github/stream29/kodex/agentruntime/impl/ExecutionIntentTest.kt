package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.AutoCompactionTokenLimit
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.AcpOptions
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Target
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Workspace
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private val epoch = RevertClock(0)
private val acp = AgentProviderConfig.Acp("client", mapOf("keep" to "x", "change" to "old", "remove" to "y"))
private val acpSettings = testSettings.copy(runner = AgentRunnerSettings.Acp(acp))

val executionIntentTest by testSuite {
    test("combined changes retain explicit fields and entering from ACP requires a real selection") {
        val patch = Target(testSettings.cwd.copy(path = "child"), ResponsesPatch(reasoningEffort = ReasoningEffort.High))
        val request = assertNotNull(testSettings.resolveIntent(patch, epoch, null))
        assertEquals("/test/child", request.cwd.path)
        assertEquals(ResponsesExplicitFields(false, false, true, false), request.explicit)
        assertNull(acpSettings.resolveIntent(patch, epoch, null))
        val entry = AgentProviderConfig.Responses("catalog", OpenAiModelId("deepseek-flash"), ReasoningEffort.High)
        assertEquals(entry, acpSettings.resolveIntent(patch, epoch, null, entry)?.providerConfig)
        assertEquals(ResponsesExplicitFields(true, false, false, false),
            testSettings.resolveIntent(ResponsesPatch(providerId = "gateway"), epoch, null)?.explicit)
    }

    test("working directory patches resolve relative paths and preserve the runner for both protocols") {
        for (settings in listOf(testSettings, acpSettings)) {
            for ((input, expected) in listOf("child" to "/test/child", "/absolute" to "/absolute", "~/home" to "~/home")) {
                val request = assertNotNull(settings.resolveIntent(Workspace(ExecutionWorkspace(input)), epoch, null))
                assertEquals(settings.cwd.copy(path = expected), request.cwd)
                assertEquals(settings.runner.providerConfig, request.providerConfig)
            }
        }
        val windows = testSettings.copy(cwd = AgentCwd("windows", "C:\\repo"))
        assertEquals("C:\\repo\\child", windows.resolveIntent(Workspace(ExecutionWorkspace("child")), epoch, null)?.cwd?.path)
    }

    test("workspace changes keep the runner; cross-environment ACP and relative cross-environment paths are rejected") {
        val sameEnvironment = Workspace(acpSettings.cwd.copy(path = "sibling"))
        assertEquals(AgentCwd("test-env", "/test/sibling"), acpSettings.resolveIntent(sameEnvironment, epoch, null)?.cwd)
        for (path in listOf("/dest", "~", "relative")) {
            val target = AgentCwd("other-env", path)
            val intent = Workspace(target)
            assertEquals(SwitchLlmRejection.AcpEnvironmentMismatch.name, assertFailsWith<RejectedControl> {
                acpSettings.resolveIntent(intent, epoch, null)
            }.code)
            if (path == "relative") {
                assertEquals(SwitchLlmRejection.InvalidWorkspace.name, assertFailsWith<RejectedControl> {
                    testSettings.resolveIntent(intent, epoch, null)
                }.code)
            } else {
                val request = assertNotNull(testSettings.resolveIntent(intent, epoch, null))
                assertEquals(target, request.cwd)
                assertEquals(testSettings.runner.providerConfig, request.providerConfig)
            }
        }
    }

    test("ACP option patches preserve unlisted keys and remove keys set to null") {
        val intent = AcpOptions(mapOf("change" to "new", "remove" to null, "add" to "z"))
        val config = acpSettings.resolveIntent(intent, epoch, null)?.providerConfig
        assertEquals(acp.copy(configOverrides = mapOf("keep" to "x", "change" to "new", "add" to "z")), config)
        assertNull(testSettings.resolveIntent(intent, epoch, null))
        assertEquals(
            acp.copy(configOverrides = acp.configOverrides - "remove"),
            acpSettings.resolveIntent(AcpOptions(mapOf("remove" to null)), epoch, null)?.providerConfig,
        )

        val frozen = testSettings.copy(
            runner = AgentRunnerSettings.Acp(
                providerConfig = AgentProviderConfig.Acp("client", mapOf("keep" to "x")),
                frozenDefaultModel = "model-a",
            ),
        )
        // Non-model patches and workspace changes retain frozenDefaultModel.
        assertEquals(
            "model-a",
            frozen.resolveIntent(AcpOptions(mapOf("thought_level" to "high")), epoch, null)?.acpOptions?.frozenDefaultModel,
        )
        assertEquals(
            "model-a",
            frozen.resolveIntent(Workspace(ExecutionWorkspace("child")), epoch, null)?.acpOptions?.frozenDefaultModel,
        )
        // ACP manages its own context, so neither setting nor clearing a host limit applies.
        assertNull(frozen.resolveIntent(AutoCompactionTokenLimit(180_000L), epoch, null))
        assertNull(frozen.resolveIntent(AutoCompactionTokenLimit(null), epoch, null))
        // Explicit model set or explicit model unset clears frozenDefaultModel.
        val setModel = assertNotNull(frozen.resolveIntent(AcpOptions(mapOf("model" to "model-b")), epoch, null))
        assertEquals(mapOf("keep" to "x", "model" to "model-b"), (setModel.providerConfig as AgentProviderConfig.Acp).configOverrides)
        assertNull(setModel.acpOptions?.frozenDefaultModel)
        val unsetModel = assertNotNull(frozen.resolveIntent(AcpOptions(mapOf("model" to null)), epoch, null))
        assertEquals(mapOf("keep" to "x"), (unsetModel.providerConfig as AgentProviderConfig.Acp).configOverrides)
        assertNull(unsetModel.acpOptions?.frozenDefaultModel)
        // Same-client ExecutionRunnerTarget keeps frozenDefaultModel only when model is absent.
        assertEquals(
            "model-a",
            frozen.resolveIntent(Target(runner = ExecutionRunnerTarget.Acp("client", mapOf("keep" to "y"))), epoch, null)
                ?.acpOptions?.frozenDefaultModel,
        )
        assertNull(
            frozen.resolveIntent(Target(runner = ExecutionRunnerTarget.Acp("client", mapOf("model" to "model-b"))), epoch, null)
                ?.acpOptions?.frozenDefaultModel,
        )
    }

    test("auto-compaction token limit patches preserve cwd and runner while updating or clearing the limit") {
        val setRequest = assertNotNull(testSettings.resolveIntent(AutoCompactionTokenLimit(180_000L), epoch, null))
        assertEquals(testSettings.cwd, setRequest.cwd)
        assertEquals(testSettings.runner.providerConfig, setRequest.providerConfig)
        assertEquals(true, setRequest.updateAutoCompactionTokenLimit)
        assertEquals(180_000L, setRequest.autoCompactionTokenLimit)

        val clearRequest = assertNotNull(
            testSettings.copy(autoCompactionTokenLimit = 180_000L)
                .resolveIntent(AutoCompactionTokenLimit(null), epoch, null),
        )
        assertEquals(true, clearRequest.updateAutoCompactionTokenLimit)
        assertNull(clearRequest.autoCompactionTokenLimit)
    }
}
