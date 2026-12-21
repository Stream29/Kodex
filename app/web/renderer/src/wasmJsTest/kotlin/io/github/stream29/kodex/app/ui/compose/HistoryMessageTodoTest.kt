@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState as Note
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemHeader
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.cli.history.AgentHistoryContent
import io.github.stream29.kodex.cli.history.HistoryItemContent
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.coroutines.resume
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val historyMessageTodoTest by testSuite {
    val steps = listOf(PlanItemArg("Review", StepStatus.Completed), PlanItemArg("Ship", StepStatus.InProgress))

    test("leaf, open and expanded progress notes render Plan-style steps below heading without disclosure on leaf") {
        val expanded = Note.Expanded(listOf(ReasoningHistoryItemViewModel(2L, Duration.ZERO, "Action")))
        for (state in listOf(Note.Leaf, Note.Open(committedWorkCount = 1), expanded)) {
            val (text, tags) = captureScene({ TodoNote(state, steps) }) { it.textBoundsMap() to it.testTags() }
            val heading = text.getValue("Progress")
            assertEquals(24f, heading.left)
            assertTrue(heading.bottom <= text.getValue("Review").top)
            assertTrue(text.getValue("Review").bottom <= text.getValue("Ship").top)
            assertTrue("history-plan-icon-completed" in tags)
            assertTrue("history-plan-icon-in-progress" in tags)
            if (state == Note.Leaf) {
                assertTrue("history-progress-note-leaf-marker" in tags)
                assertFalse("history-progress-note-disclosure" in tags)
            } else {
                assertTrue("history-progress-note-disclosure" in tags)
                assertFalse("history-progress-note-leaf-marker" in tags)
            }
            if (state == expanded) {
                val action = text.entries.single { "Action" in it.key }.value
                assertTrue(text.getValue("Ship").bottom <= action.top)
            }
            assertFalse(text.keys.any { "Update Plan" in it || "1/2" in it || "Take " in it || "action" in it })
        }
    }

    test("collapsed, loading, failed and open progress notes show concise tool metadata without todo progress") {
        val states = listOf(
            Note.Collapsed,
            Note.Open(expanded = false, committedWorkCount = 1),
            Note.Expanding(Job().apply { complete() }),
            Note.Failed(HistoryReadFailure(IllegalStateException("offline"))),
        )
        for (state in states) {
            val text = captureScene({ TodoNote(state, steps) }) { it.textBoundsMap() }
            assertTrue(text.keys.any { it.startsWith("1 tool") }, text.keys.toString())
            assertFalse(text.keys.any { "1/2" in it || "action" in it || "Take " in it }, text.keys.toString())
            assertFalse("Review" in text || "Ship" in text)
        }

        val pendingOnly = captureScene({
            TodoNote(Note.Open(expanded = false, committedWorkCount = 0, pendingWorkCount = 1, hasLiveTail = true), steps)
        }) { it.textBoundsMap() }
        assertTrue("1 tool" in pendingOnly.keys, pendingOnly.keys.toString())
        assertFalse(pendingOnly.keys.any { "+" in it || "1/2" in it }, pendingOnly.keys.toString())

        val liveOnly = captureScene({
            TodoNote(Note.Open(expanded = false, committedWorkCount = 0, pendingWorkCount = 0, hasLiveTail = true), steps)
        }) { it.textBoundsMap() }
        assertFalse(liveOnly.keys.any { "0 tool" in it || "1/2" in it }, liveOnly.keys.toString())
    }

    test("empty and absent todo snapshots never render Todo cleared or zero counts") {
        for (state in listOf(Note.Leaf, Note.Collapsed)) {
            val cleared = captureScene({ TodoNote(state, emptyList()) }) { it.textBoundsMap() }
            assertFalse(cleared.keys.any { "Todo cleared" in it || "0/0" in it || "no steps provided" in it }, cleared.keys.toString())
        }
        assertEquals(setOf("Progress"), captureScene({ TodoNote(Note.Leaf, null) }) { it.textBoundsMap() }.keys)
    }

    test("narrow collapsed progress note preserves trailing metadata within viewport") {
        val longTitle = "Audit three-level history projection and nesting guides across web and terminal renderers"
        val text = captureScene(width = 260, content = {
            TodoNote(
                initial = Note.Collapsed,
                steps = null,
                message = longTitle,
                workItemCount = 2,
                elapsed = 1_500.milliseconds,
            )
        }) { it.textBoundsMap() }
        val meta = text.entries.single { it.key == "2 tools +1.5s" }.value
        assertTrue(meta.right <= 260f, "Trailing metadata clipped: $meta")
        assertTrue(meta.width > 0f, "Trailing metadata has zero width: $meta")
    }

    test("sealed and open work groups use tool/tools or commit fallback without Take prefix") {
        val sealedGroup = fakeWorkGroup(
            itemCount = 2,
            progressNoteCount = 1,
            state = WorkGroupHistoryItemState.Collapsed(3.seconds),
        )
        val sealedText = captureScene({
            HistoryItemContent(sealedGroup, rememberComposeHistoryItemRenderer())
        }) { it.textBoundsMap() }
        assertTrue("2 tools" in sealedText.keys, sealedText.keys.toString())
        assertFalse(sealedText.keys.any { "Take " in it || "action" in it }, sealedText.keys.toString())

        val commitsOnlyGroup = fakeWorkGroup(
            itemCount = 0,
            progressNoteCount = 2,
            state = WorkGroupHistoryItemState.Collapsed(Duration.ZERO),
        )
        val commitsOnlyText = captureScene({
            HistoryItemContent(commitsOnlyGroup, rememberComposeHistoryItemRenderer())
        }) { it.textBoundsMap() }
        assertTrue("2 commits" in commitsOnlyText.keys, commitsOnlyText.keys.toString())
        assertFalse(commitsOnlyText.keys.any { "0 tool" in it }, commitsOnlyText.keys.toString())

        val openGroup = fakeWorkGroup(
            itemCount = 1,
            progressNoteCount = 1,
            state = WorkGroupHistoryItemState.Open(
                expanded = true,
                committedWorkCount = 1,
                pendingWorkCount = 1,
                progressNoteCount = 1,
                elapsed = 2.seconds,
            ),
        )
        val openText = captureScene({
            HistoryItemContent(openGroup, rememberComposeHistoryItemRenderer())
        }) { it.textBoundsMap() }
        assertTrue("2 tools" in openText.keys, openText.keys.toString())
    }

    test("completed tools omit redundant completed and succeeded status while keeping failed and running") {
        val completedTool = fakeTool(1L, "Read file", "completed")
        val succeededTool = fakeTool(2L, "Run check", "succeeded")
        val failedTool = fakeTool(3L, "Build project", "failed")
        val runningTool = fakeTool(4L, "Compile wasm", "running")

        val stateDescriptions = captureScene({
            val renderer = rememberComposeHistoryItemRenderer()
            Column {
                HistoryItemContent(completedTool, renderer)
                HistoryItemContent(succeededTool, renderer)
                HistoryItemContent(failedTool, renderer)
                HistoryItemContent(runningTool, renderer)
            }
        }) { nodes -> nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.StateDescription) } }
        assertFalse(stateDescriptions.any { "completed" in it.lowercase() || "succeeded" in it.lowercase() }, stateDescriptions.toString())
        assertTrue(stateDescriptions.any { it == "Collapsed" }, stateDescriptions.toString())
        assertTrue(stateDescriptions.any { it == "failed; Collapsed" }, stateDescriptions.toString())
        assertTrue(stateDescriptions.any { it == "running; Collapsed" }, stateDescriptions.toString())
    }

    test("projected expanded work group and progress note render each child once with single-level indentation") {
        val child = ReasoningHistoryItemViewModel(3L, Duration.ZERO, "Child detail")
        val note = fakeProgressNote(
            commitIndex = 2L,
            message = "Step 1",
            todo = steps,
            workItemCount = 1,
            elapsed = 1.seconds,
            state = Note.Expanded(listOf(child), listOf(HistoryRowKey(3L, 0))),
        )
        val group = fakeWorkGroup(
            itemCount = 1,
            progressNoteCount = 1,
            state = WorkGroupHistoryItemState.Expanded(
                children = listOf(note),
                elapsed = 1.seconds,
                childKeys = listOf(HistoryRowKey(2L, 0)),
            ),
        )
        val projectedWindow = ProjectedTestWindow(
            items = listOf(child, note, group),
            keys = listOf(HistoryRowKey(3L, 0), HistoryRowKey(2L, 0), HistoryRowKey.sealedWorkGroup(HistoryPosition(4L, 0))),
            depths = listOf(2, 1, 0),
        )
        val model = FakeHistoryModel(projectedWindow)
        val allTexts = captureScene(height = 480, content = {
            val viewState = remember { ComposeHistoryViewState() }
            AgentHistoryContent(model, rememberComposeHistoryListRenderer(viewState))
        }) { nodes ->
            nodes.flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text to node.boundsInRoot }
            }
        }
        assertEquals(1, allTexts.count { it.first == "1 tool" }, allTexts.toString())
        assertEquals(1, allTexts.count { it.first == "Step 1" }, allTexts.toString())
        assertEquals(1, allTexts.count { "Child detail" in it.first }, allTexts.toString())

        val groupLeft = allTexts.single { it.first == "1 tool" }.second.left
        val noteLeft = allTexts.single { it.first == "Step 1" }.second.left
        val childLeft = allTexts.single { "Child detail" in it.first }.second.left
        assertEquals(24f, groupLeft)
        assertEquals(40f, noteLeft)
        assertEquals(56f, childLeft)
    }

    test("closestReadingPosition matches exact within-commit work group by positionRange and falls back by partIndex") {
        val groupB = fakeWorkGroup(
            itemCount = 1,
            progressNoteCount = 0,
            state = WorkGroupHistoryItemState.Collapsed(1.seconds),
            positionRange = PositionSpan(HistoryPosition(238L, 2), HistoryPosition(238L, 2)),
        )
        val groupA = fakeWorkGroup(
            itemCount = 1,
            progressNoteCount = 0,
            state = WorkGroupHistoryItemState.Collapsed(1.seconds),
            positionRange = PositionSpan(HistoryPosition(238L, 0), HistoryPosition(238L, 0)),
        )
        val msgB = ReasoningHistoryItemViewModel(238L, Duration.ZERO, "B")
        val msgA = ReasoningHistoryItemViewModel(238L, Duration.ZERO, "A")
        val window = ProjectedTestWindow(
            items = listOf(msgB, groupB, msgA, groupA),
            keys = listOf(
                HistoryRowKey(238L, 3),
                HistoryRowKey.sealedWorkGroup(HistoryPosition(238L, 3)),
                HistoryRowKey(238L, 1),
                HistoryRowKey.sealedWorkGroup(HistoryPosition(238L, 1)),
            ),
            depths = listOf(0, 0, 0, 0),
        )
        assertEquals(1, window.closestReadingPosition(HistoryRowKey(238L, 2)))
        assertEquals(3, window.closestReadingPosition(HistoryRowKey(238L, 0)))
        assertEquals(2, window.closestReadingPosition(HistoryRowKey(238L, 1)))
        assertEquals(0, window.closestReadingPosition(HistoryRowKey.openWorkGroup(HistoryPosition(238L, 3))))
    }
}

@Composable
private fun TodoNote(
    initial: Note,
    steps: List<PlanItemArg>?,
    message: String = "Progress",
    workItemCount: Int = if (initial == Note.Leaf) 0 else 1,
    elapsed: Duration = Duration.ZERO,
) {
    val item = fakeProgressNote(
        commitIndex = 1L,
        message = message,
        todo = steps,
        workItemCount = workItemCount,
        elapsed = elapsed,
        state = initial,
    )
    HistoryItemContent(item, rememberComposeHistoryItemRenderer())
}

private fun fakeProgressNote(
    commitIndex: Long,
    message: String,
    todo: List<PlanItemArg>?,
    workItemCount: Int,
    elapsed: Duration,
    state: Note,
): ProgressNoteHistoryItemViewModel = object : ProgressNoteHistoryItemViewModel {
    override val commitIndex = commitIndex
    override val message = message
    override val todo = todo
    override val workItemCount = workItemCount
    override val elapsed = elapsed
    override val state = MutableStateFlow(state)
    override fun toggle() = Unit
}

private fun fakeWorkGroup(
    itemCount: Int,
    progressNoteCount: Int,
    state: WorkGroupHistoryItemState,
    positionRange: PositionSpan = PositionSpan.ofCommits(1L, 3L),
): WorkGroupHistoryItemViewModel = object : WorkGroupHistoryItemViewModel {
    override val indexRange = positionRange.commitSpan.toLongRange()
    override val positionRange = positionRange
    override val itemCount = itemCount
    override val progressNoteCount = progressNoteCount
    override val state = MutableStateFlow(state)
    override fun expand() = Unit
    override fun collapse() = Unit
}

private fun fakeTool(index: Long, summary: String, status: String): ToolHistoryItemViewModel =
    object : ToolHistoryItemViewModel {
        override val index = index
        override val state = MutableStateFlow<ToolHistoryItemState>(
            ToolHistoryItemState.Collapsed(ToolHistoryItemHeader.Summary(summary, status, Duration.ZERO)),
        )
        override fun expand() = Unit
        override fun collapse() = Unit
    }

private class ProjectedTestWindow(
    private val items: List<HistoryItemViewModel>,
    private val keys: List<HistoryRowKey>,
    private val depths: List<Int>,
) : HistoryItemWindow {
    override val generation: Long = 1L
    override val size: Int = items.size
    override val hasOlder: Boolean = false
    override val hasNewer: Boolean = false
    override val projectsExpandedChildren: Boolean = true
    override fun peek(index: Int): HistoryItemViewModel = items[index]
    override fun keyAt(index: Int): Any = keys[index]
    override fun nestingDepthAt(index: Int): Int = depths[index]
    override fun get(index: Int): HistoryItemViewModel = items[index]
}

private class FakeHistoryModel(window: HistoryItemWindow) : AgentHistoryViewModel {
    override val historyItems = MutableStateFlow(window)
    override val loadState = MutableStateFlow<AgentHistoryLoadState>(AgentHistoryLoadState.Ready)
    override val pendingTools = MutableStateFlow<List<PendingRecord>>(emptyList())
    override val streamingItem = MutableStateFlow<HistoryStreamingItem?>(null)
    override val activeTurnDuration = MutableStateFlow<Duration?>(null)
    override val followsLatest = MutableStateFlow(true)
    override val pendingScrollEffect = MutableStateFlow<HistoryScrollEffect?>(null)
    override fun reportViewport(window: HistoryItemWindow, visibleItems: List<HistoryItemViewModel>) = Unit
    override fun setFollowsLatest(window: HistoryItemWindow, followsLatest: Boolean) = Unit
    override fun acknowledgeScrollEffect(effect: HistoryScrollEffect) = Unit
    override fun contains(generation: Long, storageIndex: Long): Boolean = true
    override fun requestScrollToLatest() = Unit
    override fun requestScrollToStorageIndex(storageIndex: Long) = Unit
    override fun close() = Unit
}

private suspend fun <T> captureScene(
    content: @Composable () -> Unit,
    width: Int = 720,
    height: Int = 480,
    read: (List<SemanticsNode>) -> T,
): T = withContext(Dispatchers.Default) {
    suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
    val scene = ImageComposeScene(width = width, height = height, density = Density(1f)) {
        MaterialTheme { content() }
    }
    try {
        repeat(2) { scene.render(it * 16_000_000L).close() }
        read(scene.semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) })
    } finally {
        scene.close()
    }
}

private fun List<SemanticsNode>.textBoundsMap(): Map<String, Rect> = buildMap {
    for (node in this@textBoundsMap) {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { text ->
            put(text.text, node.boundsInRoot)
        }
    }
}

private fun List<SemanticsNode>.testTags(): Set<String> =
    mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }.toSet()
