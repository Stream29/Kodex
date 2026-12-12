package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.agent.contract.HistoryIndexLoadFailure
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.agent.contract.HistoryIndexWindow
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.item.ContextCompactionHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.app.ui.UiTheme
import io.github.stream29.kodex.app.ui.compose.ComposeHistoryViewState
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryIndexRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryItemRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryListRenderer
import io.github.stream29.kodex.cli.history.AgentHistoryContent
import io.github.stream29.kodex.cli.history.EmptyUserHistoryMessage
import io.github.stream29.kodex.cli.history.HistoryItemContent
import io.github.stream29.kodex.cli.history.HistoryMessageContent
import io.github.stream29.kodex.cli.historyindex.HistoryIndexContent
import io.github.stream29.kodex.cli.historyindex.HistoryIndexSide
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val offscreenAblationRegressionTest by testSuite {
    test("failed WorkGroup preserves heading, supports collapse, and recovers on Retry") { offscreenTest {
        val child = ReasoningHistoryItemViewModel(index = 2, elapsed = 1.seconds, summary = "Checked state")
        val failed = WorkGroupHistoryItemState.Failed(
            HistoryReadFailure(IllegalStateException("work range unavailable")),
            elapsed = 3.seconds,
        )
        val states = MutableStateFlow<WorkGroupHistoryItemState>(failed)
        val group = object : WorkGroupHistoryItemViewModel {
            override val indexRange = 1..2
            override val itemCount = 1
            override val state = states
            override fun expand() {
                states.value = WorkGroupHistoryItemState.Expanded(listOf(child), 3.seconds)
            }
            override fun collapse() {
                states.value = WorkGroupHistoryItemState.Collapsed(3.seconds)
            }
        }
        val scene = OffscreenScene.create(width = 480, height = 300) {
            UiTheme { HistoryItemContent(group, rememberComposeHistoryItemRenderer()) }
        }
        try {
            scene.settle {
                scene.hasDescription("History group: Take 1 action") &&
                    scene.hasText("Could not load work group: work range unavailable") &&
                    scene.hasText("Retry")
            }
            scene.click("Retry")
            scene.settle { scene.hasText("Think: Checked state") }
            assertIs<WorkGroupHistoryItemState.Expanded>(group.state.value)

            states.value = failed
            scene.settle { scene.hasText("Retry") }
            scene.clickDescription("History group: Take 1 action")
            scene.settle { !scene.hasText("Retry") && !scene.hasText("work range unavailable") }
            assertIs<WorkGroupHistoryItemState.Collapsed>(group.state.value)
        } finally { scene.close() }
    } }

    test("history load failure and history index failure expose Retry actions preserving raw messages") { offscreenTest {
        var historyRetries = 0
        val emptyWindow = object : HistoryItemWindow {
            override val generation = 0L
            override val size = 0
            override val hasOlder = false
            override val hasNewer = false
            override fun peek(index: Int): HistoryItemViewModel = throw IndexOutOfBoundsException()
            override fun get(index: Int): HistoryItemViewModel = throw IndexOutOfBoundsException()
        }
        val historyModel = object : AgentHistoryViewModel {
            override val historyItems = MutableStateFlow<HistoryItemWindow>(emptyWindow)
            override val loadState = MutableStateFlow<AgentHistoryLoadState>(
                AgentHistoryLoadState.Failed("Revert clock mismatch: expected 1, actual 2."),
            )
            override val pendingTools = MutableStateFlow(emptyList<io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord>())
            override val streamingItem = MutableStateFlow<HistoryStreamingItem?>(null)
            override val activeTurnDuration = MutableStateFlow<kotlin.time.Duration?>(null)
            override val followsLatest = MutableStateFlow(true)
            override val pendingScrollEffect = MutableStateFlow<HistoryScrollEffect?>(null)
            override fun setFollowsLatest(window: HistoryItemWindow, followsLatest: Boolean) = Unit
            override fun reportViewport(window: HistoryItemWindow, visibleItems: List<HistoryItemViewModel>) = Unit
            override fun requestScrollToLatest() = Unit
            override fun requestScrollToStorageIndex(storageIndex: Int) = Unit
            override fun acknowledgeScrollEffect(effect: HistoryScrollEffect) = Unit
            override fun contains(generation: Long, storageIndex: Int) = false
            override fun retry() { historyRetries++ }
            override fun close() = Unit
        }
        val historyScene = OffscreenScene.create(width = 480, height = 240) {
            UiTheme {
                Box(Modifier.width(480.dp).height(240.dp)) {
                    AgentHistoryContent(historyModel, rememberComposeHistoryListRenderer(ComposeHistoryViewState()))
                }
            }
        }
        try {
            historyScene.settle {
                historyScene.hasText("History error: Revert clock mismatch: expected 1, actual 2.") &&
                    historyScene.hasText("Retry")
            }
            historyScene.click("Retry")
            assertEquals(1, historyRetries)
        } finally { historyScene.close() }

        var indexRetries = 0
        val indexModel = object : HistoryIndexViewModel {
            override val window = MutableStateFlow(HistoryIndexWindow(0L, emptyList()))
            override val loadFailure = MutableStateFlow<HistoryIndexLoadFailure?>(
                HistoryIndexLoadFailure("Index storage timeout", isOlderPage = false),
            )
            override val isActive = true
            override fun contains(generation: Long, index: Int) = false
            override fun checkOut(generation: Long, index: Int) = false
            override fun retry() { indexRetries++ }
            override fun close() = Unit
        }
        val indexScene = OffscreenScene.create(width = 320, height = 200) {
            UiTheme {
                Box(Modifier.width(320.dp).height(200.dp)) {
                    HistoryIndexContent(indexModel, HistoryIndexSide.Left, rememberComposeHistoryIndexRenderer())
                }
            }
        }
        try {
            indexScene.settle {
                indexScene.hasText("History index error: Index storage timeout") &&
                    indexScene.hasText("Retry")
            }
            indexScene.click("Retry")
            assertEquals(1, indexRetries)
        } finally { indexScene.close() }
    } }

    test("context compaction flips accessibility state without literal collapse label and empty user keeps heading") { offscreenTest {
        val compaction = ContextCompactionHistoryItemViewModel(
            index = 9,
            elapsed = 2.seconds,
            summary = "Compacted handoff summary",
        )
        val scene = OffscreenScene.create(width = 480, height = 240) {
            UiTheme { HistoryItemContent(compaction, rememberComposeHistoryItemRenderer()) }
        }
        try {
            scene.settle { scene.hasDescription("Expand Context compacted") }
            val collapsedNode = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Expand Context compacted") == true
            }
            assertEquals("Collapsed", collapsedNode.config.getOrNull(SemanticsProperties.StateDescription))
            assertFalse(scene.hasText("Compacted handoff summary"))

            scene.clickDescription("Expand Context compacted")
            scene.settle { scene.hasDescription("Collapse Context compacted") && scene.hasText("Compacted handoff summary") }
            val expandedNode = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Collapse Context compacted") == true
            }
            assertEquals("Expanded", expandedNode.config.getOrNull(SemanticsProperties.StateDescription))
            assertFalse(scene.hasText("Context compacted (collapse)"))
        } finally { scene.close() }

        val emptyUserScene = OffscreenScene.create(width = 360, height = 160) {
            UiTheme { HistoryMessageContent(StableUserMessage(emptyList())) }
        }
        try {
            emptyUserScene.settle {
                emptyUserScene.hasText("User") && emptyUserScene.hasText(EmptyUserHistoryMessage)
            }
            assertTrue(
                emptyUserScene.text("User").boundsInRoot.bottom <= emptyUserScene.text(EmptyUserHistoryMessage).boundsInRoot.top + 1f,
            )
        } finally { emptyUserScene.close() }
    } }
}
