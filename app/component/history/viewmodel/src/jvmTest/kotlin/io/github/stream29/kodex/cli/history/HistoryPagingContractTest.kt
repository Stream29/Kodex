@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.contract.HistoryPaging

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val historyPagingContractTest by testSuite {
    test("bidirectional prefetch traverses sparse indexes with bounded memory and exact anchors") {
        withPagingModel { model ->
            model.setFollowsLatest(model.historyItems.value, false)
            var page = model.historyItems.value
            var peak = page.size
            while (page.hasOlder) {
                val anchor = page.peek(page.size - HistoryPaging.PrefetchDistance / 2)
                model.reportViewport(page, listOf(anchor))
                val next = model.awaitPageAfter(page)
                assertTrue((0 until next.size).any { next.peek(it) === anchor })
                assertContiguousSparseIndexes(next)
                peak = maxOf(peak, next.size)
                page = next
            }
            assertEquals(4L, (page.peek(page.size - 1) as MessageHistoryItemViewModel).index)
            assertTrue(page.hasNewer)
            while (page.hasNewer) {
                val anchor = page.peek(HistoryPaging.PrefetchDistance / 2)
                model.reportViewport(page, listOf(anchor))
                val next = model.awaitPageAfter(page)
                assertTrue((0 until next.size).any { next.peek(it) === anchor })
                assertContiguousSparseIndexes(next)
                peak = maxOf(peak, next.size)
                page = next
            }
            assertEquals(3_001L, (page.peek(0) as MessageHistoryItemViewModel).index)
            assertTrue(peak <= HistoryPaging.MaxSize, "Peak retained $peak top-level items.")
            assertFalse(model.followsLatest.value, "Paging alone cannot restore follow intent.")
        }
    }
}

private suspend fun withPagingModel(block: suspend (AgentHistoryViewModel) -> Unit) = coroutineScope {
    val runtime = HistoryTestBinding()
    runtime.modify { storage ->
        storage.initialize(
            KodexAgentSettings(
                cwd = AgentCwd("env-test", "."),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
            ),
        )
        for (index in 1..1_000) {
            storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), Instant.DISTANT_PAST)
            storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), Instant.DISTANT_PAST)
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("$index"))))
        }
    }
    val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
    try {
        withContext(Dispatchers.Default) {
            withTimeout(20.seconds) {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                block(model)
            }
        }
    } finally {
        model.close()
    }
}

private suspend fun AgentHistoryViewModel.awaitPageAfter(previous: HistoryItemWindow): HistoryItemWindow {
    historyItems.first { it !== previous }
    val state = loadState.first { it == AgentHistoryLoadState.Ready || it is AgentHistoryLoadState.Failed }
    check(state == AgentHistoryLoadState.Ready) { "$state" }
    return historyItems.value
}

private fun assertContiguousSparseIndexes(window: HistoryItemWindow) {
    val indexes = List(window.size) { (window.peek(it) as MessageHistoryItemViewModel).index }
    assertTrue(indexes.zipWithNext().all { (newer, older) -> newer - older == 3L })
}
