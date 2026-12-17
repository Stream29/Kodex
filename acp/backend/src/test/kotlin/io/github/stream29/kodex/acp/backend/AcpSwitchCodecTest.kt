package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AcpSwitchCodecTest {
    @Test
    fun switchCodecOnlyReusesAnAcpCursorMatchingTheTargetBinding() = runTest {
        val source = acpSettings()
        val cursor = ContinuationCursor.Acp("acp", source.cwd, "ext-current")
        val target = SwitchLlmRequest(source.cwd, AgentProviderConfig.Acp("acp", mapOf("model" to "new")))
        assertTrue(AcpSwitchCodec.canReuseContinuation(source, cursor, target))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source.copy(cwd = source.cwd.copy(path = "/unrelated")), cursor, target))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(providerConfig = AgentProviderConfig.Acp("different"))))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(cwd = source.cwd.copy(path = "/different"))))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(cwd = source.cwd.copy(environmentId = "different"))))

        val responses = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("other"))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(providerConfig = responses)))
        assertFalse(AcpSwitchCodec.canReuseContinuation(
            source.copy(runner = AgentRunnerSettings.fresh(responses)),
            ContinuationCursor.Responses("test-provider", OpenAiModelId("other"), source.cwd, previousResponseId = "resp-old"),
            target,
        ))
    }

    @Test
    fun switchCodecAcceptsOpaqueAndLongHistoryWithoutCompaction() = runTest {
        val source = acpSettings()
        val target = SwitchLlmRequest(source.cwd.copy(path = "/new-target"), AgentProviderConfig.Acp("acp"))
        val user = user("Keep the requirements")
        val opaque = StableContextCompaction(encryptedContent = "source-only", retainedItems = listOf(user))
        val observedTool = StableAcpToolCall("remote", "Check status", status = "completed")
        val window = listOf(opaque, observedTool)
        val targetSettings = KodexAgentSettings(cwd = target.cwd, runner = AgentRunnerSettings.fresh(target.providerConfig))
        for (history in listOf(listOf(user, assistant("Plain reply")), window, listOf(user("x".repeat(20_000))))) {
            assertEquals(false, (AcpSwitchCodec.validateReplay(SwitchReplayInput(history), target, targetSettings, nativeCheckpointProviderId = "source") as SwitchReplaySelection).continuationReused)
        }
    }
}

private fun acpSettings() = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp")),
)
private fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private fun assistant(text: String) = StableAssistantMessage(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)
