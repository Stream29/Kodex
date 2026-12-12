package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val historyPagingReadinessTest by testSuite {
    test("an isolated read fails and heals without any head or core epoch change") {
        coroutineScope {
            val storage = HistoryTestStorage()
            repeat(300) { storage.commit(StableUserMessage(listOf(ContentItem.InputText("row $it")))) }
            val outage = IllegalStateException("HTTP 503 reading history")
            val failOnce = MutableStateFlow(true)
            val readStorage = object : KodexAgentStorage by storage {
                override suspend fun getLastCommitsIn(
                    range: IntRange, types: Set<AgentCommitType>, limit: Int, expectedRevertClock: RevertClock?,
                ): List<IndexedAgentCommit> {
                    if (AgentCommitType.UserMessage in types && failOnce.compareAndSet(true, false)) throw outage
                    return storage.getLastCommitsIn(range, types, limit, expectedRevertClock)
                }
            }
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val model = createAgentHistoryViewModel(
                AgentHistorySource(
                    readStorage, storage.latestIndexFlow, head = storage.head,
                    coreReady = MutableStateFlow(true), recoverySignal = MutableStateFlow(0L),
                    isRetryableFailure = { it.message == outage.message },
                ),
                scope,
                MutableStateFlow(false),
            )
            try {
                withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) {
                        model.loadState.first { it is AgentHistoryLoadState.Failed && it.cause?.message == outage.message }
                        model.loadState.first { it == AgentHistoryLoadState.Ready }
                        val initial = model.historyItems.value
                        assertTrue(initial.hasOlder)
                        model.reportViewport(initial, listOf(initial.peek(initial.size - 1)))
                        model.historyItems.first { it.size > initial.size }
                    }
                }
            } finally {
                model.close()
                scope.cancelAndJoin()
            }
        }
    }

    for (newer in listOf(false, true)) {
        val direction = if (newer) "newer" else "older"
        test("accepts immediate $direction demand after publishing Ready") {
            coroutineScope {
                val itemCount = 400
                val runtime = HistoryTestBinding()
                runtime.modify { storage ->
                    storage.initialize(
                        KodexAgentSettings(
                            cwd = AgentCwd("env-test", "."),
                            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))),
                        ),
                    )
                    repeat(itemCount) { position ->
                        storage.commit(
                            StableUserMessage(
                                listOf(ContentItem.InputText("$position")),
                            ),
                        )
                    }
                }
                val model = createAgentHistoryViewModel(runtime, supervisorChildScope())
                try {
                    var requests = 0
                    withContext(Dispatchers.Default) {
                        withTimeout(5.seconds) {
                            model.loadState.first { it == AgentHistoryLoadState.Ready }
                            if (newer) {
                                model.requestScrollToStorageIndex(1)
                                model.historyItems.first { window ->
                                    window.size > 0 && window.hasNewer &&
                                        (window.peek(0) as MessageHistoryItemViewModel).index == 1
                                }
                                model.loadState.first { it == AgentHistoryLoadState.Ready }
                            }
                            // React inside the Ready publication, before the producer can continue.
                            withContext(Dispatchers.Unconfined) {
                                model.loadState.first { state ->
                                    check(state !is AgentHistoryLoadState.Failed) { "$state" }
                                    if (state != AgentHistoryLoadState.Ready) return@first false
                                    val window = model.historyItems.value
                                    val hasMore = if (newer) window.hasNewer else window.hasOlder
                                    if (hasMore) {
                                        requests++
                                        val visible = if (newer) {
                                            listOf(window.peek(0))
                                        } else {
                                            listOf(window.peek(0), window.peek(window.size - 1))
                                        }
                                        model.reportViewport(window, visible)
                                    }
                                    !hasMore
                                }
                            }
                        }
                    }
                    assertTrue(requests >= 2, "The test must request consecutive pages.")
                    val window = model.historyItems.value
                    assertEquals(itemCount, (window.peek(0) as MessageHistoryItemViewModel).index)
                    if (newer) {
                        assertFalse(window.hasNewer)
                    } else {
                        assertFalse(window.hasOlder)
                        assertEquals(
                            (itemCount downTo 1).toList(),
                            List(window.size) { (window.peek(it) as MessageHistoryItemViewModel).index },
                        )
                    }
                } finally {
                    model.close()
                }
            }
        }
    }
}
