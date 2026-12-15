package io.github.stream29.kodex.agentstate.contextwindow

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private suspend fun withTestCatalog(block: suspend (OpenAiModelCatalogStore) -> Unit) = coroutineScope {
    mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
        val scope = supervisorChildScope()
        try {
            block(scope.ownedProviderModelCatalog(client = client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))))
        } finally {
            withContext(NonCancellable) { scope.cancelAndJoin() }
        }
    }
}

private fun testState(storage: MutableKodexAgentStorage) =
    KodexAgentState(storage, { id, answer -> storage.answerAskUser(id, answer) })

private fun responsesStorage(model: OpenAiModelId = OpenAiModelId("test-model"), limit: Long? = null) =
    InMemoryKodexAgentStorage(KodexAgentSettings(
        cwd = AgentCwd("test-env", "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", model)),
        autoCompactionTokenLimit = limit,
    ))

private fun acpStorage(limit: Long? = null) =
    InMemoryKodexAgentStorage(KodexAgentSettings(
        cwd = AgentCwd("test-env", "."),
        runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("codex-acp")),
        autoCompactionTokenLimit = limit,
    ))

private suspend fun MutableKodexAgentStorage.append(commit: AgentCommit): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(commit))
}

val contextWindowTokenBudgetTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("Responses budget table: response snapshot, synthetic zero reset, and initial full model budget") {
        withTestCatalog { catalog ->
            val withResponse = responsesStorage(limit = 800L)
            withResponse.append(LlmRequestMeta.Response(760L, elapsedNanoseconds = 1_000_000L, outputTokens = 0))
            assertEquals(40L, testState(withResponse).tokensUntilCompaction(catalog))

            val compacted = responsesStorage(limit = 800L)
            compacted.append(LlmRequestMeta.Compaction(0L))
            assertEquals(800L, testState(compacted).tokensUntilCompaction(catalog))

            val model = OpenAiModelId("test-model")
            val fresh = responsesStorage(model = model)
            val status = assertNotNull(testState(fresh).contextWindowTokenStatus(catalog))
            assertEquals(0L, status.activeContextTokens)
            assertEquals(assertNotNull(catalog.resolve(model).resolvedAutoCompactionTokenLimit(null)), status.tokensUntilCompaction)
        }
    }

    test("ACP runner disables host auto-compaction regardless of limit and Usage validates contextWindowTokens") {
        assertFailsWith<IllegalArgumentException> { LlmRequestMeta.Usage(totalTokens = 100L, contextWindowTokens = 0L) }
        assertFailsWith<IllegalArgumentException> { LlmRequestMeta.Usage(totalTokens = 100L, contextWindowTokens = -1L) }

        withTestCatalog { catalog ->
            for (limit in listOf(null, 1_000L)) {
                val storage = acpStorage(limit = limit)
                storage.append(LlmRequestMeta.Usage(totalTokens = 600L, contextWindowTokens = 2_000L))
                val state = testState(storage)
                val status = assertNotNull(state.contextWindowTokenStatus(catalog))
                assertEquals(600L, status.activeContextTokens)
                assertEquals(2_000L * DefaultEffectiveContextWindowPercent / 100L, status.effectiveContextWindow)
                assertNull(status.autoCompactionTokenLimit)
                assertNull(status.tokensUntilCompaction)
                assertNull(state.tokensUntilCompaction(catalog))
            }

            // ACP usage_update where size=0 was normalized to contextWindowTokens=null.
            val nullWindow = acpStorage()
            nullWindow.append(LlmRequestMeta.Usage(totalTokens = 250L, contextWindowTokens = null))
            val status = assertNotNull(testState(nullWindow).contextWindowTokenStatus(catalog))
            assertEquals(250L, status.activeContextTokens)
            assertNull(status.effectiveContextWindow)
            assertNull(status.autoCompactionTokenLimit)
            assertNull(status.tokensUntilCompaction)
        }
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
        withTestCatalog { catalog ->
            for ((sessionLimit, expectedThreshold, expectedRemaining) in listOf(
                Triple(null, 100_000L, 10_000L),      // model.auto = 100k < effective 160k
                Triple(190_000L, 160_000L, 70_000L),  // session 190k > 0.9W 180k -> capped by effective 160k
            )) {
                val storage = responsesStorage(model = model.slug, limit = sessionLimit)
                storage.append(LlmRequestMeta.Usage(totalTokens = 90_000L))
                assertEquals(expectedRemaining, testState(storage).tokensUntilCompaction(catalog, resolver))
                assertEquals(expectedThreshold, model.compactionThreshold(sessionLimit))
            }
        }
    }
}
