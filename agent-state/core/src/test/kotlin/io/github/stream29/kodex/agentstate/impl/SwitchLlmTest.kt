package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.ProviderContinuation
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.KodexAgentState as KodexAgentStateContract
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class TestSwitchCodec(
    var reuse: Boolean = false,
    var direct: Boolean = true,
    var repair: StableSummaryCompaction? = null,
    var summary: StableSummaryCompaction? = null,
) : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ProviderContinuation,
        target: SwitchLlmRequest,
    ): Boolean = reuse
    override suspend fun canReplayDirectly(window: List<AgentCommit>, target: SwitchLlmRequest): Boolean = direct
    override suspend fun repairForReplay(window: List<AgentCommit>, target: SwitchLlmRequest): StableSummaryCompaction? =
        repair
    override suspend fun summarize(window: List<AgentCommit>, target: SwitchLlmRequest): StableSummaryCompaction? = summary
}

val switchLlmTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        suspend fun CoroutineScope.state(settings: KodexAgentSettings = testResponsesSettings()): Pair<KodexAgentStateContract, InMemoryKodexAgentStorage> {
            val storage = InMemoryKodexAgentStorage(settings)
            return KodexAgentState(mockOpenAiClient(), storage) to storage
        }
        fun request(settings: KodexAgentSettings, config: AgentProviderConfig) =
            SwitchLlmRequest(settings.cwd, config)
        val acp = AgentProviderConfig.Acp("remote-acp")
        val responses = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("target"))

        test("Tier 1 retains compatible continuation in one settings commit") {
            val initial = testResponsesSettings(runner = AgentRunnerSettings.Responses(
                AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("source")),
                previousResponseId = "resp-1",
            ))
            val (state, storage) = state(initial)
            val result = state.switchLlm(request(initial, responses), TestSwitchCodec(reuse = true))
            assertIs<SwitchLlmResult.Applied>(result)
            assertTrue(result.continuationReused)
            assertEquals(1, result.commitIndex)
        }

        test("Tier 2 replays ACP history into Responses without source availability or checkpoint") {
            val initial = testResponsesSettings().copy(runner = AgentRunnerSettings.Acp(acp, externalSessionId = "offline-session"))
            val (state, storage) = state(initial)
            storage.commit(listOf(StableUserMessage(listOf(ContentItem.InputText("history")))))
            val result = state.switchLlm(request(initial, responses), TestSwitchCodec(direct = true))
            assertIs<SwitchLlmResult.Applied>(result)
            assertEquals(false, result.compacted)
            assertEquals(2, result.commitIndex)
            assertNull((storage.getSettingsAt(result.commitIndex).runner as AgentRunnerSettings.Responses).previousResponseId)
        }

        test("Tier 3 commits target-compatible repaired checkpoint and settings at one index") {
            val initial = testResponsesSettings()
            val (state, storage) = state(initial)
            storage.commit(listOf(StableUserMessage(listOf(ContentItem.InputText("history")))))
            val result = state.switchLlm(
                request(initial, acp),
                TestSwitchCodec(direct = false, repair = StableSummaryCompaction("")),
            )
            assertIs<SwitchLlmResult.Applied>(result)
            assertTrue(result.compacted)
            assertEquals(2, result.commitIndex)
            assertTrue(storage.activeMessageWindowAt(result.commitIndex).any { it is StableSummaryCompaction })
        }

        test("Tier 4 summarizes target-side and failed migration leaves timeline untouched") {
            val initial = testResponsesSettings()
            val (state, storage) = state(initial)
            storage.commit(listOf(StableUserMessage(listOf(ContentItem.InputText("history")))))
            val before = storage.latestIndex()
            val failed = state.switchLlm(request(initial, acp), TestSwitchCodec(direct = false))
            assertEquals(SwitchLlmResult.Rejected(SwitchLlmRejection.MigrationFailed), failed)
            assertEquals(before, storage.latestIndex())
            val successful = state.switchLlm(
                request(initial, responses),
                TestSwitchCodec(direct = false, summary = StableSummaryCompaction("target summary")),
            )
            assertIs<SwitchLlmResult.Applied>(successful)
            assertTrue(successful.compacted)
            assertEquals(before + 1, successful.commitIndex)
        }
    }
}
