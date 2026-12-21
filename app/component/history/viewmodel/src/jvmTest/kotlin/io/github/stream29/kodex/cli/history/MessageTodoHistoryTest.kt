package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Boundary
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.OpenWorkGroupSummary
import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WindowQuery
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
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.HistoryStreamingSegment
import io.github.stream29.kodex.app.history.contract.HistoryStreamingWorkGroupKey
import io.github.stream29.kodex.app.history.contract.hasLeadingOpenWork
import io.github.stream29.kodex.app.history.contract.projectSegments
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.NoticeHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState as Note
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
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
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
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
                    if (query is AgentHistoryQuery.Group &&
                        query.groupRange == PositionSpan(HistoryPosition(foldedOpenWork, 0), HistoryPosition(foldedOpenWork, 0)) &&
                        failOnce
                    ) {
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
            storage.commit(Snapshot.PendingTools(listOf(pending)), ts(13))
            val coreFlow = MutableStateFlow<AgentSnapshotResult?>(
                snapshotCore(storage.currentHead(), listOf(pending)),
            )
            val stream1 = TurnStream(RevertClock(0), TurnClock(1), "flow-think", storage.currentHead().headIndex)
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
                assertTrue(thinkStream.hasLeadingOpenWork())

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
                val stream2 = TurnStream(RevertClock(0), TurnClock(1), "flow-final", storage.currentHead().headIndex)
                turnState.value = TurnState.Active(TurnLeaseId("lease-1"), TurnClock(1), TurnPhase.RequestLlm(stream2))
                val finalStream = assertIs<HistoryStreamingItem.Output>(
                    model.streamingItem.first { it is HistoryStreamingItem.Output && !it.hasLeadingOpenWork() },
                )
                assertFalse(finalStream.hasLeadingOpenWork())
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
            storage.commit(Snapshot.PendingTools(listOf(pending)), ts(10))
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
                val targetToolIdx = storage.commit(
                    listOf(
                        StableAcpToolCall(toolCallId = "nested-call", title = "Run tests"),
                        Snapshot.PendingTools(emptyList()),
                    ),
                    ts(14),
                )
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
                        HistoryRowKey.openWorkGroup(HistoryPosition(userIdx, 0)),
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
                        HistoryRowKey.openWorkGroup(HistoryPosition(userIdx, 0)),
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
                        HistoryRowKey.sealedWorkGroup(HistoryPosition(finalIdx, 0)),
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

    test("same-commit multi-anchor groups, Agent 3789 ordering, same-commit suffix sealing, and readRecordedImage work cleanly") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            fun commentary(text: String) = AssistantMessage.Commentary(listOf(ContentItem.OutputText(text)))
            fun reasoning(text: String) = StableReasoning(
                ResponseItem.Reasoning(summary = listOf(ReasoningItemReasoningSummary.SummaryText(text))),
            )

            val userIdx = storage.commit(StableUserMessage(listOf(ContentItem.InputText("u"))), ts(10))
            // Recorded image commit to verify readRecordedImage still resolves via PositionSpan.ofCommit.
            val mediaIdx = storage.commit(
                StableReadMedia(
                    callId = "media-1",
                    arguments = ReadMediaToolArguments(path = "diagram.png"),
                    result = StableReadMediaResult.Success(
                        ReadMediaToolOutput(imageUrl = "data:image/png;base64,AA==", detail = MediaDetail.High),
                    ),
                ),
                ts(11),
            )
            // Agent 3789 Case 1 + leading work: Work0 -> Commentary A -> Reasoning -> Commentary B -> Work2.
            val batchIdx = storage.commit(
                listOf(work, commentary("A"), reasoning("between A and B"), commentary("B"), work),
                ts(15),
            )

            val model = createAgentHistoryViewModel(AgentHistorySource(storage.projection), supervisorChildScope(), MutableStateFlow(false))
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                val w1 = model.historyItems.value
                assertEquals(
                    listOf(
                        HistoryRowKey(batchIdx, 4),
                        HistoryRowKey.openWorkGroup(HistoryPosition(batchIdx, 3)),
                        HistoryRowKey(batchIdx, 3),
                        HistoryRowKey.sealedWorkGroup(HistoryPosition(batchIdx, 3)),
                        HistoryRowKey(batchIdx, 1),
                        HistoryRowKey.sealedWorkGroup(HistoryPosition(batchIdx, 1)),
                        HistoryRowKey(userIdx, 0),
                    ),
                    w1.keys(),
                )
                val openGroup = assertIs<WorkGroupHistoryItemViewModel>(w1.peek(1))
                assertEquals(PositionSpan(HistoryPosition(batchIdx, 4), HistoryPosition(batchIdx, 4)), openGroup.positionRange)
                val groupB = assertIs<WorkGroupHistoryItemViewModel>(w1.peek(3))
                assertEquals(PositionSpan(HistoryPosition(batchIdx, 2), HistoryPosition(batchIdx, 2)), groupB.positionRange)
                assertEquals(1, groupB.itemCount)
                val groupA = assertIs<WorkGroupHistoryItemViewModel>(w1.peek(5))
                assertEquals(PositionSpan(HistoryPosition(mediaIdx, 0), HistoryPosition(batchIdx, 0)), groupA.positionRange)
                assertEquals(2, groupA.itemCount)

                // Expanding groupB reveals ONLY reasoning (batchIdx:2) between A and B.
                groupB.expand()
                val expandedB = model.historyItems.first { it.containsKey(HistoryRowKey(batchIdx, 2)) }
                assertIs<ReasoningHistoryItemViewModel>(expandedB.itemForKey(HistoryRowKey(batchIdx, 2)))
                assertEquals(1, expandedB.depthOfKey(HistoryRowKey(batchIdx, 2)))
                assertFalse(expandedB.containsKey(HistoryRowKey(batchIdx, 0)))

                // readRecordedImage works on the recorded media commit.
                assertEquals(
                    "data:image/png;base64,AA==",
                    model.readRecordedImage(expandedB.generation, mediaIdx, attachmentIndex = null),
                )

                // Agent 3789 Case 2 + Tail sealing: adjacent anchors + trailing open reasoning + next-commit tool, then sealed.
                val adjIdx = storage.commit(listOf(commentary("C"), commentary("D"), reasoning("tail-r")), ts(20))
                val toolIdx = storage.commit(work, ts(22))
                val w2 = model.historyItems.first { it.size > 0 && it.keyAt(0) == HistoryRowKey(toolIdx, 0) }
                // Old same-commit open suffix (batchIdx:4) was cleanly sealed into C's WorkGroup (no orphan row).
                assertFalse(w2.containsKey(HistoryRowKey(batchIdx, 4)))
                assertEquals(
                    listOf(
                        HistoryRowKey(toolIdx, 0),
                        HistoryRowKey(adjIdx, 2),
                        HistoryRowKey.openWorkGroup(HistoryPosition(adjIdx, 1)),
                        HistoryRowKey(adjIdx, 1),
                        HistoryRowKey(adjIdx, 0),
                        HistoryRowKey.sealedWorkGroup(HistoryPosition(adjIdx, 0)),
                    ),
                    w2.keys().take(6),
                )
                val joinedOpen = assertIs<WorkGroupHistoryItemViewModel>(w2.peek(2))
                assertEquals(PositionSpan(HistoryPosition(adjIdx, 2), HistoryPosition(toolIdx, 0)), joinedOpen.positionRange)
                assertEquals(2, joinedOpen.itemCount)

                // Sealing joined open interval with a final message removes both adjIdx:2 and toolIdx:0 without leftovers.
                val finalIdx = storage.commit(AssistantMessage.Final(listOf(ContentItem.OutputText("done"))), ts(25))
                val w3 = model.historyItems.first { it.size > 0 && it.keyAt(0) == HistoryRowKey(finalIdx, 0) }
                assertFalse(w3.containsKey(HistoryRowKey(adjIdx, 2)))
                assertFalse(w3.containsKey(HistoryRowKey(toolIdx, 0)))
                assertEquals(
                    listOf(
                        HistoryRowKey(finalIdx, 0),
                        HistoryRowKey.sealedWorkGroup(HistoryPosition(finalIdx, 0)),
                        HistoryRowKey(adjIdx, 1),
                        HistoryRowKey(adjIdx, 0),
                    ),
                    w3.keys().take(4),
                )
                val finalGroup = assertIs<WorkGroupHistoryItemViewModel>(w3.peek(1))
                assertEquals(PositionSpan(HistoryPosition(adjIdx, 2), HistoryPosition(toolIdx, 0)), finalGroup.positionRange)
                assertEquals(2, finalGroup.itemCount)
            } finally {
                model.close()
            }
        }
    }

    test("same-commit sealed ProgressNote seek expands right anchor only and same-commit open ProgressNote rewinds cleanly") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            fun commentary(text: String) = AssistantMessage.Commentary(listOf(ContentItem.OutputText(text)))
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("u"))), ts(10))
            val batch = storage.commit(
                listOf(
                    work,
                    commentary("A"),
                    IndexEvent.NoSteer.ProgressNote("mid-note"),
                    work,
                    commentary("B"),
                    IndexEvent.NoSteer.ProgressNote("open-note"),
                    work,
                ),
                ts(20),
            )

            val model = createAgentHistoryViewModel(AgentHistorySource(storage.projection), supervisorChildScope(), MutableStateFlow(false))
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                // Seek to same-commit sealed ProgressNote at batch:2 -> expands B's WorkGroup (anchor batch:4), NOT A's (anchor batch:1).
                model.requestScrollToRow(HistoryRowKey(batch, 2))
                val effect = assertNotNull(model.pendingScrollEffect.first { it != null })
                val target = assertIs<ProgressNoteHistoryItemViewModel>(assertIs<HistoryScrollTarget.Item>(effect.target).item)
                assertEquals(HistoryRowKey(batch, 2), target.rowKey)
                assertIs<Note.Collapsed>(target.state.value)
                val afterSeek = model.historyItems.value
                assertEquals(1, afterSeek.depthOfKey(HistoryRowKey(batch, 2)))
                assertFalse(afterSeek.containsKey(HistoryRowKey(batch, 0)))
                assertFalse(afterSeek.containsKey(HistoryRowKey(batch, 3)))
                model.acknowledgeScrollEffect(effect)

                // Re-follow latest, then append a newer ProgressNote -> rewinds & folds batch:5 without leaving batch:6 orphaned.
                model.requestScrollToLatest()
                val latestEffect = assertNotNull(model.pendingScrollEffect.first { it != null })
                model.acknowledgeScrollEffect(latestEffect)
                val nextNote = storage.appendMessageCommit("next-open-note", ts(25))
                val afterRewind = model.historyItems.first { it.size > 0 && it.keyAt(0) == HistoryRowKey(nextNote.commitIndex, 0) }
                assertFalse(afterRewind.containsKey(HistoryRowKey(batch, 6)))
                val foldedOpen = assertIs<ProgressNoteHistoryItemViewModel>(afterRewind.itemForKey(HistoryRowKey(batch, 5)))
                assertIs<Note.Collapsed>(foldedOpen.state.value)
                assertEquals(1, foldedOpen.workItemCount)
            } finally {
                model.close()
            }
        }
    }

    test("193 completed open tools keep stable heading count across Latest(192), Older, collapse/expand, trimPages hasNewer, Older boundary preservation, and pure-sealed paging") {
        withTimeout(15.seconds) {
            val storage = HistoryTestBinding().storage
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            var firstSealedIdx = 0L
            for (i in 1..260) {
                val idx = storage.commit(StableUserMessage(listOf(ContentItem.InputText("sealed-$i"))), ts(i.toLong()))
                if (i == 1) firstSealedIdx = idx
            }
            val anchorIdx = storage.commit(StableUserMessage(listOf(ContentItem.InputText("anchor"))), ts(300))
            var firstToolIdx = 0L
            var lastToolIdx = 0L
            for (i in 1..193) {
                val idx = storage.commit(work, ts(300L + i))
                if (i == 1) firstToolIdx = idx
                lastToolIdx = idx
            }
            val expectedRange = PositionSpan(HistoryPosition(firstToolIdx, 0), HistoryPosition(lastToolIdx, 0))
            var olderReadCount = 0
            // Inject a sentinel Boundary on WindowQuery.Older to prove loadOlder keeps updateBoundary = false.
            val port = object : HistoryProjectionPort by storage.projection {
                override suspend fun read(query: AgentHistoryQuery): AgentHistoryResult {
                    val result = storage.projection.read(query)
                    if (query is AgentHistoryQuery.Window && query.query is WindowQuery.Older && result is AgentHistoryResult.Window) {
                        olderReadCount++
                        val poisoned = result.window.openBoundary.copy(
                            openWorkGroupSummary = OpenWorkGroupSummary(
                                positionRange = PositionSpan(HistoryPosition(firstToolIdx, 0), HistoryPosition(firstToolIdx, 0)),
                                itemCount = 999,
                                progressNoteCount = 77,
                                elapsed = 1.seconds,
                            ),
                            openPendingCount = 88,
                        )
                        return result.copy(window = result.window.copy(openBoundary = poisoned))
                    }
                    return result
                }
            }
            val model = createAgentHistoryViewModel(AgentHistorySource(port), supervisorChildScope(), MutableStateFlow(false))
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }

                fun findOpenGroup(window: HistoryItemWindow): WorkGroupHistoryItemViewModel? =
                    List(window.size) { window.peek(it) }
                        .filterIsInstance<WorkGroupHistoryItemViewModel>()
                        .firstOrNull { it.state.value is WorkGroupHistoryItemState.Open }

                // 1. Initial Latest(192) loads 192 of 193 open tools, yet heading reports full 193 and full range.
                val initial = model.historyItems.value
                assertTrue(initial.hasOlder)
                assertFalse(initial.hasNewer)
                assertEquals(HistoryPaging.InitialLoadSize + 1, initial.size)
                val openGroup = assertNotNull(findOpenGroup(initial))
                val initialState = assertIs<WorkGroupHistoryItemState.Open>(openGroup.state.value)
                assertEquals(193, initialState.committedWorkCount)
                assertEquals(0, initialState.pendingWorkCount)
                assertEquals(0, initialState.progressNoteCount)
                assertEquals(193.seconds, initialState.elapsed)
                assertEquals(expectedRange, openGroup.positionRange)

                // 2. Collapsing and expanding open work group never alters heading counts.
                openGroup.collapse()
                val collapsedWindow = model.historyItems.first { it.size == 1 }
                val collapsedState = assertIs<WorkGroupHistoryItemState.Open>(assertNotNull(findOpenGroup(collapsedWindow)).state.value)
                assertFalse(collapsedState.expanded)
                assertEquals(193, collapsedState.committedWorkCount)
                assertEquals(0, collapsedState.pendingWorkCount)

                openGroup.expand()
                val expandedWindow = model.historyItems.first { it.size == HistoryPaging.InitialLoadSize + 1 }
                val expandedState = assertIs<WorkGroupHistoryItemState.Open>(assertNotNull(findOpenGroup(expandedWindow)).state.value)
                assertTrue(expandedState.expanded)
                assertEquals(193, expandedState.committedWorkCount)

                // 3. Triggering Older causes 192 + 64 + 1 = 257 > MaxSize(256), trimming newest 64 tools (hasNewer = true).
                //    Heading must remain 193 (and ignore the sentinel Older boundary).
                model.setFollowsLatest(expandedWindow, false)
                val olderAnchor1 = expandedWindow.peek(expandedWindow.size - HistoryPaging.PrefetchDistance / 2)
                model.reportViewport(expandedWindow, listOf(olderAnchor1))
                val afterOlder1 = model.historyItems.first { it !== expandedWindow }
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                assertTrue(olderReadCount >= 1)
                assertTrue(afterOlder1.hasNewer, "Expected trimPages to drop newest chunk and set hasNewer = true.")
                assertEquals(HistoryLiveTailState.Unowned, afterOlder1.liveTailState)
                val afterOlder1Group = assertNotNull(findOpenGroup(afterOlder1))
                val afterOlder1State = assertIs<WorkGroupHistoryItemState.Open>(afterOlder1Group.state.value)
                assertEquals(193, afterOlder1State.committedWorkCount)
                assertEquals(0, afterOlder1State.pendingWorkCount)
                assertEquals(0, afterOlder1State.progressNoteCount)
                assertEquals(193.seconds, afterOlder1State.elapsed)
                assertEquals(expectedRange, afterOlder1Group.positionRange)

                // 4. Continue paging Older until anchorIdx is loaded (still 193!), then continue until
                //    trimPages evicts all open chunks so Older enters pure sealed history (no open heading).
                var page = afterOlder1
                while (!page.containsKey(HistoryRowKey(anchorIdx, 0))) {
                    val anchor = page.peek(page.size - HistoryPaging.PrefetchDistance / 2)
                    model.reportViewport(page, listOf(anchor))
                    page = model.historyItems.first { it !== page }
                    model.loadState.first { it == AgentHistoryLoadState.Ready }
                }
                val withAnchorGroup = assertNotNull(findOpenGroup(page))
                assertEquals(193, assertIs<WorkGroupHistoryItemState.Open>(withAnchorGroup.state.value).committedWorkCount)

                while (findOpenGroup(page) != null && page.hasOlder) {
                    val anchor = page.peek(page.size - HistoryPaging.PrefetchDistance / 2)
                    model.reportViewport(page, listOf(anchor))
                    page = model.historyItems.first { it !== page }
                    model.loadState.first { it == AgentHistoryLoadState.Ready }
                }
                assertEquals(
                    null,
                    findOpenGroup(page),
                    "Paging Older into pure sealed history (openPairs.isEmpty()) must drop open WorkGroup heading.",
                )

                // 5. Jump back to Latest, then Around targeting pure sealed history (openPairs.isEmpty()) must NOT emit an open WorkGroup heading.
                model.requestScrollToLatest()
                val latestEffect = assertNotNull(model.pendingScrollEffect.first { it != null })
                model.acknowledgeScrollEffect(latestEffect)
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                assertEquals(
                    193,
                    assertIs<WorkGroupHistoryItemState.Open>(assertNotNull(findOpenGroup(model.historyItems.value)).state.value).committedWorkCount,
                )

                model.requestScrollToRow(HistoryRowKey(firstSealedIdx, 0))
                val effect = assertNotNull(model.pendingScrollEffect.first { it != null })
                model.acknowledgeScrollEffect(effect)
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                val sealedOnlyWindow = model.historyItems.value
                assertTrue(sealedOnlyWindow.containsKey(HistoryRowKey(firstSealedIdx, 0)))
                assertEquals(
                    null,
                    findOpenGroup(sealedOnlyWindow),
                    "Pure sealed Around window (openPairs.isEmpty()) must not emit an open WorkGroup heading.",
                )
            } finally {
                model.close()
            }
        }
    }

    test("tool settlement keeps stable 193+1 -> 194+0 counts across publishedCore skew and hasNewer for open WorkGroup and ProgressNote") {
        withTimeout(15.seconds) {
            val storage = HistoryTestBinding().storage
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("start"))), ts(10))
            for (i in 1..190) {
                storage.commit(work, ts(10L + i))
            }
            val openNote = storage.appendMessageCommit("active step", ts(210))
            for (i in 191..193) {
                storage.commit(work, ts(210L + (i - 190)))
            }
            val pending1 = PendingAcpToolCall(toolCallId = "settle-1", title = "Run tests")
            storage.commit(Snapshot.PendingTools(listOf(pending1)), ts(215))
            val head1 = storage.currentHead()

            val coreFlow = MutableStateFlow<AgentSnapshotResult?>(snapshotCore(head1, listOf(pending1)))
            val port = InMemoryHistoryProjectionPort(storage, storage.head, publishedCore = coreFlow)
            val model = createAgentHistoryViewModel(AgentHistorySource(port), supervisorChildScope(), MutableStateFlow(true))
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                model.pendingTools.first { it.size == 1 }

                fun openGroup(w: HistoryItemWindow) = List(w.size) { w.peek(it) }
                    .filterIsInstance<WorkGroupHistoryItemViewModel>()
                    .single { it.state.value is WorkGroupHistoryItemState.Open }

                fun openNoteVm(w: HistoryItemWindow) =
                    assertIs<ProgressNoteHistoryItemViewModel>(w.itemForKey(HistoryRowKey(openNote.commitIndex, 0)))

                val w1 = model.historyItems.value
                val g1 = openGroup(w1)
                val g1State = assertIs<WorkGroupHistoryItemState.Open>(g1.state.value)
                assertEquals(193, g1State.committedWorkCount)
                assertEquals(1, g1State.pendingWorkCount)
                assertEquals(1, g1State.progressNoteCount)
                val n1 = openNoteVm(w1)
                val n1State = assertIs<Note.Open>(n1.state.value)
                assertEquals(3, n1State.committedWorkCount)
                assertEquals(1, n1State.pendingWorkCount)
                assertTrue(n1State.hasLiveTail)

                // Case A: publishedCore updates EARLY (pending cleared) while window is still at head1 -> NO flicker to 193 or 3!
                coreFlow.value = snapshotCore(TimelineHead(head1.revertClock, head1.headIndex + 1), emptyList())
                model.pendingTools.first { it.isEmpty() }
                val gEarlyState = assertIs<WorkGroupHistoryItemState.Open>(g1.state.value)
                assertEquals(193, gEarlyState.committedWorkCount)
                assertEquals(1, gEarlyState.pendingWorkCount)
                val nEarlyState = assertIs<Note.Open>(n1.state.value)
                assertEquals(3, nEarlyState.committedWorkCount)
                assertEquals(1, nEarlyState.pendingWorkCount)

                // Case B: publishedCore LAGS behind (still has pending1) while storage settles tool 194 and clears pending -> NO flicker to 195 or 5!
                coreFlow.value = snapshotCore(head1, listOf(pending1))
                model.pendingTools.first { it.size == 1 }
                val tool194Idx = storage.commit(listOf(work, Snapshot.PendingTools(emptyList())), ts(220))
                val head2 = storage.currentHead()
                val w2 = model.historyItems.first { it.size > 0 && it.keyAt(0) == HistoryRowKey(tool194Idx, 0) }
                assertEquals(1, model.pendingTools.value.size, "Core should still be stale with pending1.")
                val g2State = assertIs<WorkGroupHistoryItemState.Open>(openGroup(w2).state.value)
                assertEquals(194, g2State.committedWorkCount)
                assertEquals(0, g2State.pendingWorkCount)
                val n2State = assertIs<Note.Open>(openNoteVm(w2).state.value)
                assertEquals(4, n2State.committedWorkCount)
                assertEquals(0, n2State.pendingWorkCount)

                // Now core catches up to head2 -> counts remain 194 + 0 and 4 + 0.
                coreFlow.value = snapshotCore(head2, emptyList())
                model.pendingTools.first { it.isEmpty() }
                val g2CaughtUp = assertIs<WorkGroupHistoryItemState.Open>(openGroup(model.historyItems.value).state.value)
                assertEquals(194, g2CaughtUp.committedWorkCount)
                assertEquals(0, g2CaughtUp.pendingWorkCount)

                // Case C: hasNewer = true keeps same-head pendingWorkCount on both headings while setting hasLiveTail = false & liveTailState = Unowned.
                val pending2 = PendingAcpToolCall(toolCallId = "settle-2", title = "Lint")
                storage.commit(Snapshot.PendingTools(listOf(pending2)), ts(225))
                val head3 = storage.currentHead()
                coreFlow.value = snapshotCore(head3, listOf(pending2))
                openGroup(model.historyItems.value).state.first {
                    it is WorkGroupHistoryItemState.Open && it.pendingWorkCount == 1
                }
                val w3 = model.historyItems.value
                assertEquals(HistoryLiveTailState(visible = true, depth = 2), w3.liveTailState)
                assertTrue(assertIs<Note.Open>(openNoteVm(w3).state.value).hasLiveTail)

                model.setFollowsLatest(w3, false)
                storage.commit(work, ts(230))
                val wDetached = model.historyItems.first { it.hasNewer }
                assertEquals(HistoryLiveTailState.Unowned, wDetached.liveTailState)
                val gDetached = assertIs<WorkGroupHistoryItemState.Open>(openGroup(wDetached).state.value)
                assertEquals(194, gDetached.committedWorkCount)
                assertEquals(1, gDetached.pendingWorkCount)
                val nDetached = assertIs<Note.Open>(openNoteVm(wDetached).state.value)
                assertEquals(4, nDetached.committedWorkCount)
                assertEquals(1, nDetached.pendingWorkCount)
                assertFalse(nDetached.hasLiveTail, "Detached window with hasNewer=true must not claim live tail.")
            } finally {
                model.close()
            }
        }
    }

    test("pure progress-note open group preserves heading count and late old-generation window response is rejected on revert") {
        withTimeout(15.seconds) {
            val storage = HistoryTestBinding().storage
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("u0"))), ts(10))
            storage.appendMessageCommit("note-1", ts(12))
            storage.appendMessageCommit("note-2", ts(14))
            val note3 = storage.appendMessageCommit("note-3", ts(16))

            val olderStarted = CompletableDeferred<Unit>()
            val olderRelease = CompletableDeferred<Unit>()
            var gateNextOlder = false
            val port = object : HistoryProjectionPort by storage.projection {
                override suspend fun read(query: AgentHistoryQuery): AgentHistoryResult {
                    if (gateNextOlder && query is AgentHistoryQuery.Window && query.query is WindowQuery.Older) {
                        gateNextOlder = false
                        val staleResult = storage.projection.read(query)
                        olderStarted.complete(Unit)
                        olderRelease.await()
                        return staleResult
                    }
                    return storage.projection.read(query)
                }
            }
            val model = createAgentHistoryViewModel(AgentHistorySource(port), supervisorChildScope(), MutableStateFlow(false))
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                val w1 = model.historyItems.value
                val openGroup = List(w1.size) { w1.peek(it) }
                    .filterIsInstance<WorkGroupHistoryItemViewModel>()
                    .single { it.state.value is WorkGroupHistoryItemState.Open }
                val s1 = assertIs<WorkGroupHistoryItemState.Open>(openGroup.state.value)
                assertEquals(0, s1.committedWorkCount)
                assertEquals(0, s1.pendingWorkCount)
                assertEquals(3, s1.progressNoteCount)
                assertEquals(6.seconds, s1.elapsed)

                // Collapse & expand pure progress-note open group preserves count.
                openGroup.collapse()
                model.historyItems.first { !it.containsKey(HistoryRowKey(note3.commitIndex, 0)) }
                assertEquals(3, assertIs<WorkGroupHistoryItemState.Open>(openGroup.state.value).progressNoteCount)
                openGroup.expand()
                model.historyItems.first { it.containsKey(HistoryRowKey(note3.commitIndex, 0)) }

                // Seal with outer anchor -> zero-jump counts and elapsed.
                val sealIdx = storage.commit(AssistantMessage.Final(listOf(ContentItem.OutputText("sealed"))), ts(20))
                val sealedWin = model.historyItems.first { it.size > 0 && it.keyAt(0) == HistoryRowKey(sealIdx, 0) }
                val sealedGroup = assertIs<WorkGroupHistoryItemViewModel>(sealedWin.peek(1))
                assertEquals(0, sealedGroup.itemCount)
                assertEquals(3, sealedGroup.progressNoteCount)
                assertEquals(6.seconds, assertIs<WorkGroupHistoryItemState.Collapsed>(sealedGroup.state.value).elapsed)

                // Add > InitialLoadSize open tools so Older is available, then race an in-flight Older against a revert.
                for (i in 1..200) {
                    storage.commit(work, ts(30L + i))
                }
                val preRevertWin = model.historyItems.first { w ->
                    w.hasOlder && List(w.size) { w.peek(it) }
                        .filterIsInstance<WorkGroupHistoryItemViewModel>()
                        .any { (it.state.value as? WorkGroupHistoryItemState.Open)?.committedWorkCount == 200 }
                }
                val oldGen = preRevertWin.generation
                gateNextOlder = true
                model.setFollowsLatest(preRevertWin, false)
                val anchor = preRevertWin.peek(preRevertWin.size - HistoryPaging.PrefetchDistance / 2)
                model.reportViewport(preRevertWin, listOf(anchor))
                olderStarted.await()

                // Revert back to just 2 open tools after sealIdx (dropping 198 tools) and bump revertClock.
                storage.revert(sealIdx + 3)
                olderRelease.complete(Unit)

                val postRevertWin = model.historyItems.first { it.generation == oldGen + 1 && it.size > 0 }
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                val postOpenGroup = List(postRevertWin.size) { postRevertWin.peek(it) }
                    .filterIsInstance<WorkGroupHistoryItemViewModel>()
                    .single { it.state.value is WorkGroupHistoryItemState.Open }
                val postState = assertIs<WorkGroupHistoryItemState.Open>(postOpenGroup.state.value)
                assertEquals(2, postState.committedWorkCount)
                assertEquals(0, postState.pendingWorkCount)
                assertEquals(0, postState.progressNoteCount)
                assertEquals(12.seconds, postState.elapsed)
            } finally {
                olderRelease.complete(Unit)
                model.close()
            }
        }
    }

    test("streaming message-leading flows keep zero-work Leaf progress note as Leaf while leading status or work opens it") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("u0"))), ts(10))
            val leafNote = storage.appendMessageCommit("check only", ts(12))
            val head = storage.currentHead()
            val coreFlow = MutableStateFlow<AgentSnapshotResult?>(snapshotCore(head, emptyList()))

            val streamComment = TurnStream(RevertClock(0), TurnClock(1), "flow-comment", head.headIndex)
            val streamFinal = TurnStream(RevertClock(0), TurnClock(1), "flow-final", head.headIndex)
            val streamBoth = TurnStream(RevertClock(0), TurnClock(1), "flow-both", head.headIndex)
            val streamWork = TurnStream(RevertClock(0), TurnClock(1), "flow-work", head.headIndex)
            val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
            val streamingSource = HistoryStreamingSource(
                turnState = turnState,
                observe = { cursor ->
                    flow {
                        emit(StreamingContentFrame.Snapshot(cursor))
                        val deltas = when (cursor.flowId) {
                            streamComment.flowId -> listOf(
                                StreamingDelta.PartStarted(0u),
                                StreamingDelta.MessageDelta(0u, MessagePhase.Commentary, "progress reply"),
                            )
                            streamFinal.flowId -> listOf(
                                StreamingDelta.PartStarted(0u),
                                StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, "final reply"),
                            )
                            streamBoth.flowId -> listOf(
                                StreamingDelta.PartStarted(0u),
                                StreamingDelta.MessageDelta(0u, MessagePhase.Commentary, "step"),
                                StreamingDelta.PartEnded(0u),
                                StreamingDelta.PartStarted(1u),
                                StreamingDelta.MessageDelta(1u, MessagePhase.FinalAnswer, "done"),
                            )
                            streamWork.flowId -> listOf(
                                StreamingDelta.PartStarted(0u),
                                StreamingDelta.ReasoningDelta(0u, "leading thought"),
                            )
                            else -> emptyList()
                        }
                        if (deltas.isNotEmpty()) emit(StreamingContentFrame.Deltas(cursor, deltas))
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
                val noteVm = assertIs<ProgressNoteHistoryItemViewModel>(
                    model.historyItems.value.itemForKey(HistoryRowKey(leafNote.commitIndex, 0)),
                )
                assertIs<Note.Leaf>(noteVm.state.value)

                // Pure Commentary keeps Leaf.
                turnState.value = TurnState.Active(TurnLeaseId("l1"), TurnClock(1), TurnPhase.RequestLlm(streamComment))
                val cOut = assertIs<HistoryStreamingItem.Output>(
                    model.streamingItem.first { (it as? HistoryStreamingItem.Output)?.typed?.stream == streamComment },
                )
                assertFalse(cOut.hasLeadingOpenWork())
                assertIs<Note.Leaf>(noteVm.state.value)

                // Pure FinalAnswer keeps Leaf.
                turnState.value = TurnState.Active(TurnLeaseId("l1"), TurnClock(1), TurnPhase.RequestLlm(streamFinal))
                val fOut = assertIs<HistoryStreamingItem.Output>(
                    model.streamingItem.first { (it as? HistoryStreamingItem.Output)?.typed?.stream == streamFinal },
                )
                assertFalse(fOut.hasLeadingOpenWork())
                assertIs<Note.Leaf>(noteVm.state.value)

                // Commentary -> FinalAnswer keeps Leaf.
                turnState.value = TurnState.Active(TurnLeaseId("l1"), TurnClock(1), TurnPhase.RequestLlm(streamBoth))
                val bOut = assertIs<HistoryStreamingItem.Output>(
                    model.streamingItem.first { (it as? HistoryStreamingItem.Output)?.typed?.stream == streamBoth },
                )
                assertFalse(bOut.hasLeadingOpenWork())
                assertIs<Note.Leaf>(noteVm.state.value)

                // Leading Reasoning opens the Leaf note via hasLiveTail = true.
                turnState.value = TurnState.Active(TurnLeaseId("l1"), TurnClock(1), TurnPhase.RequestLlm(streamWork))
                val wOut = assertIs<HistoryStreamingItem.Output>(
                    model.streamingItem.first { (it as? HistoryStreamingItem.Output)?.typed?.stream == streamWork },
                )
                assertTrue(wOut.hasLeadingOpenWork())
                val opened = assertIs<Note.Open>(noteVm.state.first { it is Note.Open })
                assertTrue(opened.hasLiveTail)
                assertEquals(0, opened.committedWorkCount)
                assertEquals(0, opened.pendingWorkCount)
            } finally {
                streamSubscriber.cancel()
                model.close()
            }
        }
    }

    test("multi-segment streaming preserves collapse isolation, deduplicates replayed offsets, clears on commit, and matches committed group ordering") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            fun reasoning(text: String) = StableReasoning(
                ResponseItem.Reasoning(summary = listOf(ReasoningItemReasoningSummary.SummaryText(text))),
            )

            val userIdx = storage.commit(StableUserMessage(listOf(ContentItem.InputText("u1"))), ts(10))
            val leadWorkIdx = storage.commit(work, ts(11))
            val note = storage.appendMessageCommit("phase 1", ts(12))
            val head = storage.currentHead()
            val coreFlow = MutableStateFlow<AgentSnapshotResult?>(snapshotCore(head, emptyList()))

            val stream1 = TurnStream(RevertClock(0), TurnClock(1), "flow-multi", head.headIndex)
            val turnState = MutableStateFlow<TurnState>(
                TurnState.Active(TurnLeaseId("lease-m"), TurnClock(1), TurnPhase.RequestLlm(stream1)),
            )
            val batches = MutableSharedFlow<Pair<ULong, List<StreamingDelta>>>(extraBufferCapacity = 16)
            val subscribed = CompletableDeferred<Unit>()
            val streamingSource = HistoryStreamingSource(
                turnState = turnState,
                observe = { cursor ->
                    flow {
                        emit(StreamingContentFrame.Snapshot(cursor))
                        subscribed.complete(Unit)
                        batches.collect { (offset, deltas) ->
                            emit(StreamingContentFrame.Deltas(cursor.copy(offset = offset), deltas))
                        }
                    }
                },
            )
            val port = InMemoryHistoryProjectionPort(storage, storage.head, publishedCore = coreFlow)
            val scope = supervisorChildScope()
            val model = createAgentHistoryViewModel(AgentHistorySource(port, streamingSource), scope, MutableStateFlow(true))
            val streamSubscriber = scope.launch { model.streamingItem.collect {} }
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                subscribed.await()
                val gen = model.historyItems.value.generation
                val collapsedFlow = assertNotNull(model.collapsedStreamingWorkGroups)
                assertTrue(collapsedFlow.value.isEmpty())

                // Emit Reasoning 1 (offsets 0..2), then replay offset 1 (duplicate dedup) + Commentary (offsets 3..5) + Reasoning 2 (offsets 6..8).
                batches.tryEmit(
                    0uL to listOf(
                        StreamingDelta.PartStarted(0u),
                        StreamingDelta.ReasoningDelta(0u, "R1"),
                        StreamingDelta.PartEnded(0u),
                    ),
                )
                model.streamingItem.first {
                    (it as? HistoryStreamingItem.Output)?.typed?.parts?.size == 1
                }
                val openNote = assertIs<ProgressNoteHistoryItemViewModel>(
                    model.historyItems.value.itemForKey(HistoryRowKey(note.commitIndex, 0)),
                )
                assertTrue(assertIs<Note.Open>(openNote.state.first { it is Note.Open }).hasLiveTail)

                // Leading work belongs to committed open group (liveTailDepth = 2), so standalone collapse for null is rejected.
                val leadingKey = HistoryStreamingWorkGroupKey(gen, stream1, afterMessagePartIndex = null)
                model.setStreamingWorkGroupCollapsed(leadingKey, collapsed = true)
                assertTrue(collapsedFlow.value.isEmpty())

                // Replay duplicate offset 1 alongside new Commentary & Reasoning 2 deltas.
                batches.tryEmit(
                    1uL to listOf(
                        StreamingDelta.ReasoningDelta(0u, "R1"),
                        StreamingDelta.PartEnded(0u),
                        StreamingDelta.PartStarted(1u),
                        StreamingDelta.MessageDelta(1u, MessagePhase.Commentary, "Mid update"),
                        StreamingDelta.PartEnded(1u),
                        StreamingDelta.PartStarted(2u),
                        StreamingDelta.ReasoningDelta(2u, "R2"),
                        StreamingDelta.PartEnded(2u),
                    ),
                )
                val out3 = assertIs<HistoryStreamingItem.Output>(
                    model.streamingItem.first {
                        (it as? HistoryStreamingItem.Output)?.typed?.parts?.size == 3
                    },
                )
                assertEquals(
                    listOf(
                        HistoryStreamingSegment.Work(listOf(HistoryStreamingPart.Reasoning(0u, "R1")), afterMessagePartIndex = null),
                        HistoryStreamingSegment.Message(HistoryStreamingPart.Message(1u, MessagePhase.Commentary, "Mid update"), showHeading = true),
                        HistoryStreamingSegment.Work(listOf(HistoryStreamingPart.Reasoning(2u, "R2")), afterMessagePartIndex = 1u),
                    ),
                    out3.projectSegments(),
                )

                // Collapse open ProgressNote -> hides leading tail (depth 2); collapse standalone Reasoning 2 independently.
                openNote.toggle()
                val noteCollapsedWindow = model.historyItems.first { !it.liveTailState.visible }
                assertEquals(HistoryLiveTailState(visible = false, depth = 2), noteCollapsedWindow.liveTailState)

                val keyR2 = HistoryStreamingWorkGroupKey(gen, stream1, afterMessagePartIndex = 1u)
                model.setStreamingWorkGroupCollapsed(keyR2, collapsed = true)
                assertEquals(setOf(keyR2), collapsedFlow.value)

                // Streaming Final in the same stream preserves manual collapse of Reasoning 2 and leaves TurnState untouched.
                batches.tryEmit(
                    9uL to listOf(
                        StreamingDelta.PartStarted(3u),
                        StreamingDelta.MessageDelta(3u, MessagePhase.FinalAnswer, "Final answer"),
                        StreamingDelta.PartEnded(3u),
                    ),
                )
                val out4 = assertIs<HistoryStreamingItem.Output>(
                    model.streamingItem.first {
                        (it as? HistoryStreamingItem.Output)?.typed?.parts?.size == 4
                    },
                )
                assertEquals(4, out4.projectSegments().size)
                assertEquals(setOf(keyR2), collapsedFlow.value)
                assertIs<TurnState.Active>(turnState.value)

                // Commit the exact same 4 parts in one commit -> clears streaming & collapse state, and matches committed grouping (#3955).
                val commitIdx = storage.commit(
                    listOf(
                        reasoning("R1"),
                        AssistantMessage.Commentary(listOf(ContentItem.OutputText("Mid update"))),
                        reasoning("R2"),
                        AssistantMessage.Final(listOf(ContentItem.OutputText("Final answer"))),
                    ),
                    ts(20),
                )
                val committedWindow = model.historyItems.first { it.containsKey(HistoryRowKey(commitIdx, 3)) }
                assertEquals(null, model.streamingItem.first { it == null })
                assertTrue(collapsedFlow.value.isEmpty())
                assertEquals(
                    listOf(
                        HistoryRowKey(commitIdx, 3),
                        HistoryRowKey.sealedWorkGroup(HistoryPosition(commitIdx, 3)),
                        HistoryRowKey(commitIdx, 1),
                        HistoryRowKey.sealedWorkGroup(HistoryPosition(commitIdx, 1)),
                        HistoryRowKey(userIdx, 0),
                    ),
                    committedWindow.keys(),
                )
                // Final's sealed work group contains ONLY Reasoning 2; Commentary's group contains leadWork + note + Reasoning 1.
                val finalWorkGroup = assertIs<WorkGroupHistoryItemViewModel>(committedWindow.peek(1))
                assertEquals(PositionSpan(HistoryPosition(commitIdx, 2), HistoryPosition(commitIdx, 2)), finalWorkGroup.positionRange)
                assertEquals(1, finalWorkGroup.itemCount)
                finalWorkGroup.expand()
                val expandedFinalGroup = model.historyItems.first { it.containsKey(HistoryRowKey(commitIdx, 2)) }
                assertEquals(
                    "R2",
                    assertIs<ReasoningHistoryItemViewModel>(expandedFinalGroup.itemForKey(HistoryRowKey(commitIdx, 2))).summary,
                )

                val commentaryWorkGroup = assertIs<WorkGroupHistoryItemViewModel>(
                    expandedFinalGroup.itemForKey(HistoryRowKey.sealedWorkGroup(HistoryPosition(commitIdx, 1))),
                )
                assertEquals(PositionSpan(HistoryPosition(leadWorkIdx, 0), HistoryPosition(commitIdx, 0)), commentaryWorkGroup.positionRange)
                assertEquals(2, commentaryWorkGroup.itemCount)
                assertEquals(1, commentaryWorkGroup.progressNoteCount)
                commentaryWorkGroup.expand()
                val expandedCommentaryGroup = model.historyItems.first { it.containsKey(HistoryRowKey(note.commitIndex, 0)) }
                val sealedNote = assertIs<ProgressNoteHistoryItemViewModel>(
                    expandedCommentaryGroup.itemForKey(HistoryRowKey(note.commitIndex, 0)),
                )
                sealedNote.toggle()
                val expandedSealedNote = model.historyItems.first { it.containsKey(HistoryRowKey(commitIdx, 0)) }
                assertEquals(
                    "R1",
                    assertIs<ReasoningHistoryItemViewModel>(expandedSealedNote.itemForKey(HistoryRowKey(commitIdx, 0))).summary,
                )
            } finally {
                streamSubscriber.cancel()
                model.close()
            }
        }
    }

    test("unowned leading and post-message streaming work groups collapse independently and clear on stream switch, end, and revert") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            val userIdx = storage.commit(StableUserMessage(listOf(ContentItem.InputText("u1"))), ts(10))
            val head = storage.currentHead()
            val coreFlow = MutableStateFlow<AgentSnapshotResult?>(snapshotCore(head, emptyList()))

            val stream1 = TurnStream(RevertClock(0), TurnClock(1), "flow-s1", head.headIndex)
            val stream2 = TurnStream(RevertClock(0), TurnClock(1), "flow-s2", head.headIndex)
            val stream3 = TurnStream(RevertClock(0), TurnClock(2), "flow-s3", head.headIndex)
            val turnState = MutableStateFlow<TurnState>(
                TurnState.Active(TurnLeaseId("l1"), TurnClock(1), TurnPhase.RequestLlm(stream1)),
            )
            val streamingSource = HistoryStreamingSource(
                turnState = turnState,
                observe = { cursor ->
                    flow {
                        emit(StreamingContentFrame.Snapshot(cursor))
                        val deltas = when (cursor.flowId) {
                            stream1.flowId -> listOf(
                                StreamingDelta.PartStarted(0u),
                                StreamingDelta.ReasoningDelta(0u, "R1"),
                                StreamingDelta.PartEnded(0u),
                                StreamingDelta.PartStarted(1u),
                                StreamingDelta.MessageDelta(1u, MessagePhase.Commentary, "C1"),
                                StreamingDelta.PartEnded(1u),
                                StreamingDelta.PartStarted(2u),
                                StreamingDelta.ReasoningDelta(2u, "R2"),
                                StreamingDelta.PartEnded(2u),
                                StreamingDelta.PartStarted(3u),
                                StreamingDelta.MessageDelta(3u, MessagePhase.FinalAnswer, "F1"),
                            )
                            stream2.flowId, stream3.flowId -> listOf(
                                StreamingDelta.PartStarted(0u),
                                StreamingDelta.ReasoningDelta(0u, "Next R"),
                            )
                            else -> emptyList()
                        }
                        if (deltas.isNotEmpty()) emit(StreamingContentFrame.Deltas(cursor, deltas))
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
                assertEquals(HistoryLiveTailState.Unowned, model.historyItems.value.liveTailState)
                model.streamingItem.first { (it as? HistoryStreamingItem.Output)?.typed?.stream == stream1 }

                val gen0 = model.historyItems.value.generation
                val collapsed = assertNotNull(model.collapsedStreamingWorkGroups)
                val keyLeading = HistoryStreamingWorkGroupKey(gen0, stream1, afterMessagePartIndex = null)
                val keyAfterC1 = HistoryStreamingWorkGroupKey(gen0, stream1, afterMessagePartIndex = 1u)

                // Both standalone segments toggle independently without affecting each other.
                model.setStreamingWorkGroupCollapsed(keyLeading, collapsed = true)
                assertEquals(setOf(keyLeading), collapsed.value)
                model.setStreamingWorkGroupCollapsed(keyAfterC1, collapsed = true)
                assertEquals(setOf(keyLeading, keyAfterC1), collapsed.value)
                model.setStreamingWorkGroupCollapsed(keyLeading, collapsed = false)
                assertEquals(setOf(keyAfterC1), collapsed.value)

                // Switching stream clears old collapse state immediately and rejects stale-stream toggles.
                turnState.value = TurnState.Active(TurnLeaseId("l1"), TurnClock(1), TurnPhase.RequestLlm(stream2))
                model.streamingItem.first { (it as? HistoryStreamingItem.Output)?.typed?.stream == stream2 }
                assertTrue(collapsed.value.isEmpty())
                model.setStreamingWorkGroupCollapsed(keyAfterC1, collapsed = true)
                assertTrue(collapsed.value.isEmpty())

                // Collapsing stream2 then ending stream clears collapse state immediately.
                val keyS2 = HistoryStreamingWorkGroupKey(gen0, stream2, afterMessagePartIndex = null)
                model.setStreamingWorkGroupCollapsed(keyS2, collapsed = true)
                assertEquals(setOf(keyS2), collapsed.value)
                turnState.value = TurnState.NotActive
                model.streamingItem.first { it == null }
                assertTrue(collapsed.value.isEmpty())

                // Collapsing stream3 then reverting bumps generation, clears collapse state, and rejects old-generation toggles.
                turnState.value = TurnState.Active(TurnLeaseId("l2"), TurnClock(2), TurnPhase.RequestLlm(stream3))
                model.streamingItem.first { (it as? HistoryStreamingItem.Output)?.typed?.stream == stream3 }
                val keyS3 = HistoryStreamingWorkGroupKey(gen0, stream3, afterMessagePartIndex = null)
                model.setStreamingWorkGroupCollapsed(keyS3, collapsed = true)
                assertEquals(setOf(keyS3), collapsed.value)

                storage.revert(userIdx)
                model.historyItems.first { it.generation == gen0 + 1 }
                assertTrue(collapsed.value.isEmpty())
                model.setStreamingWorkGroupCollapsed(keyS3, collapsed = true)
                assertTrue(collapsed.value.isEmpty())
            } finally {
                streamSubscriber.cancel()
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
