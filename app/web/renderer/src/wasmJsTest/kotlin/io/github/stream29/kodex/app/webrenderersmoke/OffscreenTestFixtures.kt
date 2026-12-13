package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandableToolCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemHeader
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemHeader
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

internal fun OffscreenScene.textLayout(value: String): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    assertTrue(assertNotNull(text(value).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
    return layouts.single()
}

internal fun OffscreenScene.paneHeight(title: String): Float = nodes().single {
    it.config.getOrNull(SemanticsProperties.PaneTitle) == title
}.boundsInRoot.height

internal suspend fun OffscreenScene.scrollToVisibleText(
    label: String,
    waitForIdle: Boolean = true,
) {
    fun visible() = hasText(label) && text(label).boundsInWindow.height > 0 && text(label).boundsInWindow.width > 0
    if (visible()) return
    val scrollers = nodes().filter {
        it.config.getOrNull(SemanticsActions.ScrollBy) != null &&
            it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
    }
    for (scroller in scrollers) {
        val scroll = assertNotNull(scroller.config.getOrNull(SemanticsActions.ScrollBy)?.action)
        val range = assertNotNull(scroller.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
        for (delta in listOf(-10_000f, 10_000f)) {
            val target = (range.value() + delta).coerceIn(0f, range.maxValue())
            scroll(0f, delta)
            settle("scroll reveals $label", waitForIdle = waitForIdle) { abs(range.value() - target) < 1f }
            if (visible()) return
        }
    }
    error("Dialog control is not visible: $label")
}

internal fun testToolHistoryItem(
    header: ToolHistoryItemHeader,
    event: ExpandableToolCommit,
    index: Int = 1,
): ToolHistoryItemViewModel = object : ToolHistoryItemViewModel {
    override val index = index
    override val state = MutableStateFlow<ToolHistoryItemState>(ToolHistoryItemState.Collapsed(header))
    override fun expand() { state.value = ToolHistoryItemState.Expanded(header, event) }
    override fun collapse() { state.value = ToolHistoryItemState.Collapsed(header) }
}

internal fun testPatchHistoryItem(
    header: PatchHistoryItemHeader,
    event: StablePatch,
    index: Int = 1,
): PatchHistoryItemViewModel = object : PatchHistoryItemViewModel {
    override val index = index
    override val state = MutableStateFlow<PatchHistoryItemState>(PatchHistoryItemState.Collapsed(header))
    override fun expand() { state.value = PatchHistoryItemState.Expanded(header, event) }
    override fun collapse() { state.value = PatchHistoryItemState.Collapsed(header) }
}

internal fun testWorkGroupHistoryItem(
    children: List<WorkGroupChildHistoryItemViewModel>,
    elapsed: Duration = Duration.ZERO,
    indexRange: IntRange = if (children.isEmpty()) 0..0 else children.minOf { it.index }..children.maxOf { it.index },
    itemCount: Int = children.size,
): WorkGroupHistoryItemViewModel = object : WorkGroupHistoryItemViewModel {
    override val indexRange = indexRange
    override val itemCount = itemCount
    override val state = MutableStateFlow<WorkGroupHistoryItemState>(WorkGroupHistoryItemState.Collapsed(elapsed))
    override fun expand() { state.value = WorkGroupHistoryItemState.Expanded(children, elapsed) }
    override fun collapse() { state.value = WorkGroupHistoryItemState.Collapsed(elapsed) }
}

internal fun testMessageHistoryItem(
    index: Int,
    event: AgentCommit.ConversationMessage,
    elapsed: Duration = Duration.ZERO,
    turnDuration: Duration? = null,
    subagentCreation: IndexedAgentCommit? = null,
): MessageHistoryItemViewModel = object : MessageHistoryItemViewModel {
    override val index = index
    override val state = MutableStateFlow<MessageHistoryItemState>(
        MessageHistoryItemState.Ready(event, elapsed, turnDuration),
    )
    override suspend fun readSubagentCreation(): IndexedAgentCommit? = subagentCreation
    override suspend fun readTimestamp(): Instant? = null
}
