@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ManualCompactionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.app.agent.contract.HistoryIndexDependencies
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.cli.history.AgentHistorySource
import io.github.stream29.kodex.cli.history.createAgentHistoryViewModel
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import io.github.stream29.kodex.app.agent.contract.HistoryIndexEntryKind
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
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

    test("ask history index titles omit U+00B7 separators") {
        val storage = HistoryTestStorage(testIndexSettings("ask-titles"))
        val args = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Confirm", "Proceed?")))
        val response = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("yes"))))
        val subagentAskIndex = storage.commit(
            StableSubagentAskEvent(childAgentId = AgentId(9), askId = AskId(4), expectedEpoch = RevertClock(0)),
        )
        val answeredAskIndex = storage.commit(
            StableAskUserEvent(askId = AskId(5), arguments = args, response = response),
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val model = storageIndex(storage, scope)
        try {
            val window = model.awaitIndexes(listOf(subagentAskIndex, answeredAskIndex))
            val subagentTitle = assertNotNull(window.entryAtOrNull(subagentAskIndex)?.detail?.titleOverride)
            val answeredTitle = assertNotNull(window.entryAtOrNull(answeredAskIndex)?.detail?.titleOverride)
            assertEquals("Ask 9:4 (from subagent)", subagentTitle)
            assertEquals("Ask 1:5 (answered)", answeredTitle)
            assertFalse('\u00b7' in subagentTitle)
            assertFalse('\u00b7' in answeredTitle)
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

    test("checking out sealed and collapsed open progress notes expands only the outer work group and scrolls to the heading") {
        val storage = HistoryTestStorage(testIndexSettings("progress-jump"))
        val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
        val u1 = storage.commit(StableUserMessage(listOf(ContentItem.InputText("turn 1"))))
        storage.commit(work)
        val sealedNote = storage.appendMessageCommit("sealed progress heading")
        val sealedWork = storage.commit(work)
        val a1 = storage.commit(AssistantMessage.Final(listOf(ContentItem.OutputText("done 1"))))
        val u2 = storage.commit(StableUserMessage(listOf(ContentItem.InputText("turn 2"))))
        val openNote1 = storage.appendMessageCommit("open folded heading")
        val openWork1 = storage.commit(work)
        val openNote2 = storage.appendMessageCommit("open latest heading")

        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val historyScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val historyModel = createAgentHistoryViewModel(
            AgentHistorySource(storage.projection),
            historyScope,
            MutableStateFlow(false),
        )
        val indexModel = createHistoryIndexViewModel(
            object : HistoryIndexDependencies {
                override val projection = storage.projection
                override fun requestScrollToStorageIndex(index: Long) = historyModel.requestScrollToStorageIndex(index)
                override fun requestScrollToStorageRow(index: Long, partIndex: Int) =
                    historyModel.requestScrollToRow(HistoryRowKey(index, partIndex))
            },
            scope,
        )
        try {
            withContext(Dispatchers.Default) {
                withTimeout(5.seconds) {
                    historyModel.loadState.first { it == AgentHistoryLoadState.Ready }
                    val indexWindow = indexModel.awaitIndexes(listOf(u1, sealedNote.commitIndex, a1, u2, openNote1.commitIndex, openNote2.commitIndex))
                    assertEquals(HistoryIndexEntryKind.ProgressNote, indexWindow.entryAtOrNull(sealedNote.commitIndex)?.kind)
                    assertEquals(HistoryIndexEntryKind.ProgressNote, indexWindow.entryAtOrNull(openNote1.commitIndex)?.kind)

                    // 1. Check out sealed ProgressNote: expands outer WorkGroup once without expanding inner work.
                    assertTrue(indexModel.checkOut(indexWindow.generation, sealedNote.commitIndex, sealedNote.partIndex))
                    val sealedEffect = assertNotNull(historyModel.pendingScrollEffect.first { it != null })
                    val sealedTarget = assertIs<ProgressNoteHistoryItemViewModel>(
                        assertIs<HistoryScrollTarget.Item>(sealedEffect.target).item,
                    )
                    assertEquals(sealedNote.commitIndex, sealedTarget.commitIndex)
                    assertIs<ProgressNoteHistoryItemState.Collapsed>(sealedTarget.state.value)
                    val windowAfterSealedJump = historyModel.historyItems.value
                    val sealedPos = (0 until windowAfterSealedJump.size).first {
                        windowAfterSealedJump.keyAt(it) == HistoryRowKey(sealedNote.commitIndex, sealedNote.partIndex)
                    }
                    assertEquals(1, windowAfterSealedJump.nestingDepthAt(sealedPos))
                    assertFalse((0 until windowAfterSealedJump.size).any {
                        windowAfterSealedJump.keyAt(it) == HistoryRowKey(sealedWork, 0)
                    })
                    historyModel.acknowledgeScrollEffect(sealedEffect)

                    // 2. Collapse open WorkGroup, then check out open folded ProgressNote: auto-expands open WorkGroup only.
                    val openGroup = List(windowAfterSealedJump.size) { windowAfterSealedJump.peek(it) }
                        .filterIsInstance<WorkGroupHistoryItemViewModel>()
                        .first { it.state.value is WorkGroupHistoryItemState.Open }
                    openGroup.collapse()
                    historyModel.historyItems.first { w ->
                        (0 until w.size).none { w.keyAt(it) == HistoryRowKey(openNote1.commitIndex, openNote1.partIndex) }
                    }
                    assertTrue(indexModel.checkOut(indexWindow.generation, openNote1.commitIndex, openNote1.partIndex))
                    val openEffect = assertNotNull(historyModel.pendingScrollEffect.first { it != null })
                    val openTarget = assertIs<ProgressNoteHistoryItemViewModel>(
                        assertIs<HistoryScrollTarget.Item>(openEffect.target).item,
                    )
                    assertEquals(openNote1.commitIndex, openTarget.commitIndex)
                    assertIs<ProgressNoteHistoryItemState.Collapsed>(openTarget.state.value)
                    assertTrue((openGroup.state.value as WorkGroupHistoryItemState.Open).expanded)
                    val windowAfterOpenJump = historyModel.historyItems.value
                    val openPos = (0 until windowAfterOpenJump.size).first {
                        windowAfterOpenJump.keyAt(it) == HistoryRowKey(openNote1.commitIndex, openNote1.partIndex)
                    }
                    assertEquals(1, windowAfterOpenJump.nestingDepthAt(openPos))
                    assertFalse((0 until windowAfterOpenJump.size).any {
                        windowAfterOpenJump.keyAt(it) == HistoryRowKey(openWork1, 0)
                    })
                    historyModel.acknowledgeScrollEffect(openEffect)
                }
            }
        } finally {
            indexModel.close()
            historyModel.close()
            historyScope.cancelAndJoin()
            scope.cancelAndJoin()
        }
    }

    test("checking out a same-commit sealed progress note between two anchors expands only the right anchor work group") {
        val storage = HistoryTestStorage(testIndexSettings("same-commit-note-jump"))
        val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
        val commentaryA = AssistantMessage.Commentary(listOf(ContentItem.OutputText("A")))
        val commentaryB = AssistantMessage.Commentary(listOf(ContentItem.OutputText("B")))
        val u1 = storage.commit(StableUserMessage(listOf(ContentItem.InputText("u1"))))
        val batch = storage.commit(
            listOf(
                work,
                commentaryA,
                IndexEvent.NoSteer.ProgressNote("between A and B"),
                work,
                commentaryB,
            ),
        )

        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val historyScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val historyModel = createAgentHistoryViewModel(
            AgentHistorySource(storage.projection),
            historyScope,
            MutableStateFlow(false),
        )
        val indexModel = createHistoryIndexViewModel(
            object : HistoryIndexDependencies {
                override val projection = storage.projection
                override fun requestScrollToStorageIndex(index: Long) = historyModel.requestScrollToStorageIndex(index)
                override fun requestScrollToStorageRow(index: Long, partIndex: Int) =
                    historyModel.requestScrollToRow(HistoryRowKey(index, partIndex))
            },
            scope,
        )
        try {
            withContext(Dispatchers.Default) {
                withTimeout(5.seconds) {
                    historyModel.loadState.first { it == AgentHistoryLoadState.Ready }
                    val indexWindow = indexModel.awaitIndexes(listOf(u1, batch))
                    val batchEntries = indexWindow.entriesAt(batch)
                    assertEquals(listOf(1, 2, 4), batchEntries.map { it.partIndex })
                    assertEquals(HistoryIndexEntryKind.ProgressNote, batchEntries[1].kind)

                    assertTrue(indexModel.checkOut(indexWindow.generation, batch, 2))
                    val effect = assertNotNull(historyModel.pendingScrollEffect.first { it != null })
                    val target = assertIs<ProgressNoteHistoryItemViewModel>(
                        assertIs<HistoryScrollTarget.Item>(effect.target).item,
                    )
                    assertEquals(HistoryRowKey(batch, 2), target.rowKey)
                    assertIs<ProgressNoteHistoryItemState.Collapsed>(target.state.value)
                    val window = historyModel.historyItems.value
                    val keys = List(window.size) { window.keyAt(it) as HistoryRowKey }
                    val notePos = keys.indexOf(HistoryRowKey(batch, 2))
                    assertTrue(notePos >= 0)
                    assertEquals(1, window.nestingDepthAt(notePos))
                    // Left anchor A's work group (batch:0) stays collapsed; inner work (batch:3) stays collapsed.
                    assertFalse(HistoryRowKey(batch, 0) in keys)
                    assertFalse(HistoryRowKey(batch, 3) in keys)
                    assertTrue(HistoryRowKey.sealedWorkGroup(HistoryPosition(batch, 1)) in keys)
                    assertTrue(HistoryRowKey.sealedWorkGroup(HistoryPosition(batch, 4)) in keys)
                    historyModel.acknowledgeScrollEffect(effect)
                }
            }
        } finally {
            indexModel.close()
            historyModel.close()
            historyScope.cancelAndJoin()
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
