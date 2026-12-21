@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.PositionSpan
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
import io.github.stream29.kodex.cli.history.AgentHistoryContent
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.PlanItemArg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.coroutines.resume
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

val historyStreamingSegmentationTest by testSuite {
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

    test("open group and progress note nest leading reasoning at depth 2 while keeping Commentary, standalone work, Final, and viewport prefix aligned") {
        val stream = streamOf("web-multi")
        val note = streamingTestNote(commitIndex = 2L, message = "Phase 1", state = Note.Open(expanded = true, hasLiveTail = true))
        val openGroup = streamingTestWorkGroup(
            itemCount = 0,
            progressNoteCount = 1,
            state = WorkGroupHistoryItemState.Open(expanded = true, progressNoteCount = 1, elapsed = 1.seconds),
        )
        val initialWindow = StreamingTestWindow(
            items = listOf(note, openGroup),
            keys = listOf(HistoryRowKey(2L, 0), HistoryRowKey.openWorkGroup(HistoryPosition(1L, 0))),
            depths = listOf(1, 0),
            liveTailState = HistoryLiveTailState(visible = true, depth = 2),
        )
        val model = StreamingTestHistoryModel(initialWindow)
        model.streamingItem.value = outputOf(
            stream,
            HistoryStreamingPart.Reasoning(0u, "Leading thought one"),
            HistoryStreamingPart.Message(1u, MessagePhase.Commentary, "Commentary update"),
            HistoryStreamingPart.Reasoning(2u, "Post commentary thought"),
            HistoryStreamingPart.Message(3u, MessagePhase.FinalAnswer, "Final reply text"),
        )
        val viewState = ComposeHistoryViewState()

        runWebScene(height = 960, content = {
            AgentHistoryContent(model, rememberComposeHistoryListRenderer(viewState))
        }) { render ->
            val nodes1 = render()
            val texts1 = nodes1.textBoundsEntries()
            fun boundsContaining(needle: String): Rect =
                texts1.single { needle in it.first }.second

            val groupBounds = boundsContaining("1 commit")
            val noteBounds = boundsContaining("Phase 1")
            val r1Bounds = boundsContaining("Leading thought one")
            val c1Bounds = boundsContaining("Commentary update")
            val r2HeadingBounds = boundsContaining("1 tool")
            val r2Bounds = boundsContaining("Post commentary thought")
            val f1Bounds = boundsContaining("Final reply text")

            // Exact top-to-bottom visual order in reverseLayout = true.
            assertTrue(groupBounds.bottom <= noteBounds.top, "Open group should be above note: $groupBounds vs $noteBounds")
            assertTrue(noteBounds.bottom <= r1Bounds.top, "Open note should be above leading reasoning: $noteBounds vs $r1Bounds")
            assertTrue(r1Bounds.bottom <= c1Bounds.top, "Leading reasoning should be above Commentary: $r1Bounds vs $c1Bounds")
            assertTrue(c1Bounds.bottom <= r2HeadingBounds.top, "Commentary should be above standalone work heading: $c1Bounds vs $r2HeadingBounds")
            assertTrue(r2HeadingBounds.bottom <= r2Bounds.top, "Standalone work heading should be above R2: $r2HeadingBounds vs $r2Bounds")
            assertTrue(r2Bounds.bottom <= f1Bounds.top, "R2 should be above Final: $r2Bounds vs $f1Bounds")

            // Exact nesting depths: depth 0 < depth 1 < depth 2.
            assertEquals(24f, groupBounds.left)
            assertEquals(24f, r2HeadingBounds.left)
            assertEquals(8f, c1Bounds.left)
            assertEquals(8f, f1Bounds.left)
            assertTrue(r1Bounds.left > r2Bounds.left, "Depth-2 leading reasoning must be indented deeper than depth-1 standalone work: ${r1Bounds.left} vs ${r2Bounds.left}")
            assertTrue(r2Bounds.left > c1Bounds.left, "Depth-1 standalone work must be indented deeper than depth-0 message: ${r2Bounds.left} vs ${c1Bounds.left}")
            assertEquals(listOf(note, openGroup), model.lastReportedViewport)
            assertEquals(0, viewState.list.firstVisibleItemIndex)

            // Collapse open ProgressNote -> hides leading R1 only; Commentary, standalone group, R2, and Final stay visible.
            model.historyItems.value = initialWindow.copyWith(
                liveTailState = HistoryLiveTailState(visible = false, depth = 2),
            )
            val nodes2 = render()
            val texts2 = nodes2.textBoundsEntries()
            assertFalse(texts2.any { "Leading thought one" in it.first }, texts2.toString())
            assertTrue(texts2.any { "Commentary update" in it.first }, texts2.toString())
            assertTrue(texts2.any { "1 tool" == it.first }, texts2.toString())
            assertTrue(texts2.any { "Post commentary thought" in it.first }, texts2.toString())
            assertTrue(texts2.any { "Final reply text" in it.first }, texts2.toString())
            assertEquals(listOf(note, openGroup), model.lastReportedViewport)

            // Click standalone streaming work group heading -> collapses ONLY R2, keeps Commentary & Final visible, and keeps prefix/viewport aligned.
            val standaloneHeadingNode = nodes2.single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History group: 1 tool") == true
            }
            assertEquals("Expanded", standaloneHeadingNode.config.getOrNull(SemanticsProperties.StateDescription))
            assertTrue(standaloneHeadingNode.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
            val expectedKey = HistoryStreamingWorkGroupKey(1L, stream, afterMessagePartIndex = 1u)
            assertEquals(setOf(expectedKey), model.collapsedStreamingWorkGroups.value)

            val nodes3 = render()
            val texts3 = nodes3.textBoundsEntries()
            assertFalse(texts3.any { "Post commentary thought" in it.first }, texts3.toString())
            assertTrue(texts3.any { "Commentary update" in it.first }, texts3.toString())
            assertTrue(texts3.any { "Final reply text" in it.first }, texts3.toString())
            val collapsedHeadingNode = nodes3.single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History group: 1 tool") == true
            }
            assertEquals("Collapsed", collapsedHeadingNode.config.getOrNull(SemanticsProperties.StateDescription))
            assertEquals(listOf(note, openGroup), model.lastReportedViewport)
            assertEquals(0, viewState.list.firstVisibleItemIndex)
        }
    }

    test("collapsed open work group hides leading reasoning in Reasoning -> Final reverse case while keeping Final at depth 0") {
        val stream = streamOf("web-reverse")
        val openGroup = streamingTestWorkGroup(
            itemCount = 1,
            progressNoteCount = 0,
            state = WorkGroupHistoryItemState.Open(expanded = false, committedWorkCount = 1, elapsed = 1.seconds),
        )
        val window = StreamingTestWindow(
            items = listOf(openGroup),
            keys = listOf(HistoryRowKey.openWorkGroup(HistoryPosition(1L, 0))),
            depths = listOf(0),
            liveTailState = HistoryLiveTailState(visible = false, depth = 1),
        )
        val model = StreamingTestHistoryModel(window)
        model.streamingItem.value = outputOf(
            stream,
            HistoryStreamingPart.Reasoning(0u, "Hidden prior reasoning"),
            HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, "Visible final answer"),
        )
        val viewState = ComposeHistoryViewState()

        runWebScene(height = 480, content = {
            AgentHistoryContent(model, rememberComposeHistoryListRenderer(viewState))
        }) { render ->
            val texts = render().textBoundsEntries()
            assertFalse(texts.any { "Hidden prior reasoning" in it.first }, texts.toString())
            val finalBounds = texts.single { "Visible final answer" in it.first }.second
            assertEquals(8f, finalBounds.left)
        }
    }

    test("unowned stream renders Started without group heading, isolates two standalone work groups, and hides streaming when hasNewer is true") {
        val stream = streamOf("web-unowned")
        val model = StreamingTestHistoryModel(StreamingTestWindow(emptyList(), emptyList(), emptyList()))
        model.streamingItem.value = HistoryStreamingItem.Started
        val viewState = ComposeHistoryViewState()

        runWebScene(height = 900, content = {
            AgentHistoryContent(model, rememberComposeHistoryListRenderer(viewState))
        }) { render ->
            val startedNodes = render()
            assertTrue(startedNodes.textBoundsEntries().any { "Starting response" in it.first })
            assertFalse(
                startedNodes.any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { desc -> desc.startsWith("History group:") } == true
                },
            )

            // Two independent standalone work groups around Commentary.
            model.streamingItem.value = outputOf(
                stream,
                HistoryStreamingPart.Reasoning(0u, "First standalone thought"),
                HistoryStreamingPart.Message(1u, MessagePhase.Commentary, "Middle commentary"),
                HistoryStreamingPart.Reasoning(2u, "Second standalone thought"),
                HistoryStreamingPart.Message(3u, MessagePhase.FinalAnswer, "End final"),
            )
            val expandedNodes = render()
            val groupNodes = expandedNodes.filter {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History group: 1 tool") == true
            }.sortedBy { it.boundsInRoot.top }
            assertEquals(2, groupNodes.size)

            // Collapse only the first standalone work group.
            assertTrue(groupNodes[0].config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
            val afterFirstCollapse = render().textBoundsEntries()
            assertFalse(afterFirstCollapse.any { "First standalone thought" in it.first }, afterFirstCollapse.toString())
            assertTrue(afterFirstCollapse.any { "Middle commentary" in it.first }, afterFirstCollapse.toString())
            assertTrue(afterFirstCollapse.any { "Second standalone thought" in it.first }, afterFirstCollapse.toString())
            assertTrue(afterFirstCollapse.any { "End final" in it.first }, afterFirstCollapse.toString())

            // Detached page (hasNewer = true) hides all streaming rows and transient headings.
            model.historyItems.value = StreamingTestWindow(emptyList(), emptyList(), emptyList(), hasNewer = true)
            val detachedNodes = render()
            assertFalse(detachedNodes.textBoundsEntries().any { "Middle commentary" in it.first || "End final" in it.first })
            assertFalse(
                detachedNodes.any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { desc -> desc.startsWith("History group:") } == true
                },
            )
        }
    }

    test("streaming Commentary and Final render Markdown and toggle Show raw without attaching Assistant semantics or menu to work segments") {
        val stream = streamOf("web-markdown")
        val r0 = HistoryStreamingPart.Reasoning(0u, "**think alpha**")
        val c1 = HistoryStreamingPart.Message(1u, MessagePhase.Commentary, "**comment bold**")
        val r2 = HistoryStreamingPart.Reasoning(2u, "**think beta**")
        val f3 = HistoryStreamingPart.Message(3u, MessagePhase.FinalAnswer, "**final bold**")
        val model = StreamingTestHistoryModel(StreamingTestWindow(emptyList(), emptyList(), emptyList()))
        model.streamingItem.value = outputOf(stream, r0, c1, r2, f3)
        val viewState = ComposeHistoryViewState()

        runWebScene(height = 960, content = {
            AgentHistoryContent(
                model,
                rememberComposeHistoryListRenderer(viewState, onOpenStreamingMenu = { _, _, _ -> }),
            )
        }) { render ->
            val renderedNodes = render()
            val assistantNodes = renderedNodes.filter {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Streaming assistant message") == true
            }
            // Exactly two message segments receive Streaming assistant message semantics; neither reasoning work segment does.
            assertEquals(2, assistantNodes.size, "Only Commentary and Final segments may carry Streaming assistant message semantics")

            val workSegOut = outputOf(stream, r0)
            val commentSegOut = outputOf(stream, c1)
            val finalSegOut = outputOf(stream, f3)
            assertFalse(viewState.canToggleStreamingMarkdown(model, 1L, workSegOut))
            assertTrue(viewState.canToggleStreamingMarkdown(model, 1L, commentSegOut))
            assertTrue(viewState.canToggleStreamingMarkdown(model, 1L, finalSegOut))

            // Rendered Markdown mode strips bold asterisks.
            val renderedTexts = renderedNodes.textBoundsEntries().map { it.first }
            assertTrue(renderedTexts.any { "comment bold" in it && "**" !in it }, renderedTexts.toString())
            assertTrue(renderedTexts.any { "final bold" in it && "**" !in it }, renderedTexts.toString())

            // Toggle to raw mode: Commentary and Final show raw Markdown while reasoning work segments stay formatted.
            viewState.markdownModes.toggleStream(1L, stream)
            val rawTexts = render().textBoundsEntries().map { it.first }
            assertTrue(rawTexts.any { "**comment bold**" in it }, rawTexts.toString())
            assertTrue(rawTexts.any { "**final bold**" in it }, rawTexts.toString())
            assertFalse(rawTexts.any { "**think alpha**" in it || "**think beta**" in it }, rawTexts.toString())

            // Toggle back to rendered mode.
            viewState.markdownModes.toggleStream(1L, stream)
            val restoredTexts = render().textBoundsEntries().map { it.first }
            assertTrue(restoredTexts.any { "comment bold" in it && "**" !in it }, restoredTexts.toString())
            assertTrue(restoredTexts.any { "final bold" in it && "**" !in it }, restoredTexts.toString())
        }
    }
}

private fun streamingTestNote(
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

private fun streamingTestWorkGroup(
    itemCount: Int,
    progressNoteCount: Int,
    state: WorkGroupHistoryItemState,
): WorkGroupHistoryItemViewModel = object : WorkGroupHistoryItemViewModel {
    override val indexRange = 1L..2L
    override val positionRange = PositionSpan.ofCommits(1L, 2L)
    override val itemCount = itemCount
    override val progressNoteCount = progressNoteCount
    override val state = MutableStateFlow(state)
    override fun expand() = Unit
    override fun collapse() = Unit
}

private class StreamingTestWindow(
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
    ): StreamingTestWindow = StreamingTestWindow(items, keys, depths, liveTailState, hasNewer)
}

private class StreamingTestHistoryModel(window: HistoryItemWindow) : AgentHistoryViewModel {
    override val historyItems = MutableStateFlow(window)
    override val loadState = MutableStateFlow<AgentHistoryLoadState>(AgentHistoryLoadState.Ready)
    override val pendingTools = MutableStateFlow<List<PendingRecord>>(emptyList())
    override val streamingItem = MutableStateFlow<HistoryStreamingItem?>(null)
    override val collapsedStreamingWorkGroups = MutableStateFlow<Set<HistoryStreamingWorkGroupKey>>(emptySet())
    override val activeTurnDuration = MutableStateFlow<Duration?>(null)
    override val followsLatest = MutableStateFlow(true)
    override val pendingScrollEffect = MutableStateFlow<HistoryScrollEffect?>(null)
    var lastReportedViewport: List<HistoryItemViewModel> = emptyList()

    override fun setStreamingWorkGroupCollapsed(key: HistoryStreamingWorkGroupKey, collapsed: Boolean) {
        collapsedStreamingWorkGroups.update { current -> if (collapsed) current + key else current - key }
    }

    override fun reportViewport(window: HistoryItemWindow, visibleItems: List<HistoryItemViewModel>) {
        lastReportedViewport = visibleItems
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

private suspend fun runWebScene(
    width: Int = 720,
    height: Int = 640,
    content: @Composable () -> Unit,
    block: suspend (render: () -> List<SemanticsNode>) -> Unit,
) = withContext(Dispatchers.Default) {
    suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
    val scene = ImageComposeScene(width = width, height = height, density = Density(1f)) {
        MaterialTheme { content() }
    }
    var frame = 0L
    try {
        block {
            repeat(3) {
                frame += 16_000_000L
                scene.render(frame).close()
            }
            scene.semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }
        }
    } finally {
        scene.close()
    }
}

private fun List<SemanticsNode>.textBoundsEntries(): List<Pair<String, Rect>> = flatMap { node ->
    node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text to node.boundsInRoot }
}
