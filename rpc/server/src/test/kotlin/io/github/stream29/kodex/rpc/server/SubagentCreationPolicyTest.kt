package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentCreationMode
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelServiceTier
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

val subagentCreationPolicyTest by testSuite {
    test("a rejecting parent avoids even consulting the model catalog") {
        val parent = KodexAgentSettings(
            environmentId = FixtureDaemonId,
            runner = AgentRunnerSettings.Responses(model = OpenAiModelId("parent")),
            subagentCreationMode = SubagentCreationMode.Reject,
        )
        assertEquals(
            SubagentCreationDecision.Rejected.CreationRejected,
            decideSubagentCreation(
                parent = parent,
                environmentId = FixtureDaemonId,
                modelOverride = null,
                effortOverride = null,
                directoryOverride = "not an absolute directory",
                models = { _ -> error("No model catalog lookup for rejected policy") },
                resolveDirectory = { _, _ -> error("No directory lookup for rejected policy") },
            ),
        )
    }

    test("one snapshot provides defaults and explicit overrides do not copy history or run identity") {
        val parentDirectory = SystemCoroutineFileSystem.resolve(Path(".")).toString()
        val childDirectory = SystemCoroutineFileSystem.resolve(SystemTemporaryDirectory).toString()
        val parentRunner = AgentRunnerSettings.Responses(
            model = OpenAiModelId("default-model"),
            reasoning = Reasoning(ReasoningEffort.High),
            serviceTier = ServiceTier.Ultrafast,
            turnState = "private provider state",
            sessionId = "parent-provider-session",
        )
        val parent = KodexAgentSettings(
            environmentId = FixtureDaemonId,
            cwd = parentDirectory,
            name = "do not copy",
            runner = parentRunner,
            requestUserInputMode = RequestUserInputMode.NoQuestion,
            turnId = "parent-turn",
            windowId = "parent-window",
        )
        val effective = assertIs<SubagentCreationDecision.Allowed>(
            decideSubagentCreation(
                parent = parent,
                environmentId = FixtureDaemonId,
                modelOverride = null,
                effortOverride = null,
                directoryOverride = null,
                models = { _ -> emptyList() },
                resolveDirectory = ::resolveSpawnDirectory,
            ),
        ).settings
        val effectiveRunner = assertIs<AgentRunnerSettings.Responses>(effective.runner)
        assertEquals(parentRunner.model, effectiveRunner.model)
        assertEquals(parentRunner.reasoning.effort, effectiveRunner.reasoning.effort)
        assertEquals(parentDirectory, effective.cwd)
        assertEquals(parentRunner.serviceTier, effectiveRunner.serviceTier)
        assertEquals(parent.requestUserInputMode, effective.requestUserInputMode)
        assertEquals(SubagentCreationMode.AutoApprove, effective.subagentCreationMode)
        assertEquals("", effective.name)
        assertEquals("", effective.turnId)
        assertEquals("", effective.windowId)
        assertNull(effectiveRunner.turnState)
        assertNull(effectiveRunner.sessionId)

        val overriddenModel = OpenAiModelId("selected-model")
        val catalog = listOf(
            ModelInfo(
                slug = overriddenModel,
                displayName = "Selected",
                supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "Medium")),
                serviceTiers = listOf(ModelServiceTier(checkNotNull(parentRunner.serviceTier.requestValue), "Fast", "Fast routing")),
            ),
        )
        val overridden = assertIs<SubagentCreationDecision.Allowed>(
            decideSubagentCreation(
                parent = parent,
                environmentId = FixtureDaemonId,
                modelOverride = overriddenModel,
                effortOverride = ReasoningEffort.Medium,
                directoryOverride = childDirectory,
                models = { _ -> catalog },
                resolveDirectory = ::resolveSpawnDirectory,
            ),
        ).settings
        assertEquals(
            effective.copy(
                cwd = childDirectory,
                runner = effectiveRunner.copy(
                    model = overriddenModel,
                    reasoning = Reasoning(ReasoningEffort.Medium),
                ),
            ),
            overridden,
        )
        assertEquals(ReasoningEffort.High, parentRunner.reasoning.effort)
    }

    test("invalid directory, model, effort and service tier are rejected before creation") {
        val cwd = SystemCoroutineFileSystem.resolve(SystemTemporaryDirectory).toString()
        val known = OpenAiModelId("known")
        val parent = KodexAgentSettings(
            environmentId = FixtureDaemonId,
            cwd = cwd,
            runner = AgentRunnerSettings.Responses(model = known),
        )
        val catalog = listOf(
            ModelInfo(
                known,
                "Known",
                supportedReasoningLevels = listOf(ReasoningEffortPreset(ReasoningEffort.Medium, "Medium")),
            ),
        )
        assertEquals(
            SubagentCreationDecision.Rejected.InvalidDirectory,
            decideSubagentCreation(parent, FixtureDaemonId, null, null, "relative", models = { _ -> catalog }, resolveDirectory = ::resolveSpawnDirectory),
        )
        assertEquals(
            SubagentCreationDecision.Rejected.InvalidDirectory,
            decideSubagentCreation(parent, FixtureDaemonId, null, null, "\u0000", models = { _ -> catalog }, resolveDirectory = ::resolveSpawnDirectory),
        )
        assertEquals(
            SubagentCreationDecision.Rejected.InvalidConfiguration,
            decideSubagentCreation(parent, FixtureDaemonId, OpenAiModelId("missing"), null, null, models = { _ -> catalog }, resolveDirectory = ::resolveSpawnDirectory),
        )
        assertEquals(
            SubagentCreationDecision.Rejected.InvalidConfiguration,
            decideSubagentCreation(parent, FixtureDaemonId, known, ReasoningEffort.High, null, models = { _ -> catalog }, resolveDirectory = ::resolveSpawnDirectory),
        )
        assertEquals(
            SubagentCreationDecision.Rejected.InvalidConfiguration,
            decideSubagentCreation(
                parent.copy(runner = AgentRunnerSettings.Responses(model = known, serviceTier = ServiceTier.Ultrafast)),
                FixtureDaemonId,
                known,
                null,
                null,
                models = { _ -> catalog },
                resolveDirectory = ::resolveSpawnDirectory,
            ),
        )
    }
}

private fun resolveSpawnDirectory(value: String, mustBeAbsolute: Boolean): String? =
    value.takeIf { it.isNotBlank() && '\u0000' !in it && (!mustBeAbsolute || Path(it).isAbsolute) }
