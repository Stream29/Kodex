@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.ui.compose.ComposeHistoryViewState
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryListRenderer
import io.github.stream29.kodex.cli.history.AgentHistoryContent
import io.github.stream29.kodex.cli.history.AgentHistorySource
import io.github.stream29.kodex.cli.history.createAgentHistoryViewModel
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

val offscreenHistoryScrollRegressionTest by testSuite {
    test("cold stored Markdown recycles without moving the reading line on a wheel round trip") { offscreenTest {
        val storage = initializedTestStorage()
        fun labels(name: String) = List(36) { "$name paragraph ${it + 1}" }
        val older = labels("Older")
        val newer = labels("Newer")
        for (paragraphs in listOf(older, newer)) {
            val markdown = "# ${paragraphs.first().substringBefore(' ')} heading\n\n" +
                "Inline formula \$x^2 + y^2\$.\n\n" +
                paragraphs.joinToString("\n\n") { "**$it**" }
            storage.commit(StableAssistantMessage(listOf(ContentItem.OutputText(markdown))))
        }

        withScrollHistory(storage) { model ->
            val state = ComposeHistoryViewState()
            renderScrollHistory(model, state).use { scene ->
                scene.settle("newest Markdown at the bottom") { scene.hasText(newer.last()) }
                assertFalse(scene.hasText(older.first()), "Older Markdown must start outside composition")
                scene.wheelAndSettle(state, -100f)
                assertFalse(model.followsLatest.value)
                val readingLine = scene.visibleParagraph(newer)
                val readingY = scene.text(readingLine).positionInRoot.y
                val readingOffset = state.list.firstVisibleItemScrollOffset
                assertTrue(readingOffset > 0)

                var steps = 0
                var coldOlderLine: String? = null
                var coldOlderY = Float.NaN
                repeat(2) { pass ->
                    if (pass == 0) {
                        while (state.list.firstVisibleItemIndex == 0 && steps < 20) {
                            scene.wheelAndSettle(state, -100f)
                            steps++
                        }
                    } else {
                        repeat(steps) { scene.wheelAndSettle(state, -100f) }
                    }
                    assertEquals(1, state.list.firstVisibleItemIndex, "Wheel must move from the newer into the older row")
                    assertTrue(state.list.canScrollForward, "The older row must not clamp the round trip at its far edge")
                    val olderLine = scene.visibleParagraph(older)
                    val olderY = scene.text(olderLine).positionInRoot.y
                    if (pass == 0) {
                        coldOlderLine = olderLine
                        coldOlderY = olderY
                    } else {
                        assertEquals(coldOlderLine, olderLine, "Cold and recycled rows must land on the same paragraph")
                        assertEquals(coldOlderY, olderY, 1f, "Cold and recycled rows must land on the same pixel")
                    }
                    assertFalse(scene.hasText(newer.last()), "The newer Markdown row must actually leave composition")

                    repeat(steps) { scene.wheelAndSettle(state, 100f) }
                    assertFalse(scene.hasText(older.first()), "The older Markdown row must recycle before the next pass")
                    assertEquals(0, state.list.firstVisibleItemIndex)
                    assertEquals(readingOffset.toFloat(), state.list.firstVisibleItemScrollOffset.toFloat(), 1f)
                    assertEquals(readingY, scene.text(readingLine).positionInRoot.y, 1f, "Reading line after round trip $pass")
                    assertFalse(model.followsLatest.value)
                }
            }
        }
    } }

    test("delayed newer pages preserve the reading row and final completion does not skip unread rows") {
        withDelayedNewerHistory { model, state, scene, _, firstPage, finalPage, _ ->
            val initialHead = scene.entry(OlderWindowHead)
            val initialY = initialHead.positionInRoot.y
            firstPage.release.complete(Unit)
            scene.settle("first newer page published") {
                model.windowHead() == IntermediateWindowHead && scene.visibleEntry(OlderWindowHead)
            }
            assertTrue(model.historyItems.value.hasNewer)
            assertEquals(initialY, scene.entry(OlderWindowHead).positionInRoot.y, 1f, "First prepend moved the reading row")
            assertFalse(model.followsLatest.value)

            scene.wheelToLoadedEnd(state, IntermediateWindowHead)
            scene.settle("final newer read blocked at storage") { finalPage.entered.isCompleted }
            scene.wheelAndSettle(state, -100f)
            assertTrue(state.list.canScrollBackward, "Depart from the temporary end before the return gesture")
            scene.wheelToLoadedEnd(state, IntermediateWindowHead)
            assertEquals(AgentHistoryLoadState.LoadingNewer, model.loadState.value)
            assertFalse(model.followsLatest.value, "The temporary end is not Latest")
            val finalY = scene.entry(IntermediateWindowHead).positionInRoot.y

            finalPage.release.complete(Unit)
            scene.settle("final newer page with the retained reading row") {
                model.loadState.value == AgentHistoryLoadState.Ready && !model.historyItems.value.hasNewer &&
                    scene.visibleEntry(IntermediateWindowHead)
            }
            assertEquals(LatestHistoryIndex, model.windowHead())
            assertEquals(finalY, scene.entry(IntermediateWindowHead).positionInRoot.y, 1f, "Final prepend moved the reading row")
            assertFalse(scene.visibleEntry(LatestHistoryIndex), "Completing the read must not jump to unread rows")
            assertFalse(model.followsLatest.value)

            scene.wheelToLoadedEnd(state, LatestHistoryIndex)
            scene.settle("wheel reaches the real Latest") { model.followsLatest.value }
            val latest = scene.entry(LatestHistoryIndex)
            assertEquals(HistoryViewportHeight.toFloat(), latest.positionInRoot.y + latest.size.height, 1f)
            assertNull(model.pendingScrollEffect.value, "Ordinary paging and wheel return are not explicit seeks")
        }
    }

    test("an exact seek queued during the final newer read owns the resulting viewport") {
        withDelayedNewerHistory { model, state, scene, storage, firstPage, finalPage, acknowledgments ->
            firstPage.release.complete(Unit)
            scene.settle("intermediate window published") { model.windowHead() == IntermediateWindowHead }
            scene.wheelToLoadedEnd(state, IntermediateWindowHead)
            scene.settle("final newer read blocked") { finalPage.entered.isCompleted }
            scene.wheelAndSettle(state, -100f)
            scene.wheelToLoadedEnd(state, IntermediateWindowHead)
            assertEquals(AgentHistoryLoadState.LoadingNewer, model.loadState.value)
            assertFalse(model.followsLatest.value)

            val destination = OlderWindowHead - 9
            val afterSeek = storage.holdForwardPageAfter(destination)
            model.requestScrollToStorageIndex(destination)
            finalPage.release.complete(Unit)
            scene.settle("seek destination measured while its own newer prefetch is held") {
                afterSeek.entered.isCompleted && model.windowHead() == destination &&
                    acknowledgments.size == 2 && model.pendingScrollEffect.value == null && scene.visibleEntry(destination)
            }
            assertFalse(scene.visibleEntry(IntermediateWindowHead))
            assertFalse(scene.visibleEntry(LatestHistoryIndex))
            assertFalse(model.followsLatest.value, "The wheel return from the old window cannot supersede the seek")
            val target = assertIs<MessageHistoryItemViewModel>(model.historyItems.value.peek(0))
            assertEquals(destination, target.index)
            assertSame(target, assertIs<HistoryScrollTarget.Item>(acknowledgments.last().target).item)
            assertFalse(state.list.canScrollBackward, "The exact seek must reach the destination window's end")
        }
    }
}

private const val HistoryViewportHeight = 300
private const val LatestHistoryIndex = 640
private const val IntermediateWindowHead = LatestHistoryIndex - 64
private const val OlderWindowHead = IntermediateWindowHead - 64

private suspend fun withDelayedNewerHistory(
    block: suspend (
        AgentHistoryViewModel, ComposeHistoryViewState, OffscreenScene, DelayedNewerStorage, PageGate, PageGate,
        List<HistoryScrollEffect>,
    ) -> Unit,
) = offscreenTest {
    val stored = initializedTestStorage()
    for (index in 1..LatestHistoryIndex) {
        stored.commit(StableUserMessage(listOf(ContentItem.InputText("Paging message $index"))))
    }
    val storage = DelayedNewerStorage(stored)
    val firstPage = storage.holdForwardPageAfter(OlderWindowHead)
    val finalPage = storage.holdForwardPageAfter(IntermediateWindowHead)
    withScrollHistory(storage) { model ->
        val acknowledgments = mutableListOf<HistoryScrollEffect>()
        val observed = object : AgentHistoryViewModel by model {
            override fun acknowledgeScrollEffect(effect: HistoryScrollEffect) {
                assertSame(model.pendingScrollEffect.value, effect)
                acknowledgments += effect
                model.acknowledgeScrollEffect(effect)
            }
        }
        val state = ComposeHistoryViewState()
        renderScrollHistory(observed, state).use { scene ->
            scene.settle("initial real Latest") { scene.visibleEntry(LatestHistoryIndex) }
            model.requestScrollToStorageIndex(OlderWindowHead)
            scene.settle("old seek applied and first forward read blocked") {
                firstPage.entered.isCompleted && acknowledgments.size == 1 && scene.visibleEntry(OlderWindowHead)
            }
            val firstTarget = assertIs<HistoryScrollTarget.Item>(acknowledgments.single().target)
            assertEquals(OlderWindowHead, assertIs<MessageHistoryItemViewModel>(firstTarget.item).index)
            assertEquals(AgentHistoryLoadState.LoadingNewer, model.loadState.value)
            assertTrue(model.historyItems.value.hasNewer)
            assertFalse(model.followsLatest.value)
            block(model, state, scene, storage, firstPage, finalPage, acknowledgments)
        }
    }
}

private class PageGate {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
}

private class DelayedNewerStorage(private val stored: KodexAgentStorage) : KodexAgentStorage by stored {
    private val pages = mutableMapOf<Int, PageGate>()

    fun holdForwardPageAfter(index: Int) = PageGate().also { pages[index + 1] = it }

    override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        // A seek probes for a single newer group before publishing its destination. Only gate
        // the subsequent page read, not the probe or the exact index lookup.
        if (range.last == LatestHistoryIndex && limit > 2 && types.containsAll(AgentCommitType.IndexTypes)) {
            pages.remove(range.first)?.let { gate ->
                gate.entered.complete(Unit)
                gate.release.await()
            }
        }
        return stored.getFirstCommitsIn(range, types, limit, expectedRevertClock)
    }
}

private suspend fun withScrollHistory(storage: KodexAgentStorage, block: suspend (AgentHistoryViewModel) -> Unit) {
    val context = currentCoroutineContext()
    val owner = CoroutineScope(context + Job(context[Job]))
    val model = createAgentHistoryViewModel(
        AgentHistorySource(storage, MutableStateFlow(storage.latestIndex())),
        owner, MutableStateFlow(false),
    )
    try {
        block(model)
    } finally {
        model.close()
        owner.coroutineContext.job.cancelAndJoin()
    }
}

private suspend fun renderScrollHistory(model: AgentHistoryViewModel, state: ComposeHistoryViewState) =
    OffscreenScene.create(width = 480, height = HistoryViewportHeight) {
        AgentHistoryContent(model, rememberComposeHistoryListRenderer(state))
    }

private fun AgentHistoryViewModel.windowHead(): Int? = historyItems.value.let { window ->
    if (window.size == 0) null else (window.peek(0) as? MessageHistoryItemViewModel)?.index
}

private fun OffscreenScene.findEntry(index: Int) = nodes().firstOrNull {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History entry $index") == true
}

private fun OffscreenScene.entry(index: Int) = assertNotNull(findEntry(index), "History entry $index")

private fun OffscreenScene.visibleEntry(index: Int): Boolean =
    findEntry(index)?.boundsInWindow?.let { it.width > 0f && it.height > 0f } == true

private fun OffscreenScene.visibleParagraph(labels: List<String>): String = assertNotNull(labels.firstOrNull { label ->
    hasText(label) && text(label).let {
        it.positionInRoot.y > 0f && it.positionInRoot.y + it.size.height < HistoryViewportHeight
    }
}, "Expected a fully visible paragraph from ${labels.first()} through ${labels.last()}")

private suspend fun OffscreenScene.wheelAndSettle(state: ComposeHistoryViewState, delta: Float) {
    scene.sendPointerEvent(PointerEventType.Scroll, Offset(200f, 120f), scrollDelta = Offset(0f, delta))
    settle("wheel $delta stopped") { !state.list.isScrollInProgress }
}

private suspend fun OffscreenScene.wheelToLoadedEnd(state: ComposeHistoryViewState, index: Int) {
    repeat(20) {
        if (!state.list.canScrollBackward && visibleEntry(index)) return
        wheelAndSettle(state, 800f)
    }
    error("Wheel did not reach loaded end at History entry $index")
}
