package io.github.stream29.kodex.agentstate.contextwindow

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.DefaultEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import io.github.stream29.kodex.openai.resolvedAutoCompactionTokenLimit
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private fun CoroutineScope.testCatalog(): OpenAiModelCatalogStore =
    ownedOpenAiModelCatalog(
        client = mockOpenAiClient {
            listModels { OpenAiResult.Success(ModelsResponse()) }
        },
    )

private fun testState(storage: MutableKodexAgentStorage) =
    KodexAgentState(storage, { id, answer -> storage.answerAskUser(id, answer) })

private suspend fun MutableKodexAgentStorage.append(commit: AgentCommit): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(commit))
}

val contextWindowTokenBudgetTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("uses one storage snapshot to calculate remaining budget") {
            val storage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    cwd = AgentCwd("test-env", "."),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
                    autoCompactionTokenLimit = 800L,
                ),
            )
            storage.append(LlmRequestMeta.Response(760L, elapsedNanoseconds = 1_000_000L, outputTokens = 0))

            assertEquals(40L, testState(storage).tokensUntilCompaction(testCatalog()))
        }

        test("treats a synthetic zero as the complete configured budget") {
            val storage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    cwd = AgentCwd("test-env", "."),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
                    autoCompactionTokenLimit = 800L,
                ),
            )
            storage.append(LlmRequestMeta.Compaction(0L))

            assertEquals(800L, testState(storage).tokensUntilCompaction(testCatalog()))
        }

        test("initial zero usage leaves the full model budget before the first response") {
            val model = OpenAiModelId("test-model")
            val storage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    cwd = AgentCwd("test-env", "."),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = model)),
                ),
            )

            val catalog = testCatalog()
            val status = assertNotNull(testState(storage).contextWindowTokenStatus(catalog))
            assertEquals(0L, status.activeContextTokens)
            val limit = assertNotNull(catalog.resolve(model).resolvedAutoCompactionTokenLimit(null))
            assertEquals(limit, status.tokensUntilCompaction)
        }

        test("Acp runner always disables host auto-compaction budget") {
            val storage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    cwd = AgentCwd("test-env", "."),
                    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("codex-acp")),
                    autoCompactionTokenLimit = null,
                ),
            )
            storage.append(LlmRequestMeta.Usage(totalTokens = 600L, contextWindowTokens = 2_000L))
            val state = testState(storage)
            val catalog = testCatalog()

            val status = assertNotNull(state.contextWindowTokenStatus(catalog))
            assertEquals(600L, status.activeContextTokens)
            assertEquals(2_000L * DefaultEffectiveContextWindowPercent / 100L, status.effectiveContextWindow)
            assertNull(status.autoCompactionTokenLimit)
            assertNull(status.tokensUntilCompaction)
            assertNull(state.tokensUntilCompaction(catalog))

            val explicitLimitStorage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    cwd = AgentCwd("test-env", "."),
                    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("codex-acp")),
                    autoCompactionTokenLimit = 1_000L,
                ),
            )
            explicitLimitStorage.append(LlmRequestMeta.Usage(totalTokens = 600L, contextWindowTokens = 2_000L))
            val explicitStatus = assertNotNull(testState(explicitLimitStorage).contextWindowTokenStatus(catalog))
            assertNull(explicitStatus.autoCompactionTokenLimit)
            assertNull(explicitStatus.tokensUntilCompaction)
            assertNull(testState(explicitLimitStorage).tokensUntilCompaction(catalog))
        }

        test("Usage rejects non-positive contextWindowTokens and null window yields null effectiveContextWindow") {
            assertFailsWith<IllegalArgumentException> {
                LlmRequestMeta.Usage(totalTokens = 100L, contextWindowTokens = 0L)
            }
            assertFailsWith<IllegalArgumentException> {
                LlmRequestMeta.Usage(totalTokens = 100L, contextWindowTokens = -1L)
            }

            val storage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    cwd = AgentCwd("test-env", "."),
                    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("codex-acp")),
                ),
            )
            // Simulates ACP usage_update where size=0 was normalized to contextWindowTokens=null.
            storage.append(LlmRequestMeta.Usage(totalTokens = 250L, contextWindowTokens = null))
            val status = assertNotNull(testState(storage).contextWindowTokenStatus(testCatalog()))
            assertEquals(250L, status.activeContextTokens)
            assertNull(status.effectiveContextWindow)
            assertNull(status.autoCompactionTokenLimit)
            assertNull(status.tokensUntilCompaction)
        }

        test("tokensUntilCompaction matches compactionThreshold across pct < 90, session > model.auto, and auto > 0.9W") {
            val model = ModelInfo(
                slug = OpenAiModelId("budget-edge"),
                displayName = "Budget Edge",
                contextWindow = 200_000L,
                effectiveContextWindowPercent = 80L,
                autoCompactionTokenLimit = 100_000L,
            )
            val resolver: (String, OpenAiModelId) -> ModelInfo = { _, _ -> model }
            val catalog = testCatalog()

            // Default: model.auto = 100k < effective 160k -> threshold = 100k
            val defaultStorage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    cwd = AgentCwd("test-env", "."),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("p1", model.slug)),
                    autoCompactionTokenLimit = null,
                ),
            )
            defaultStorage.append(LlmRequestMeta.Usage(totalTokens = 90_000L))
            assertEquals(10_000L, testState(defaultStorage).tokensUntilCompaction(catalog, resolver))
            assertEquals(100_000L, model.compactionThreshold(null))

            // Session limit raised to 190k (> model.auto 100k and > 0.9W 180k) -> capped by effective 160k
            val raisedStorage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    cwd = AgentCwd("test-env", "."),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("p1", model.slug)),
                    autoCompactionTokenLimit = 190_000L,
                ),
            )
            raisedStorage.append(LlmRequestMeta.Usage(totalTokens = 90_000L))
            assertEquals(70_000L, testState(raisedStorage).tokensUntilCompaction(catalog, resolver))
            assertEquals(160_000L, model.compactionThreshold(190_000L))
        }
    }
}
