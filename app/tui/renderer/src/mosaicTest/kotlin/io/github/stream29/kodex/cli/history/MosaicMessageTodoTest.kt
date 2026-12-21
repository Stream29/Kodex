package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.remember
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState as Note
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val mosaicMessageTodoTest by testSuite {
    val steps = listOf(PlanItemArg("Review", StepStatus.Completed), PlanItemArg("Ship", StepStatus.InProgress))

    test("leaf and expanded progress notes render Plan-style steps without disclosure on leaf") {
        val leafText = renderNote(Note.Leaf, steps + PlanItemArg("Verify", StepStatus.Pending))
        assertContains(leafText, "• Progress")
        assertFalse("> Progress" in leafText || "v Progress" in leafText)
        assertContains(leafText, "[x] Review")
        assertContains(leafText, "[>] Ship")
        assertContains(leafText, "[ ] Verify")
        assertTrue(leafText.indexOf("Progress") in 0 until leafText.indexOf("[x]"))
        assertFalse("Update Plan" in leafText || "1/3" in leafText || "action" in leafText)

        val expanded = Note.Expanded(listOf(ReasoningHistoryItemViewModel(2L, Duration.ZERO, "Action")))
        val expandedText = renderNote(expanded, steps + PlanItemArg("Verify", StepStatus.Pending))
        assertContains(expandedText, "v Progress")
        assertContains(expandedText, "1 tool")
        assertContains(expandedText, "[x] Review")
        assertTrue(expandedText.indexOf("Action") > expandedText.indexOf("Verify"))
        assertFalse("Update Plan" in expandedText || "1/3" in expandedText || "action" in expandedText)
    }

    test("collapsed and open progress notes keep concise tool metadata and never render Todo cleared") {
        for (state in listOf(Note.Collapsed, Note.Open(expanded = false, committedWorkCount = 1))) {
            val text = renderNote(state, steps)
            assertContains(text, "> Progress")
            assertContains(text, "1 tool")
            assertFalse("1/2" in text || "Review" in text || "Ship" in text || "action" in text)
        }
        val pendingOnly = renderNote(
            Note.Open(expanded = false, committedWorkCount = 0, pendingWorkCount = 1, hasLiveTail = true),
            steps,
        )
        assertContains(pendingOnly, "1 tool")
        assertFalse("+0s" in pendingOnly || "1/2" in pendingOnly)

        val liveOnly = renderNote(
            Note.Open(expanded = false, committedWorkCount = 0, pendingWorkCount = 0, hasLiveTail = true),
            steps,
        )
        assertFalse("0 tool" in liveOnly || "1/2" in liveOnly)

        for (state in listOf(Note.Leaf, Note.Collapsed)) {
            val cleared = renderNote(state, emptyList())
            assertFalse("Todo cleared" in cleared || "0/0" in cleared || "no steps provided" in cleared)
        }
    }

    test("narrow collapsed progress note ellipsizes heading while preserving trailing metadata") {
        val text = renderNote(
            initial = Note.Collapsed,
            steps = null,
            message = "Audit three-level history projection and nesting guides across renderers",
            workItemCount = 2,
            elapsed = 1_500.milliseconds,
            columns = 34,
        )
        assertContains(text, "2 tools +1.5s")
        assertContains(text, "...")
    }

    test("sealed and open work groups use tool/tools and commit fallback without Take prefix") {
        val sealedGroup = fakeWorkGroup(2, 1, WorkGroupHistoryItemState.Collapsed(3.seconds))
        val sealedText = renderItem(sealedGroup)
        assertContains(sealedText, "> 2 tools")
        assertFalse("Take " in sealedText || "action" in sealedText)

        val commitsOnly = fakeWorkGroup(0, 2, WorkGroupHistoryItemState.Collapsed(Duration.ZERO))
        val commitsText = renderItem(commitsOnly)
        assertContains(commitsText, "> 2 commits")
        assertFalse("0 tool" in commitsText)

        val openGroup = fakeWorkGroup(
            1,
            1,
            WorkGroupHistoryItemState.Open(
                expanded = true,
                committedWorkCount = 1,
                pendingWorkCount = 1,
                progressNoteCount = 1,
                elapsed = 2.seconds,
            ),
        )
        val openText = renderItem(openGroup)
        assertContains(openText, "v 2 tools")
    }

    test("projected expanded work group and progress note render single-level indentation without duplicating children") {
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
        val window = ProjectedMosaicWindow(
            items = listOf(child, note, group),
            keys = listOf(HistoryRowKey(3L, 0), HistoryRowKey(2L, 0), HistoryRowKey.sealedWorkGroup(HistoryPosition(4L, 0))),
            depths = listOf(2, 1, 0),
        )
        val model = FakeMosaicHistoryModel(window)
        lateinit var text: String
        runMosaicTest {
            text = setContentAndSnapshot {
                val viewState = remember { AgentHistoryViewState() }
                val renderer = remember(viewState) { MosaicHistoryListRenderer(viewState, null) }
                Box(Modifier.width(80).height(12)) {
                    AgentHistoryContent(model, renderer)
                }
            }
        }
        val lines = text.lines().filter(String::isNotBlank)
        assertEquals(1, lines.count { "Step 1" in it }, text)
        assertEquals(1, lines.count { "Child detail" in it }, text)
        val groupLine = lines.single { "v 1 tool" in it }
        val noteLine = lines.single { "Step 1" in it }
        val childLine = lines.single { "Child detail" in it }
        assertFalse(groupLine.startsWith("│"), groupLine)
        assertTrue(noteLine.startsWith("│ v Step 1"), noteLine)
        assertTrue(childLine.startsWith("│ │ > Think: Child detail"), childLine)
    }
}

private suspend fun renderNote(
    initial: Note,
    steps: List<PlanItemArg>?,
    message: String = "Progress",
    workItemCount: Int = if (initial == Note.Leaf) 0 else 1,
    elapsed: Duration = Duration.ZERO,
    columns: Int = 80,
): String = renderItem(
    fakeProgressNote(1L, message, steps, workItemCount, elapsed, initial),
    columns = columns,
)

private suspend fun renderItem(item: HistoryItemViewModel, columns: Int = 80): String {
    lateinit var text: String
    runMosaicTest {
        text = setContentAndSnapshot {
            Box(Modifier.width(columns)) {
                HistoryItemContent(item, MosaicHistoryItemRenderer(item, 0L, null, null))
            }
        }
    }
    return text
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
): WorkGroupHistoryItemViewModel = object : WorkGroupHistoryItemViewModel {
    override val indexRange = 1L..3L
    override val itemCount = itemCount
    override val progressNoteCount = progressNoteCount
    override val state = MutableStateFlow(state)
    override fun expand() = Unit
    override fun collapse() = Unit
}

private class ProjectedMosaicWindow(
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

private class FakeMosaicHistoryModel(window: HistoryItemWindow) : AgentHistoryViewModel {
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
