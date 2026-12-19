@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ManualCompactionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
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
    test("progress is a checkout target without advancing the main track, unlike work events") {
        val storage = HistoryTestStorage(testIndexSettings("commit-notes"))
        val prompt = storage.commit(StableUserMessage(listOf(ContentItem.InputText("prompt"))))
        val main = storage.currentMainTrackFrontier()
        val note = storage.appendMessageCommit("progress\nnote", expectedRevertClock = RevertClock(0))
        assertEquals(prompt + 1, note.commitIndex)
        assertEquals(0, note.partIndex)
        assertEquals(note.commitIndex, storage.currentHead().headIndex)
        assertEquals(main, storage.currentMainTrackFrontier())
        assertFailsWith<RevertClockMismatchException> {
            storage.appendMessageCommit("stale", expectedRevertClock = RevertClock(1))
        }
        val terminal = storage.commit(StableTerminalExitedEvent(
            sessionId = 18, name = "Detached work", command = "./fixture",
            status = StableTerminalExitedEvent.Status.Disconnected,
        ))
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        storage.commit(Work.Event.DynamicEventObserved("build", "Build finished"))
        storage.commit(Work.Event.AwaitTimedOut(eventIds = listOf("timer")))
        val model = storageIndex(storage, scope, requestScroll = { assertEquals(note.commitIndex, it) })
        try {
            val window = model.awaitIndexes(listOf(prompt, note.commitIndex))
            assertEquals(HistoryIndexEntryKind.ProgressNote, window.entryAtOrNull(note.commitIndex)?.kind)
            assertNull(window.entryAtOrNull(terminal))
            assertTrue(model.checkOut(window.generation, note.commitIndex))
        } finally {
            model.close()
            scope.cancelAndJoin()
        }
    }

    test("all six NoSteer parts remain independent and read-only in the index") {
        val storage = HistoryTestStorage()
        val todo = listOf(PlanItemArg("Review", StepStatus.Completed))
        val group = storage.commit(listOf(
            IndexEvent.NoSteer.SubagentCreated(AgentId(2), "Child"),
            IndexEvent.NoSteer.ProgressNote("Progress", todo),
            IndexEvent.NoSteer.PlanUpdate(UpdatePlanArgs("Plan", todo)),
            IndexEvent.NoSteer.FailureNotice("Failed"),
            IndexEvent.NoSteer.CompactionRejected("Rejected", ManualCompactionResult("compact", ManualCompactionResult.Status.Rejected)),
            IndexEvent.NoSteer.LegacyDeveloperMessage(listOf(ContentItem.InputText("Instruction"))),
        ))
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val model = storageIndex(storage, scope)
        try {
            val entries = model.awaitIndexes(listOf(group)).entriesAt(group)
            assertEquals((0..5).toList(), entries.map { it.partIndex })
            assertEquals(listOf(
                HistoryIndexEntryKind.AgentMessage, HistoryIndexEntryKind.ProgressNote, HistoryIndexEntryKind.PlanUpdate,
                HistoryIndexEntryKind.FailureNotice, HistoryIndexEntryKind.CompactionRejected, HistoryIndexEntryKind.DeveloperMessage,
            ), entries.map { it.kind })
            assertEquals(AgentId(2), entries.first().createdChildAgentId)
            assertTrue("Review" in entries[1].detail.content)
            assertEquals(todo, entries[2].detail.plan?.arguments?.plan)
            assertTrue(entries.all { it.editableUserText == null })
        } finally {
            model.close()
            scope.cancelAndJoin()
        }
    }

    test("index pages retain every partIndex and Go to forwards the selected storage row") {
        val storage = HistoryTestStorage(testIndexSettings("grouped"))
        repeat(70) { storage.commit(StableUserMessage(listOf(ContentItem.InputText("row $it")))) }
        val group = storage.commit(List(70) { StableUserMessage(listOf(ContentItem.InputText("part $it"))) })
        val requests = mutableListOf<Pair<Long, Int>>()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val model = createHistoryIndexViewModel(object : HistoryIndexDependencies {
            override val projection = storage.projection
            override fun requestScrollToStorageIndex(index: Long) = error("Expected an exact row request")
            override fun requestScrollToStorageRow(index: Long, partIndex: Int) { requests += index to partIndex }
        }, scope)
        try {
            val first = withContext(Dispatchers.Default) {
                withTimeout(5_000) { model.window.first { it.indexes.size == HistoryIndexPageSize } }
            }
            assertEquals((0..69).toList(), first.entriesAt(group).map { it.partIndex })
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
                val firstWindow = viewModel.awaitIndexes(listOf(3L))
                assertNull(firstWindow.entryAtOrNull(4L))
                assertEquals(
                    "question with spaces",
                    assertNotNull(firstWindow.entryAtOrNull(3L)).summary,
                )
                assertEquals("question\nwith   spaces", firstWindow.entryAtOrNull(3L)?.editableUserText)

                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), kotlin.time.Instant.DISTANT_PAST)
                storage.commit(
                    AssistantMessage.Final(
                        content = listOf(ContentItem.OutputText("answer")),
                        phase = MessagePhase.FinalAnswer,
                    ),
                )
                val appended = viewModel.awaitIndexes(listOf(3L, 6L))
                assertEquals(
                    HistoryIndexEntryKind.UserMessage,
                    assertNotNull(appended.entryAtOrNull(3L)).kind,
                )
                assertEquals(
                    HistoryIndexEntryKind.AssistantFinal,
                    assertNotNull(appended.entryAtOrNull(6L)).kind,
                )
                assertNull(appended.entryAtOrNull(6L)?.editableUserText)

                storage.revert(5L)
                val reverted = viewModel.awaitGenerationAtLeast(1)
                assertEquals(1L, reverted.generation)
                assertEquals(listOf(3L), reverted.indexes)

                storage.revert(3L)
                storage.commit(
                    StableUserMessage(
                        content = listOf(ContentItem.InputText("rewritten")),
                    ),
                )
                storage.commit(LlmRequestMeta.Response(0L, elapsedNanoseconds = 1_000_000L, outputTokens = 0), kotlin.time.Instant.DISTANT_PAST)
                val refreshed = viewModel.awaitGenerationAtLeast(2)
                assertEquals(
                    "rewritten",
                    assertNotNull(refreshed.entryAtOrNull(3L)).summary,
                )
            } finally {
                childScope.cancelAndJoin()
            }
        }
    }
}

private suspend fun HistoryIndexViewModel.awaitIndexes(
    expected: List<Long>,
) = withContext(Dispatchers.Default) {
    withTimeout(5.seconds) {
        window.first { state -> state.indexes == expected }
    }
}

private suspend fun HistoryIndexViewModel.awaitGenerationAtLeast(
    expected: Long,
) = withContext(Dispatchers.Default) {
    withTimeout(5.seconds) {
        window.first { state -> state.generation >= expected && state.indexes.isNotEmpty() }
    }
}

private fun storageIndex(
    storage: HistoryTestStorage,
    scope: CoroutineScope,
    requestScroll: (Long) -> Unit = {},
): HistoryIndexViewModel = createHistoryIndexViewModel(object : HistoryIndexDependencies {
    override val projection = storage.projection
    override fun requestScrollToStorageIndex(index: Long) = requestScroll(index)
}, scope)

private fun testIndexSettings(model: String): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd("env-test", "."),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId(model))),
)
