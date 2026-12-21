package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.remember
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryLiveTailState
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.HistoryStreamingWorkGroupKey
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState as Note
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.PlanItemArg
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

val mosaicStreamingSegmentationTest by testSuite {
    val events = MutableSharedFlow<AgentStreamEvent>()

    fun streamOf(flowId: String) = TurnStream(RevertClock(0), TurnClock(1), flowId, 10L)

    fun outputOf(stream: TurnStream, vararg parts: HistoryStreamingPart): HistoryStreamingItem.Output =
        HistoryStreamingItem.Output(
            kind = when (parts.lastOrNull()) {
                is HistoryStreamingPart.Message -> HistoryStreamingKind.Message
                is HistoryStreamingPart.Reasoning -> HistoryStreamingKind.Reasoning
                is HistoryStreamingPart.ToolCall -> HistoryStreamingKind.ToolCall
                null -> HistoryStreamingKind.Unknown
            },
            events = events,
            typed = HistoryStreamingOutput(stream, parts.toList()),
        )

    test("open work group and progress note nest leading reasoning at depth 2 while keeping Commentary, standalone work group, Final, and viewport prefix aligned") {
        val stream = streamOf("tui-multi")
        val note = tuiStreamingNote(2L, "Step 1", Note.Open(expanded = true, hasLiveTail = true))
        val openGroup = tuiStreamingWorkGroup(
            itemCount = 0,
            progressNoteCount = 1,
            state = WorkGroupHistoryItemState.Open(expanded = true, progressNoteCount = 1, elapsed = 1.seconds),
        )
        val baseWindow = TuiStreamingWindow(
            items = listOf(note, openGroup),
            keys = listOf(HistoryRowKey(2L, 0), HistoryRowKey.openWorkGroup(HistoryPosition(1L, 0))),
            depths = listOf(1, 0),
            liveTailState = HistoryLiveTailState(visible = true, depth = 2),
        )
        val model = TuiStreamingHistoryModel(baseWindow)
        model.streamingItem.value = outputOf(
            stream,
            HistoryStreamingPart.Reasoning(0u, "Leading R1"),
            HistoryStreamingPart.Message(1u, MessagePhase.Commentary, "Mid Commentary"),
            HistoryStreamingPart.Reasoning(2u, "Standalone R2"),
            HistoryStreamingPart.Message(3u, MessagePhase.FinalAnswer, "Final Output"),
        )

        runMosaicTest {
            val expandedText = setContentAndSnapshot {
                val viewState = remember { AgentHistoryViewState() }
                val renderer = remember(viewState) { MosaicHistoryListRenderer(viewState, null) }
                Box(Modifier.width(80).height(24)) {
                    AgentHistoryContent(model, renderer)
                }
            }
            val lines1 = expandedText.lines().filter(String::isNotBlank)
            val groupIdx = lines1.indexOfFirst { "v 1 commit" in it }
            val noteIdx = lines1.indexOfFirst { "│ v Step 1" in it }
            val r1Idx = lines1.indexOfFirst { "│ │ Leading R1" in it }
            val c1Idx = lines1.indexOfFirst { it.trim() == "Mid Commentary" }
            val r2HeadingIdx = lines1.indexOfFirst { it.trim() == "v 1 tool" }
            val r2Idx = lines1.indexOfFirst { "│ Standalone R2" in it }
            val f1Idx = lines1.indexOfFirst { it.trim() == "Final Output" }

            assertTrue(groupIdx >= 0 && noteIdx > groupIdx, expandedText)
            assertTrue(r1Idx > noteIdx, expandedText)
            assertTrue(c1Idx > r1Idx, expandedText)
            assertTrue(r2HeadingIdx > c1Idx, expandedText)
            assertTrue(r2Idx > r2HeadingIdx, expandedText)
            assertTrue(f1Idx > r2Idx, expandedText)
            assertFalse(lines1[c1Idx].startsWith("│"), lines1[c1Idx])
            assertFalse(lines1[r2HeadingIdx].startsWith("│"), lines1[r2HeadingIdx])
            assertFalse(lines1[f1Idx].startsWith("│"), lines1[f1Idx])
            val viewport1 = withTimeout(5.seconds) { model.reportedViewport.first { it.isNotEmpty() } }
            assertEquals(listOf(openGroup, note), viewport1)

            // Collapse open ProgressNote -> hides leading R1; Commentary, standalone group, R2, and Final stay visible.
            model.reportedViewport.value = emptyList()
            model.historyItems.value = baseWindow.copyWith(liveTailState = HistoryLiveTailState(visible = false, depth = 2))
            val noteCollapsedText = withTimeout(5.seconds) {
                var snapshot = awaitSnapshot()
                while ("Leading R1" in snapshot) {
                    snapshot = awaitSnapshot()
                }
                snapshot
            }
            assertFalse("Leading R1" in noteCollapsedText, noteCollapsedText)
            assertContains(noteCollapsedText, "Mid Commentary")
            assertContains(noteCollapsedText, "v 1 tool")
            assertContains(noteCollapsedText, "│ Standalone R2")
            assertContains(noteCollapsedText, "Final Output")
            val viewport2 = withTimeout(5.seconds) { model.reportedViewport.first { it.isNotEmpty() } }
            assertEquals(listOf(openGroup, note), viewport2)

            // Collapse standalone streaming work group -> toggles v 1 tool to > 1 tool, hides R2 only, preserves viewport prefix mapping.
            model.reportedViewport.value = emptyList()
            val keyR2 = HistoryStreamingWorkGroupKey(1L, stream, afterMessagePartIndex = 1u)
            model.setStreamingWorkGroupCollapsed(keyR2, collapsed = true)
            val standaloneCollapsedText = withTimeout(5.seconds) {
                var snapshot = awaitSnapshot()
                while ("> 1 tool" !in snapshot) {
                    snapshot = awaitSnapshot()
                }
                snapshot
            }
            assertContains(standaloneCollapsedText, "> 1 tool")
            assertFalse("Standalone R2" in standaloneCollapsedText, standaloneCollapsedText)
            assertContains(standaloneCollapsedText, "Mid Commentary")
            assertContains(standaloneCollapsedText, "Final Output")
            val viewport3 = withTimeout(5.seconds) { model.reportedViewport.first { it.isNotEmpty() } }
            assertEquals(listOf(openGroup, note), viewport3)
        }
    }

    test("collapsed open work group hides leading reasoning in Reasoning -> Final reverse case while keeping Final at top level") {
        val stream = streamOf("tui-reverse")
        val openGroup = tuiStreamingWorkGroup(
            itemCount = 1,
            progressNoteCount = 0,
            state = WorkGroupHistoryItemState.Open(expanded = false, committedWorkCount = 1, elapsed = 1.seconds),
        )
        val window = TuiStreamingWindow(
            items = listOf(openGroup),
            keys = listOf(HistoryRowKey.openWorkGroup(HistoryPosition(1L, 0))),
            depths = listOf(0),
            liveTailState = HistoryLiveTailState(visible = false, depth = 1),
        )
        val model = TuiStreamingHistoryModel(window)
        model.streamingItem.value = outputOf(
            stream,
            HistoryStreamingPart.Reasoning(0u, "Hidden prior reasoning"),
            HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, "Top level final"),
        )

        runMosaicTest {
            val text = setContentAndSnapshot {
                val viewState = remember { AgentHistoryViewState() }
                val renderer = remember(viewState) { MosaicHistoryListRenderer(viewState, null) }
                Box(Modifier.width(80).height(12)) {
                    AgentHistoryContent(model, renderer)
                }
            }
            assertFalse("Hidden prior reasoning" in text, text)
            val finalLine = text.lines().single { "Top level final" in it }
            assertFalse(finalLine.startsWith("│"), finalLine)
        }
    }

    test("unowned stream renders Started without group heading, isolates independent streaming work groups, and hides streaming when hasNewer is true") {
        val stream = streamOf("tui-unowned")
        val model = TuiStreamingHistoryModel(TuiStreamingWindow(emptyList(), emptyList(), emptyList()))
        model.streamingItem.value = HistoryStreamingItem.Started

        runMosaicTest {
            val startedText = setContentAndSnapshot {
                val viewState = remember { AgentHistoryViewState() }
                val renderer = remember(viewState) { MosaicHistoryListRenderer(viewState, null) }
                Box(Modifier.width(80).height(24)) {
                    AgentHistoryContent(model, renderer)
                }
            }
            assertContains(startedText, "Starting response")
            assertFalse("v 1 tool" in startedText || "> 1 tool" in startedText, startedText)

            model.streamingItem.value = outputOf(
                stream,
                HistoryStreamingPart.Reasoning(0u, "Lead R1"),
                HistoryStreamingPart.Message(1u, MessagePhase.Commentary, "Comment C1"),
                HistoryStreamingPart.Reasoning(2u, "Post R2"),
                HistoryStreamingPart.Message(3u, MessagePhase.FinalAnswer, "Answer F1"),
            )
            val bothExpanded = awaitSnapshot()
            assertEquals(2, bothExpanded.lines().count { it.trim() == "v 1 tool" }, bothExpanded)
            assertContains(bothExpanded, "│ Lead R1")
            assertContains(bothExpanded, "│ Post R2")

            // Collapse only the first standalone work group.
            model.setStreamingWorkGroupCollapsed(HistoryStreamingWorkGroupKey(1L, stream, afterMessagePartIndex = null), collapsed = true)
            val firstCollapsed = awaitSnapshot()
            assertFalse("Lead R1" in firstCollapsed, firstCollapsed)
            assertContains(firstCollapsed, "> 1 tool")
            assertContains(firstCollapsed, "v 1 tool")
            assertContains(firstCollapsed, "Comment C1")
            assertContains(firstCollapsed, "│ Post R2")
            assertContains(firstCollapsed, "Answer F1")

            // Detached window (hasNewer = true) hides all streaming rows and headings.
            model.historyItems.value = TuiStreamingWindow(emptyList(), emptyList(), emptyList(), hasNewer = true)
            val detachedText = awaitSnapshot()
            assertFalse("Comment C1" in detachedText || "Answer F1" in detachedText || "1 tool" in detachedText, detachedText)
        }
    }
}

private fun tuiStreamingNote(
    commitIndex: Long,
    message: String,
    state: Note,
): ProgressNoteHistoryItemViewModel = object : ProgressNoteHistoryItemViewModel {
    override val commitIndex = commitIndex
    override val message = message
    override val todo: List<PlanItemArg>? = null
    override val workItemCount = 0
    override val elapsed = Duration.ZERO
    override val state = MutableStateFlow(state)
    override fun toggle() = Unit
}

private fun tuiStreamingWorkGroup(
    itemCount: Int,
    progressNoteCount: Int,
    state: WorkGroupHistoryItemState,
): WorkGroupHistoryItemViewModel = object : WorkGroupHistoryItemViewModel {
    override val indexRange = 1L..2L
    override val itemCount = itemCount
    override val progressNoteCount = progressNoteCount
    override val state = MutableStateFlow(state)
    override fun expand() = Unit
    override fun collapse() = Unit
}

private class TuiStreamingWindow(
    private val items: List<HistoryItemViewModel>,
    private val keys: List<HistoryRowKey>,
    private val depths: List<Int>,
    override val liveTailState: HistoryLiveTailState = HistoryLiveTailState.Unowned,
    override val hasNewer: Boolean = false,
) : HistoryItemWindow {
    override val generation: Long = 1L
    override val size: Int = items.size
    override val hasOlder: Boolean = false
    override val projectsExpandedChildren: Boolean = true
    override fun peek(index: Int): HistoryItemViewModel = items[index]
    override fun keyAt(index: Int): Any = keys[index]
    override fun nestingDepthAt(index: Int): Int = depths[index]
    override fun get(index: Int): HistoryItemViewModel = items[index]

    fun copyWith(
        liveTailState: HistoryLiveTailState = this.liveTailState,
        hasNewer: Boolean = this.hasNewer,
    ): TuiStreamingWindow = TuiStreamingWindow(items, keys, depths, liveTailState, hasNewer)
}

private class TuiStreamingHistoryModel(window: HistoryItemWindow) : AgentHistoryViewModel {
    override val historyItems = MutableStateFlow(window)
    override val loadState = MutableStateFlow<AgentHistoryLoadState>(AgentHistoryLoadState.Ready)
    override val pendingTools = MutableStateFlow<List<PendingRecord>>(emptyList())
    override val streamingItem = MutableStateFlow<HistoryStreamingItem?>(null)
    override val collapsedStreamingWorkGroups = MutableStateFlow<Set<HistoryStreamingWorkGroupKey>>(emptySet())
    override val activeTurnDuration = MutableStateFlow<Duration?>(null)
    override val followsLatest = MutableStateFlow(true)
    override val pendingScrollEffect = MutableStateFlow<HistoryScrollEffect?>(null)
    val reportedViewport = MutableStateFlow<List<HistoryItemViewModel>>(emptyList())

    override fun setStreamingWorkGroupCollapsed(key: HistoryStreamingWorkGroupKey, collapsed: Boolean) {
        collapsedStreamingWorkGroups.update { current -> if (collapsed) current + key else current - key }
    }

    override fun reportViewport(window: HistoryItemWindow, visibleItems: List<HistoryItemViewModel>) {
        reportedViewport.value = visibleItems
    }

    override fun setFollowsLatest(window: HistoryItemWindow, followsLatest: Boolean) {
        this.followsLatest.value = followsLatest
    }

    override fun acknowledgeScrollEffect(effect: HistoryScrollEffect) = Unit
    override fun contains(generation: Long, storageIndex: Long): Boolean = true
    override fun requestScrollToLatest() = Unit
    override fun requestScrollToStorageIndex(storageIndex: Long) = Unit
    override fun close() = Unit
}
