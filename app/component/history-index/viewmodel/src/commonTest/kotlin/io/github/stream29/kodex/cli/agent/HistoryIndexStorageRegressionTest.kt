@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.app.agent.contract.HistoryIndexDependencies
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryKind
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val historyIndexProjectionTest by testSuite {
    test("message commits advance the head but are not index entries or checkout targets") {
        val storage = HistoryTestStorage(testIndexSettings("commit-notes"))
        val prompt = storage.commit(StableUserMessage(listOf(ContentItem.InputText("prompt"))))
        val main = storage.currentMainTrackFrontier()
        val note = storage.appendMessageCommit("progress\nnote", expectedRevertClock = RevertClock(0))
        assertEquals(prompt + 1, note.index)
        assertEquals(0, note.ordinal)
        assertEquals(note.index, storage.currentHead().headIndex)
        assertEquals(main, storage.currentMainTrackFrontier())
        assertFailsWith<RevertClockMismatchException> {
            storage.appendMessageCommit("stale", expectedRevertClock = RevertClock(1))
        }
        val terminal = storage.commit(StableTerminalExitedEvent(
            sessionId = 18, name = "Detached work", command = "./fixture",
            status = StableTerminalExitedEvent.Status.Disconnected,
        ))
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val model = storageIndex(storage, scope, requestScroll = { error("Unexpected checkout") })
        try {
            val window = model.awaitIndexes(listOf(prompt))
            assertNull(window.entryAtOrNull(note.index))
            assertNull(window.entryAtOrNull(terminal))
            assertFalse(model.checkOut(window.generation, note.index))
        } finally {
            model.close()
            scope.cancelAndJoin()
        }
    }

    test("index pages retain every ordinal and Go to forwards the selected storage row") {
        val storage = HistoryTestStorage(testIndexSettings("grouped"))
        repeat(70) { storage.commit(StableUserMessage(listOf(ContentItem.InputText("row $it")))) }
        val group = storage.commit(List(70) { StableUserMessage(listOf(ContentItem.InputText("part $it"))) })
        val requests = mutableListOf<Pair<Int, Int>>()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val model = createHistoryIndexViewModel(object : HistoryIndexDependencies {
            override val projection = storage.projection
            override fun requestScrollToStorageIndex(index: Int) = error("Expected an exact row request")
            override fun requestScrollToStorageRow(index: Int, ordinal: Int) { requests += index to ordinal }
        }, scope)
        try {
            val first = withContext(Dispatchers.Default) {
                withTimeout(5_000) { model.window.first { it.indexes.size == HistoryIndexPageSize } }
            }
            assertEquals((0..69).toList(), first.entriesAt(group).map { it.ordinal })
            assertTrue(model.checkOut(first.generation, group, 69))
            assertFalse(model.checkOut(first.generation, group, 70))
            assertEquals(listOf(group to 69), requests)
            model.onRowVisible(first.generation, first.indexes.first())
            val full = withContext(Dispatchers.Default) { withTimeout(5_000) { model.window.first { it.indexes.size == 71 } } }
            assertEquals(70, full.entriesAt(group).size)
            storage.revert(group + 1)
            val replacement = withContext(Dispatchers.Default) { withTimeout(5_000) { model.window.first { it.generation == 1L && it.indexes.isNotEmpty() } } }
            assertFalse(model.checkOut(first.generation, group, 69))
            assertEquals(70, replacement.entriesAt(group).size)
        } finally {
            model.close()
            scope.cancelAndJoin()
        }
    }

    test("tracks sparse index entries incrementally and invalidates on revert") {
        coroutineScope {
            val storage = HistoryTestStorage(
                testIndexSettings("test"),
            )
            val childScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val viewModel = storageIndex(storage, childScope)
            try {
                assertEquals(emptyList(), viewModel.awaitIndexes(emptyList()).indexes)

                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), kotlin.time.Instant.DISTANT_PAST)
                storage.commit(
                    StableUserMessage(
                        content = listOf(ContentItem.InputText("question\nwith   spaces")),
                    ),
                )
                storage.commit(StableTerminalExitedEvent(37, name = "Run pagination fixture", command = "./fixture", exitCode = 0))
                val firstWindow = viewModel.awaitIndexes(listOf(2))
                assertNull(firstWindow.entryAtOrNull(3))
                assertEquals(
                    "question with spaces",
                    assertNotNull(firstWindow.entryAtOrNull(2)).summary,
                )
                assertEquals("question\nwith   spaces", firstWindow.entryAtOrNull(2)?.editableUserText)

                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), kotlin.time.Instant.DISTANT_PAST)
                storage.commit(
                    StableAssistantMessage(
                        content = listOf(ContentItem.OutputText("answer")),
                        phase = MessagePhase.FinalAnswer,
                    ),
                )
                val appended = viewModel.awaitIndexes(listOf(2, 5))
                assertEquals(
                    HistoryIndexEntryKind.UserMessage,
                    assertNotNull(appended.entryAtOrNull(2)).kind,
                )
                assertEquals(
                    HistoryIndexEntryKind.AssistantFinal,
                    assertNotNull(appended.entryAtOrNull(5)).kind,
                )
                assertNull(appended.entryAtOrNull(5)?.editableUserText)

                storage.revert(4)
                val reverted = viewModel.awaitGenerationAtLeast(1)
                assertEquals(1L, reverted.generation)
                assertEquals(listOf(2), reverted.indexes)

                storage.revert(2)
                storage.commit(
                    StableUserMessage(
                        content = listOf(ContentItem.InputText("rewritten")),
                    ),
                )
                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), kotlin.time.Instant.DISTANT_PAST)
                val refreshed = viewModel.awaitGenerationAtLeast(2)
                assertEquals(
                    "rewritten",
                    assertNotNull(refreshed.entryAtOrNull(2)).summary,
                )
            } finally {
                childScope.cancelAndJoin()
            }
        }
    }
}

private suspend fun HistoryIndexViewModel.awaitIndexes(
    expected: List<Int>,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    withTimeout(5.seconds) {
        window.first { state -> state.indexes == expected }
    }
}

private suspend fun HistoryIndexViewModel.awaitGenerationAtLeast(
    expected: Long,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    withTimeout(5.seconds) {
        window.first { state -> state.generation >= expected && state.indexes.isNotEmpty() }
    }
}

private fun storageIndex(
    storage: HistoryTestStorage,
    scope: CoroutineScope,
    requestScroll: (Int) -> Unit = {},
): HistoryIndexViewModel = createHistoryIndexViewModel(object : HistoryIndexDependencies {
    override val projection = storage.projection
    override fun requestScrollToStorageIndex(index: Int) = requestScroll(index)
}, scope)

private fun testIndexSettings(model: String): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd("env-test", "."),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId(model))),
)
