package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryLiveTailState
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.belongsToOpenWorkGroup
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.NoticeHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState as Note
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkEventHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.history.testing.InMemoryHistoryProjectionPort
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val messageTodoHistoryTest by testSuite {
    test("three-level sealed and open progress notes retain todo, expand on demand, keep Work.Event open, and handle revert") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            val steps = listOf(PlanItemArg("Review", StepStatus.InProgress))
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("start"))), ts(10))
            val leadingSealedWork = storage.commit(work, ts(11))
            val sealedNote = storage.appendMessageCommit("sealed note", ts(12), todo = steps)
            val sealedNoteWork = storage.commit(work, ts(14))
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("seal"))), ts(16))
            val foldedOpenNote = storage.appendMessageCommit("with work", ts(18), todo = steps)
            val foldedOpenWork = storage.commit(work, ts(20))
            storage.appendMessageCommit("plain", ts(22))
            storage.appendMessageCommit("cleared", ts(24), todo = emptyList())
            val tail = storage.appendMessageCommit("latest", ts(26), todo = steps)

            val projection = object : HistoryProjectionPort by storage.projection {
                var failOnce = true
                override suspend fun read(query: AgentHistoryQuery): AgentHistoryResult {
                    if (query is AgentHistoryQuery.Group && query.groupRange == Span(foldedOpenWork, foldedOpenWork) && failOnce) {
                        failOnce = false
                        error("action load failed")
                    }
                    return storage.projection.read(query)
                }
            }
            val model = createAgentHistoryViewModel(AgentHistorySource(projection), supervisorChildScope(), MutableStateFlow(false))
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                val window = model.historyItems.value
                assertEquals(listOf(1, 1, 1, 1, 0, 0, 0, 0), window.depths())
                val notes = List(window.size) { window.peek(it) }.filterIsInstance<ProgressNoteHistoryItemViewModel>()
                assertEquals(listOf(steps, emptyList(), null, steps), notes.map { it.todo })
                notes.take(3).forEach { assertIs<Note.Leaf>(it.state.value) }
                val openGroup = assertIs<WorkGroupHistoryItemViewModel>(window.peek(4))
                val openGroupState = assertIs<WorkGroupHistoryItemState.Open>(
                    openGroup.state.first { it is WorkGroupHistoryItemState.Open && it.committedWorkCount == 1 },
                )
                assertTrue(openGroupState.expanded)
                assertEquals(1, openGroupState.committedWorkCount)
                assertEquals(0, openGroupState.pendingWorkCount)
                assertEquals(4, openGroupState.progressNoteCount)

                val foldedNote = notes.last()
                assertEquals(foldedOpenNote.commitIndex, foldedNote.commitIndex)
                assertIs<Note.Collapsed>(foldedNote.state.value)
                foldedNote.toggle()
                foldedNote.state.first { it is Note.Failed }
                assertEquals(steps, foldedNote.todo)
                foldedNote.toggle()
                foldedNote.state.first { it is Note.Expanded }
                assertEquals(steps, foldedNote.todo)
                val withExpandedFolded = model.historyItems.first { w -> w.containsKey(HistoryRowKey(foldedOpenWork, 0)) }
                assertEquals(2, withExpandedFolded.depthOfKey(HistoryRowKey(foldedOpenWork, 0)))
                assertEquals(1, withExpandedFolded.depthOfKey(HistoryRowKey(foldedOpenNote.commitIndex, 0)))
                foldedNote.toggle()
                model.historyItems.first { w -> !w.containsKey(HistoryRowKey(foldedOpenWork, 0)) }

                val sealedGroup = assertIs<WorkGroupHistoryItemViewModel>(window.peek(6))
                assertEquals(2, sealedGroup.itemCount)
                assertEquals(1, sealedGroup.progressNoteCount)
                sealedGroup.expand()
                val expandedSealed = model.historyItems.first { w -> w.containsKey(HistoryRowKey(sealedNote.commitIndex, 0)) }
                assertEquals(1, expandedSealed.depthOfKey(HistoryRowKey(sealedNote.commitIndex, 0)))
                assertEquals(1, expandedSealed.depthOfKey(HistoryRowKey(leadingSealedWork, 0)))
                assertFalse(expandedSealed.containsKey(HistoryRowKey(sealedNoteWork, 0)))
                val sealedNoteVm = assertIs<ProgressNoteHistoryItemViewModel>(
                    expandedSealed.itemForKey(HistoryRowKey(sealedNote.commitIndex, 0)),
                )
                assertIs<Note.Collapsed>(sealedNoteVm.state.value)
                assertEquals(steps, sealedNoteVm.todo)
                sealedNoteVm.toggle()
                val expandedNoteWork = model.historyItems.first { w -> w.containsKey(HistoryRowKey(sealedNoteWork, 0)) }
                assertEquals(2, expandedNoteWork.depthOfKey(HistoryRowKey(sealedNoteWork, 0)))
                sealedGroup.collapse()
                model.historyItems.first { w -> !w.containsKey(HistoryRowKey(sealedNote.commitIndex, 0)) }

                // Work.Event commits must stay open inside the active ProgressNote (no premature foldOpenEvents).
                val events = listOf(
                    StableTerminalExitedEvent(1, "Build", "build", 0),
                    Work.Event.DynamicEventObserved("example", "Observed"),
                    Work.Event.AwaitTimedOut(eventIds = listOf("example")),
                )
                val eventsIndex = storage.commit(events, ts(28))
                val afterEvents = model.historyItems.first { w -> w.size > 0 && w.keyAt(0) == HistoryRowKey(eventsIndex, 2) }
                assertEquals(listOf(2, 2, 2), (0..2).map { afterEvents.nestingDepthAt(it) })
                assertEquals(events.asReversed(), (0..2).map { assertIs<WorkEventHistoryItemViewModel>(afterEvents.peek(it)).event })
                val openTailNote = assertIs<ProgressNoteHistoryItemViewModel>(afterEvents.peek(3))
                assertEquals(tail.commitIndex, openTailNote.commitIndex)
                val openTailNoteState = assertIs<Note.Open>(openTailNote.state.value)
                assertTrue(openTailNoteState.expanded)
                assertEquals(3, openTailNoteState.committedWorkCount)
                assertEquals(steps, openTailNote.todo)

                // Sealing with an outer anchor (FailureNotice) folds the entire open region cleanly without duplicates.
                storage.commit(IndexEvent.NoSteer.FailureNotice("Failed"), ts(30))
                val sealed = model.historyItems.first { w -> w.size > 0 && w.peek(0) is NoticeHistoryItemViewModel }
                assertEquals(0, sealed.nestingDepthAt(0))
                val newlySealedGroup = assertIs<WorkGroupHistoryItemViewModel>(sealed.peek(1))
                assertEquals(4, newlySealedGroup.itemCount)
                assertEquals(4, newlySealedGroup.progressNoteCount)
                assertIs<WorkGroupHistoryItemState.Collapsed>(newlySealedGroup.state.value)
                assertIs<MessageHistoryItemViewModel>(sealed.peek(2))
                newlySealedGroup.expand()
                val expandedNewGroup = model.historyItems.first { w -> w.containsKey(HistoryRowKey(tail.commitIndex, 0)) }
                val sealedTailNote = assertIs<ProgressNoteHistoryItemViewModel>(
                    expandedNewGroup.itemForKey(HistoryRowKey(tail.commitIndex, 0)),
                )
                sealedTailNote.toggle()
                val expandedEvents = model.historyItems.first { w -> w.containsKey(HistoryRowKey(eventsIndex, 2)) }
                val noteExpanded = assertIs<Note.Expanded>(sealedTailNote.state.value)
                assertEquals(events.asReversed(), noteExpanded.children.map { assertIs<WorkEventHistoryItemViewModel>(it).event })
                assertEquals(listOf(2, 1, 0), noteExpanded.childKeys.map { it.partIndex })
                assertEquals(listOf(eventsIndex), noteExpanded.childKeys.map { it.commitIndex }.distinct())
                assertEquals(2, expandedEvents.depthOfKey(HistoryRowKey(eventsIndex, 2)))

                // Revert invalidates generation and clears open state cleanly.
                storage.revert(tail.commitIndex)
                val reverted = model.historyItems.first { it.generation != window.generation && it.size > 0 }
                val latestAfterRevert = assertIs<ProgressNoteHistoryItemViewModel>(reverted.peek(0))
                assertEquals("cleared", latestAfterRevert.message)
                assertEquals(emptyList(), latestAfterRevert.todo)
                assertIs<Note.Leaf>(latestAfterRevert.state.value)
                assertEquals(1, reverted.nestingDepthAt(0))
            } finally {
                model.close()
            }
        }
    }

    test("open work group and open progress note collapse hide live tail while keeping pending counts and final stream at depth 0") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("start"))), ts(10))
            val leadWork = storage.commit(work, ts(12))

            val pending = PendingAcpToolCall(toolCallId = "p1", title = "Compile")
            val coreFlow = MutableStateFlow<AgentSnapshotResult?>(
                snapshotCore(storage.currentHead(), listOf(pending)),
            )
            val stream1 = TurnStream(RevertClock(0), TurnClock(1), "flow-think", 4L)
            val stream2 = TurnStream(RevertClock(0), TurnClock(1), "flow-final", 4L)
            val turnState = MutableStateFlow<TurnState>(
                TurnState.Active(TurnLeaseId("lease-1"), TurnClock(1), TurnPhase.RequestLlm(stream1)),
            )
            val streamingSource = HistoryStreamingSource(
                turnState = turnState,
                observe = { cursor ->
                    flow {
                        emit(StreamingContentFrame.Snapshot(cursor))
                        val delta = if (cursor.flowId == stream1.flowId) {
                            StreamingDelta.ReasoningDelta(0u, "thinking")
                        } else {
                            StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, "final answer")
                        }
                        emit(
                            StreamingContentFrame.Deltas(
                                cursor,
                                listOf(StreamingDelta.PartStarted(0u), delta),
                            ),
                        )
                        awaitCancellation()
                    }
                },
            )
            val port = InMemoryHistoryProjectionPort(storage, storage.head, publishedCore = coreFlow)
            val scope = supervisorChildScope()
            val model = createAgentHistoryViewModel(AgentHistorySource(port, streamingSource), scope, MutableStateFlow(true))
            val streamSubscriber = scope.launch { model.streamingItem.collect {} }
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                model.pendingTools.first { it.size == 1 }
                val thinkStream = assertIs<HistoryStreamingItem.Output>(
                    model.streamingItem.first { it is HistoryStreamingItem.Output },
                )
                assertTrue(thinkStream.belongsToOpenWorkGroup())

                // Open WorkGroup without ProgressNote -> committed work and live tail both at depth 1.
                val w1 = model.historyItems.value
                assertEquals(HistoryRowKey(leadWork, 0), w1.keyAt(0))
                assertEquals(1, w1.nestingDepthAt(0))
                val openGroup = assertIs<WorkGroupHistoryItemViewModel>(w1.peek(1))
                assertEquals(0, w1.nestingDepthAt(1))
                assertEquals(HistoryLiveTailState(visible = true, depth = 1), w1.liveTailState)
                val openGroupState = assertIs<WorkGroupHistoryItemState.Open>(
                    openGroup.state.first { it is WorkGroupHistoryItemState.Open && it.pendingWorkCount == 1 },
                )
                assertTrue(openGroupState.expanded)
                assertEquals(1, openGroupState.committedWorkCount)
                assertEquals(1, openGroupState.pendingWorkCount)
                assertEquals(0, openGroupState.progressNoteCount)

                // Collapsing open WorkGroup hides open work and live tail while preserving pending count.
                openGroup.collapse()
                val collapsedGroupWindow = model.historyItems.first { !it.liveTailState.visible }
                assertEquals(2, collapsedGroupWindow.size)
                assertEquals(HistoryLiveTailState(visible = false, depth = 1), collapsedGroupWindow.liveTailState)
                val collapsedGroupState = assertIs<WorkGroupHistoryItemState.Open>(openGroup.state.value)
                assertFalse(collapsedGroupState.expanded)
                assertEquals(1, collapsedGroupState.committedWorkCount)
                assertEquals(1, collapsedGroupState.pendingWorkCount)

                openGroup.expand()
                val expandedGroupWindow = model.historyItems.first { it.liveTailState.visible }
                assertEquals(3, expandedGroupWindow.size)
                assertEquals(HistoryLiveTailState(visible = true, depth = 1), expandedGroupWindow.liveTailState)

                // Adding an open ProgressNote + work moves owned committed work and live tail to depth 2.
                val note = storage.appendMessageCommit("step 1", ts(15))
                val noteWork = storage.commit(work, ts(18))
                coreFlow.value = snapshotCore(storage.currentHead(), listOf(pending))
                val w2 = model.historyItems.first { it.size >= 4 && it.keyAt(0) == HistoryRowKey(noteWork, 0) }
                assertEquals(2, w2.nestingDepthAt(0))
                assertEquals(1, w2.nestingDepthAt(1))
                assertEquals(1, w2.nestingDepthAt(2))
                assertEquals(0, w2.nestingDepthAt(3))
                assertEquals(HistoryLiveTailState(visible = true, depth = 2), w2.liveTailState)

                val openNote = assertIs<ProgressNoteHistoryItemViewModel>(w2.peek(1))
                assertEquals(note.commitIndex, openNote.commitIndex)
                val noteOpenState = openNote.state.first { it is Note.Open && it.pendingWorkCount == 1 } as Note.Open
                assertTrue(noteOpenState.expanded)
                assertEquals(1, noteOpenState.committedWorkCount)
                assertEquals(1, noteOpenState.pendingWorkCount)
                assertTrue(noteOpenState.hasLiveTail)

                // Collapsing open ProgressNote hides its committed work & live tail while keeping pending counts.
                openNote.toggle()
                val collapsedNoteWindow = model.historyItems.first { !it.liveTailState.visible }
                assertFalse(collapsedNoteWindow.containsKey(HistoryRowKey(noteWork, 0)))
                assertTrue(collapsedNoteWindow.containsKey(HistoryRowKey(note.commitIndex, 0)))
                assertEquals(HistoryLiveTailState(visible = false, depth = 2), collapsedNoteWindow.liveTailState)
                val collapsedNoteState = assertIs<Note.Open>(openNote.state.value)
                assertFalse(collapsedNoteState.expanded)
                assertEquals(1, collapsedNoteState.committedWorkCount)
                assertEquals(1, collapsedNoteState.pendingWorkCount)

                // Expanding open ProgressNote restores depth-2 rows and live tail.
                openNote.toggle()
                val restoredNoteWindow = model.historyItems.first {
                    it.liveTailState.visible && it.containsKey(HistoryRowKey(noteWork, 0))
                }
                assertEquals(2, restoredNoteWindow.depthOfKey(HistoryRowKey(noteWork, 0)))
                assertEquals(HistoryLiveTailState(visible = true, depth = 2), restoredNoteWindow.liveTailState)

                // Final assistant streaming never belongs to open WorkGroup (always depth 0).
                turnState.value = TurnState.Active(TurnLeaseId("lease-1"), TurnClock(1), TurnPhase.RequestLlm(stream2))
                val finalStream = assertIs<HistoryStreamingItem.Output>(
                    model.streamingItem.first { it is HistoryStreamingItem.Output && !it.belongsToOpenWorkGroup() },
                )
                assertFalse(finalStream.belongsToOpenWorkGroup())
            } finally {
                streamSubscriber.cancel()
                model.close()
            }
        }
    }

    test("history index jump expands sealed and collapsed open work groups to target progress note without expanding inner work") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("u1"))), ts(10))
            storage.commit(work, ts(11))
            val sealedNote1 = storage.appendMessageCommit("sealed step 1", ts(12))
            val sealedNote1WorkA = storage.commit(work, ts(14))
            val sealedNote1WorkB = storage.commit(work, ts(15))
            storage.appendMessageCommit("sealed step 2 leaf", ts(16))
            storage.commit(AssistantMessage.Final(listOf(ContentItem.OutputText("reply 1"))), ts(18))

            storage.commit(StableUserMessage(listOf(ContentItem.InputText("u2"))), ts(20))
            val zeroWorkNote = storage.appendMessageCommit("0-work sealed note", ts(21))
            storage.commit(AssistantMessage.Final(listOf(ContentItem.OutputText("reply 2"))), ts(22))

            storage.commit(StableUserMessage(listOf(ContentItem.InputText("u3"))), ts(24))
            val openNote1 = storage.appendMessageCommit("open step 1", ts(25))
            val openNote1Work = storage.commit(work, ts(26))
            storage.appendMessageCommit("open step 2", ts(27))

            val model = createAgentHistoryViewModel(AgentHistorySource(storage.projection), supervisorChildScope(), MutableStateFlow(false))
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }

                // 1. Jump to sealed ProgressNote with work: outer WorkGroup expands, target note stays Collapsed.
                model.requestScrollToRow(HistoryRowKey(sealedNote1.commitIndex, sealedNote1.partIndex))
                val effect1 = assertNotNull(model.pendingScrollEffect.first { it != null })
                val target1 = assertIs<ProgressNoteHistoryItemViewModel>(assertIs<HistoryScrollTarget.Item>(effect1.target).item)
                assertEquals(sealedNote1.commitIndex, target1.commitIndex)
                assertIs<Note.Collapsed>(target1.state.value)
                val w1 = model.historyItems.value
                assertEquals(1, w1.depthOfKey(HistoryRowKey(sealedNote1.commitIndex, 0)))
                assertFalse(w1.containsKey(HistoryRowKey(sealedNote1WorkA, 0)))
                assertFalse(w1.containsKey(HistoryRowKey(sealedNote1WorkB, 0)))
                model.acknowledgeScrollEffect(effect1)

                // 2. Jump to 0-work sealed ProgressNote inside 0-work WorkGroup.
                model.requestScrollToRow(HistoryRowKey(zeroWorkNote.commitIndex, zeroWorkNote.partIndex))
                val effect2 = assertNotNull(model.pendingScrollEffect.first { it != null })
                val target2 = assertIs<ProgressNoteHistoryItemViewModel>(assertIs<HistoryScrollTarget.Item>(effect2.target).item)
                assertEquals(zeroWorkNote.commitIndex, target2.commitIndex)
                assertIs<Note.Leaf>(target2.state.value)
                assertEquals(1, model.historyItems.value.depthOfKey(HistoryRowKey(zeroWorkNote.commitIndex, 0)))
                model.acknowledgeScrollEffect(effect2)

                // 3. Collapse open WorkGroup, then jump to open ProgressNote: auto-expands open WorkGroup without expanding inner work.
                val currentWindow = model.historyItems.value
                val openGroup = List(currentWindow.size) { currentWindow.peek(it) }
                    .filterIsInstance<WorkGroupHistoryItemViewModel>()
                    .first { it.state.value is WorkGroupHistoryItemState.Open }
                openGroup.collapse()
                model.historyItems.first { w -> !w.containsKey(HistoryRowKey(openNote1.commitIndex, 0)) }

                model.requestScrollToRow(HistoryRowKey(openNote1.commitIndex, openNote1.partIndex))
                val effect3 = assertNotNull(model.pendingScrollEffect.first { it != null })
                val target3 = assertIs<ProgressNoteHistoryItemViewModel>(assertIs<HistoryScrollTarget.Item>(effect3.target).item)
                assertEquals(openNote1.commitIndex, target3.commitIndex)
                assertIs<Note.Collapsed>(target3.state.value)
                assertTrue((openGroup.state.value as WorkGroupHistoryItemState.Open).expanded)
                assertEquals(1, model.historyItems.value.depthOfKey(HistoryRowKey(openNote1.commitIndex, 0)))
                assertFalse(model.historyItems.value.containsKey(HistoryRowKey(openNote1Work, 0)))
                model.acknowledgeScrollEffect(effect3)
            } finally {
                model.close()
            }
        }
    }

    test("expandCallIds penetrates sealed progress note level without expanding unrelated notes") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("u1"))), ts(10))
            val pending = PendingAcpToolCall(toolCallId = "nested-call", title = "Run tests")
            val coreFlow = MutableStateFlow<AgentSnapshotResult?>(
                snapshotCore(storage.currentHead(), listOf(pending)),
            )
            val port = InMemoryHistoryProjectionPort(storage, storage.head, publishedCore = coreFlow)
            val model = createAgentHistoryViewModel(AgentHistorySource(port), supervisorChildScope(), MutableStateFlow(true))
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                model.pendingTools.first { it.size == 1 }
                val gen = model.historyItems.value.generation
                model.setPendingAcpExpanded(gen, "nested-call", true)

                storage.commit(StableAcpToolCall(toolCallId = "lead-call", title = "Lead"), ts(11))
                val note1 = storage.appendMessageCommit("note 1", ts(12))
                val targetToolIdx = storage.commit(StableAcpToolCall(toolCallId = "nested-call", title = "Run tests"), ts(14))
                val note2 = storage.appendMessageCommit("note 2", ts(16))
                val otherToolIdx = storage.commit(StableAcpToolCall(toolCallId = "other-call", title = "Other"), ts(18))
                val finalIdx = storage.commit(AssistantMessage.Final(listOf(ContentItem.OutputText("done"))), ts(20))

                val window = model.historyItems.first { w -> w.containsKey(HistoryRowKey(finalIdx, 0)) }
                assertTrue(window.containsKey(HistoryRowKey(note1.commitIndex, 0)))
                assertTrue(window.containsKey(HistoryRowKey(note2.commitIndex, 0)))
                assertTrue(window.containsKey(HistoryRowKey(targetToolIdx, 0)))
                assertFalse(window.containsKey(HistoryRowKey(otherToolIdx, 0)))
                assertEquals(2, window.depthOfKey(HistoryRowKey(targetToolIdx, 0)))

                val note1Vm = assertIs<ProgressNoteHistoryItemViewModel>(window.itemForKey(HistoryRowKey(note1.commitIndex, 0)))
                val note2Vm = assertIs<ProgressNoteHistoryItemViewModel>(window.itemForKey(HistoryRowKey(note2.commitIndex, 0)))
                val targetToolVm = assertIs<ToolHistoryItemViewModel>(window.itemForKey(HistoryRowKey(targetToolIdx, 0)))
                assertIs<Note.Expanded>(note1Vm.state.value)
                assertIs<Note.Collapsed>(note2Vm.state.value)
                assertIs<ToolHistoryItemState.Expanded>(targetToolVm.state.value)
            } finally {
                model.close()
            }
        }
    }

    test("incremental tail rewind and sealing remove superseded open notes and children without duplicates") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            val userIdx = storage.commit(StableUserMessage(listOf(ContentItem.InputText("u"))), ts(10))
            val n1 = storage.appendMessageCommit("first", ts(12))
            val w1 = storage.commit(work, ts(14))
            val w2 = storage.commit(work, ts(16))

            val model = createAgentHistoryViewModel(AgentHistorySource(storage.projection), supervisorChildScope(), MutableStateFlow(false))
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                val initial = model.historyItems.value
                assertEquals(
                    listOf(
                        HistoryRowKey(w2, 0),
                        HistoryRowKey(w1, 0),
                        HistoryRowKey(n1.commitIndex, 0),
                        HistoryRowKey(userIdx + 1, -1),
                        HistoryRowKey(userIdx, 0),
                    ),
                    initial.keys(),
                )

                // New ProgressNote rewinds & folds n1 without leaving orphan w1/w2 rows.
                val n2 = storage.appendMessageCommit("second", ts(18))
                val afterN2 = model.historyItems.first { it.size > 0 && it.keyAt(0) == HistoryRowKey(n2.commitIndex, 0) }
                assertEquals(
                    listOf(
                        HistoryRowKey(n2.commitIndex, 0),
                        HistoryRowKey(n1.commitIndex, 0),
                        HistoryRowKey(userIdx + 1, -1),
                        HistoryRowKey(userIdx, 0),
                    ),
                    afterN2.keys(),
                )
                val foldedN1 = assertIs<ProgressNoteHistoryItemViewModel>(afterN2.peek(1))
                assertIs<Note.Collapsed>(foldedN1.state.value)
                assertEquals(2, foldedN1.workItemCount)

                // Expanding folded n1 inside open group, then sealing with AssistantFinal drops all open rows cleanly.
                foldedN1.toggle()
                model.historyItems.first { it.containsKey(HistoryRowKey(w2, 0)) }
                val finalIdx = storage.commit(AssistantMessage.Final(listOf(ContentItem.OutputText("sealed"))), ts(20))
                val sealed = model.historyItems.first { it.size > 0 && it.keyAt(0) == HistoryRowKey(finalIdx, 0) }
                assertEquals(
                    listOf(
                        HistoryRowKey(finalIdx, 0),
                        HistoryRowKey(finalIdx, -1),
                        HistoryRowKey(userIdx, 0),
                    ),
                    sealed.keys(),
                )
                val sealedGroup = assertIs<WorkGroupHistoryItemViewModel>(sealed.peek(1))
                assertEquals(2, sealedGroup.itemCount)
                assertEquals(2, sealedGroup.progressNoteCount)
                assertIs<WorkGroupHistoryItemState.Collapsed>(sealedGroup.state.value)
            } finally {
                model.close()
            }
        }
    }
}

private fun ts(seconds: Long): Instant = Instant.fromEpochSeconds(1_700_000_000L + seconds)

private fun snapshotCore(head: TimelineHead, pending: List<PendingRecord>): AgentSnapshotResult.Core =
    AgentSnapshotResult.Core(
        head = head,
        core = AgentCoreView(
            state = AgentStateSnapshot(value = AgentStateValue.Empty, pending = pending),
            settings = KodexAgentSettings(
                cwd = AgentCwd("env-test", "."),
                runner = AgentRunnerSettings.fresh(
                    AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model")),
                ),
            ),
            settingsCommitIndex = 0L,
            previousSettingsCwd = null,
            ask = null,
            llmRequestMeta = null,
            latestResponseTpsSample = null,
            lastStreamInvalidatingIndex = null,
            lastCompactionIndex = null,
            activeTurnStart = null,
            updatedAt = null,
        ),
    )

private fun HistoryItemWindow.keys(): List<HistoryRowKey> = List(size) { keyAt(it) as HistoryRowKey }
private fun HistoryItemWindow.depths(): List<Int> = List(size) { nestingDepthAt(it) }
private fun HistoryItemWindow.containsKey(key: HistoryRowKey): Boolean = (0 until size).any { keyAt(it) == key }
private fun HistoryItemWindow.depthOfKey(key: HistoryRowKey): Int =
    nestingDepthAt((0 until size).first { keyAt(it) == key })
private fun HistoryItemWindow.itemForKey(key: HistoryRowKey) =
    peek((0 until size).first { keyAt(it) == key })
