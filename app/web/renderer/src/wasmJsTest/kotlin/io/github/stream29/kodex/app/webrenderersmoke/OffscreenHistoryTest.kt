@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.app.history.contract.*
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.compose.ComposeHistoryViewState
import io.github.stream29.kodex.app.ui.compose.rememberComposeApplicationMenuRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryListRenderer
import io.github.stream29.kodex.cli.app.ApplicationHistoryMenuPlacement
import io.github.stream29.kodex.cli.app.applicationHistoryMenuEntries
import io.github.stream29.kodex.cli.history.AgentHistoryContent
import io.github.stream29.kodex.cli.history.AgentHistorySource
import io.github.stream29.kodex.cli.history.createAgentHistoryViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*
import kotlin.time.Instant

val offscreenHistoryTest by testSuite {
    test("real history folds three levels without losing commit notes or context menu targets") { offscreenTest {
        val stored = initializedTestStorage()
        val message = "Prepare the renderer release\nKeep the complete multiline note, including naturally wrapped text and Unicode 漢字."
        val tail = "Unsealed progress note"
        fun action(name: String) = StableFallbackJsonTool(
            name, name = name, arguments = JsonObject(emptyMap()), result = JsonPrimitive("Done"),
        )
        stored.commit(StableUserMessage(listOf(ContentItem.InputText("Start"))), timestamp = Instant.fromEpochSeconds(1))
        val note = stored.appendMessageCommit(message, timestamp = Instant.fromEpochSeconds(2))
        stored.commit(action("First nested action"), timestamp = Instant.fromEpochSeconds(3))
        stored.commit(action("Second nested action"), timestamp = Instant.fromEpochSeconds(4))
        stored.commit(
            StableAssistantMessage(listOf(ContentItem.OutputText("Sealed work"))),
            timestamp = Instant.fromEpochSeconds(5),
        )
        val unsealed = stored.appendMessageCommit(tail, timestamp = Instant.fromEpochSeconds(6))
        stored.commit(action("Flat tail action"), timestamp = Instant.fromEpochSeconds(7))

        val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val model = createAgentHistoryViewModel(
            AgentHistorySource(stored, MutableStateFlow(stored.latestIndex())), owner, MutableStateFlow(false),
        )
        val menuTargets = mutableListOf<Pair<Int, HistoryItemViewModel>>()
        val menuActions = mutableListOf<Pair<String, Int>>()
        var menu by mutableStateOf<Pair<Int, ApplicationHistoryMenuPlacement>?>(null)
        var scene: OffscreenScene? = null
        try {
            withTimeout(5_000) { model.loadState.first { it == AgentHistoryLoadState.Ready } }
            val rendered = OffscreenScene.create(width = 280) {
                AgentHistoryContent(
                    model,
                    rememberComposeHistoryListRenderer(
                        remember { ComposeHistoryViewState() },
                        onOpenContextMenu = { _, index, item, placement ->
                            menuTargets += index to item
                            menu = index to placement
                        },
                    ),
                )
                val renderer = rememberComposeApplicationMenuRenderer()
                menu?.let { (index, placement) ->
                    renderer.History(
                        placement,
                        applicationHistoryMenuEntries(
                            index, null,
                            onRevert = { menuActions += "revert" to index; menu = null },
                            onFork = { menuActions += "fork" to index; menu = null },
                            onRevertAndEdit = null,
                        ),
                        onDismiss = { menu = null },
                    )
                }
            }.also { scene = it }
            val group = "History group: Take 2 actions"
            val disclosure = "History commit: $message"
            val firstWork = "First nested action"
            fun guideCount(tag: String) = rendered.nodes().count { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
            fun heading() = rendered.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(disclosure) == true
            }
            fun layout(value: String) = mutableListOf<TextLayoutResult>().also { result ->
                assertTrue(assertNotNull(rendered.text(value).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(result))
            }.single()
            rendered.settle { rendered.hasDescription(group) && rendered.hasText(tail) && rendered.hasText("Flat tail action") }
            val tailDescription = "History commit: $tail"
            fun tailDisclosure() = rendered.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(tailDescription) == true
            }.config.getOrNull(SemanticsProperties.StateDescription)
            assertEquals("Expanded", tailDisclosure())
            assertTrue(rendered.hasText("1 action +1s"))
            assertEquals(1, guideCount("history-open-commit-guide"))
            assertFalse(rendered.hasText(message))
            assertEquals(0, guideCount("history-workgroup-guide"))
            rendered.clickDescription(tailDescription)
            rendered.settle { tailDisclosure() == "Collapsed" && !rendered.hasText("Flat tail action") }
            assertEquals(0, guideCount("history-open-commit-guide"))
            rendered.clickDescription(tailDescription)
            rendered.settle { tailDisclosure() == "Expanded" && rendered.hasText("Flat tail action") }
            rendered.contextText(tail)
            rendered.settle { menuTargets.size == 1 }
            assertEquals(unsealed.index, menuTargets.single().first)
            assertTrue(assertIs<MessageCommitHistoryItemState.Open>(
                assertIs<MessageCommitHistoryItemViewModel>(menuTargets.single().second).state.value,
            ).expanded)
            rendered.escape()
            rendered.settle { menu == null }

            rendered.clickDescription(group)
            rendered.settle { rendered.hasDescription(disclosure) }
            assertEquals(1, guideCount("history-workgroup-guide"))
            assertEquals(0, guideCount("history-message-commit-guide"))
            val rootLeft = rendered.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History entry ${unsealed.index}") == true
            }.boundsInRoot.left
            assertEquals(16f, heading().boundsInRoot.left - rootLeft, 1f)
            fun indicatorBounds() = rendered.nodes().single {
                it.config.getOrNull(SemanticsProperties.TestTag) == "history-message-commit-disclosure" &&
                    it.boundsInRoot.left > rootLeft + 16f
            }.boundsInRoot
            val indicator = indicatorBounds()
            assertEquals(12f, indicator.width, 1f)
            assertEquals(29.5f + .5f, indicator.center.x - rootLeft, 1f)
            val groupHeading = rendered.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(group) == true
            }
            assertEquals(13.5f + .5f, groupHeading.boundsInRoot.left + 8f + 6f - rootLeft, 1f)
            val foldedMessage = message.replace('\n', ' ')
            val collapsed = layout(foldedMessage)
            assertEquals(1, collapsed.lineCount)
            assertEquals(1, collapsed.layoutInput.maxLines)
            assertEquals(TextOverflow.Ellipsis, collapsed.layoutInput.overflow)
            assertTrue(collapsed.hasVisualOverflow)
            assertTrue(collapsed.getLineEnd(0, visibleEnd = true) < foldedMessage.length)
            val metadata = "2 actions +2s"
            assertEquals(8f, heading().boundsInRoot.right - rendered.text(metadata).boundsInRoot.right, 2f)
            assertFalse(rendered.hasText(firstWork))
            rendered.clickDescription(disclosure)
            rendered.settle { rendered.hasText(firstWork) && rendered.hasText("Second nested action") }
            assertEquals(2, guideCount("history-message-commit-guide"))
            val expanded = layout(message)
            assertEquals(message, expanded.layoutInput.text.text)
            assertTrue(expanded.lineCount > 2, "The explicit second line should also soft-wrap at this width.")
            assertFalse(expanded.hasVisualOverflow)
            assertEquals(indicatorBounds().center.y, rendered.text(metadata).boundsInRoot.center.y, 1f)
            assertEquals(16f, rendered.text(firstWork).boundsInRoot.left - rendered.text("Flat tail action").boundsInRoot.left, 1f)
            assertTrue(rendered.text(message).boundsInRoot.bottom <= rendered.text(firstWork).boundsInRoot.top)

            // The heading and each child keep separate anchors, even after disclosure.
            rendered.contextText(message)
            rendered.settle { rendered.hasText("Revert to here") && rendered.hasText("Fork from here") }
            rendered.click("Revert to here")
            rendered.settle { menu == null }
            rendered.contextText(firstWork)
            rendered.settle { rendered.hasText("Fork from here") }
            rendered.click("Fork from here")
            rendered.settle { menu == null }
            val (index, item) = menuTargets[1]
            assertEquals(note.index, index)
            val commit = assertIs<MessageCommitHistoryItemViewModel>(item)
            assertEquals(note.index, commit.commitIndex)
            assertEquals(note.index + 1, menuTargets.last().first)
            assertEquals(listOf("revert" to note.index, "fork" to note.index + 1), menuActions)
            rendered.clickDescription(disclosure)
            rendered.settle { !rendered.hasText(firstWork) }
            assertEquals(MessageCommitHistoryItemState.Collapsed, commit.state.value)
            rendered.clickDescription(group)
            rendered.settle { !rendered.hasText(message) && rendered.hasText(tail) }
            assertTrue(rendered.hasText("Flat tail action"))
        } finally {
            scene?.close()
            model.close()
            owner.coroutineContext.job.cancelAndJoin()
        }
    } }

    test("open note guides nest pending and nonfinal output but not final output, retries or read failures") { offscreenTest {
        val stored = initializedTestStorage()
        val note = stored.appendMessageCommit("Current step")
        stored.commit(StableFallbackJsonTool(
            "stored", name = "Stored action", arguments = JsonObject(emptyMap()), result = JsonPrimitive("Done"),
        ))
        stored.commit(StableRetry(1, "Independent retry"))
        val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val base = createAgentHistoryViewModel(
            AgentHistorySource(stored, MutableStateFlow(stored.latestIndex())), owner, MutableStateFlow(false),
        )
        val stream = TurnStream(RevertClock(0), TurnClock(1), "open-note", note.index)
        val streaming = MutableStateFlow<HistoryStreamingItem?>(HistoryStreamingItem.Started)
        val displayed = object : AgentHistoryViewModel by base {
            override val presentation = null
            override val streamingItem = streaming
            override val pendingTools = MutableStateFlow<List<PendingRecord>>(
                listOf(PendingAcpToolCall("pending", title = "Pending action", kind = "execute")),
            )
            override val pendingToolsFailure = MutableStateFlow(
                HistoryReadFailure(IllegalStateException("Read diagnostic")),
            )
        }
        var scene: OffscreenScene? = null
        try {
            withTimeout(5_000) { base.loadState.first { it == AgentHistoryLoadState.Ready } }
            val rendered = OffscreenScene.create(width = 500, height = 500) {
                AgentHistoryContent(displayed, rememberComposeHistoryListRenderer(remember { ComposeHistoryViewState() }))
            }.also { scene = it }
            val description = "History commit: Current step"
            val diagnostic = "Could not read pending tools: Read diagnostic"
            val pending = "History tool: Pending action"
            fun guides() = rendered.nodes().filter {
                it.config.getOrNull(SemanticsProperties.TestTag) == "history-open-commit-guide"
            }.map { it.id }.toSet()
            fun hasGuide(value: String) = generateSequence(rendered.text(value)) { it.parent }.any { it.id in guides() }
            rendered.settle { rendered.hasText("Starting response…") && rendered.hasDescription(pending) &&
                rendered.hasText(diagnostic) && rendered.hasText("Independent retry") && rendered.hasText("Stored action") }
            assertEquals(3, guides().size)
            assertTrue(hasGuide("Stored action"))
            assertTrue(hasGuide("Starting response…"))
            assertFalse(hasGuide("Independent retry"))
            assertFalse(hasGuide(diagnostic))
            rendered.clickDescription(description)
            rendered.settle { !rendered.hasText("Stored action") && !rendered.hasDescription(pending) &&
                !rendered.hasText("Starting response…") }
            assertTrue(rendered.hasText("Independent retry"))
            assertTrue(rendered.hasText(diagnostic))
            assertEquals(0, guides().size)

            streaming.value = HistoryStreamingItem.Output(
                HistoryStreamingKind.Message, MutableSharedFlow(),
                HistoryStreamingOutput(stream, listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "Visible final reply"))),
            )
            rendered.settle { rendered.hasText("Visible final reply") }
            assertFalse(hasGuide("Visible final reply"))
            rendered.clickDescription(description)
            rendered.settle { rendered.hasDescription(pending) && rendered.hasText("Stored action") }
            assertEquals(2, guides().size)
            assertFalse(hasGuide("Visible final reply"))
            streaming.value = HistoryStreamingItem.Output(
                HistoryStreamingKind.Message, MutableSharedFlow(),
                HistoryStreamingOutput(stream, listOf(HistoryStreamingPart.Message(0u, MessagePhase.Commentary, "Nested commentary"))),
            )
            rendered.settle { rendered.hasText("Nested commentary") }
            assertEquals(3, guides().size)
            assertTrue(hasGuide("Nested commentary"))
        } finally {
            scene?.close()
            base.close()
            owner.coroutineContext.job.cancelAndJoin()
        }
    } }

    test("real History owner pages around a raster viewport and acknowledges exact item and Latest effects") { offscreenTest {
        val stored = initializedTestStorage()
        for (index in 1..640) {
            stored.commit(
                StableUserMessage(listOf(ContentItem.InputText("Offscreen history $index"))),
                timestamp = Instant.fromEpochMilliseconds(index * 1_000L),
            )
        }
        val reads = mutableListOf<Int>()
        val source = object : KodexAgentStorage by stored {
            override suspend fun getFirstCommitsIn(
                range: IntRange,
                types: Set<AgentCommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> = stored.getFirstCommitsIn(range, types, limit, expectedRevertClock).also { result ->
                if (types == AgentCommitType.IndexTypes) {
                    reads += result.map { it.index }
                }
            }

            override suspend fun getLastCommitsIn(
                range: IntRange,
                types: Set<AgentCommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> = stored.getLastCommitsIn(range, types, limit, expectedRevertClock).also { result ->
                if (types == AgentCommitType.IndexTypes) {
                    reads += result.map { it.index }
                }
            }
        }
        val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val model = createAgentHistoryViewModel(
            AgentHistorySource(source, MutableStateFlow(640)),
            owner, MutableStateFlow(false),
        )
        var visible = emptyList<HistoryItemViewModel>()
        var reportedWindow: HistoryItemWindow? = null
        val acknowledgments = mutableListOf<HistoryScrollEffect>()
        val observed = object : AgentHistoryViewModel by model {
            override fun reportViewport(window: HistoryItemWindow, visibleItems: List<HistoryItemViewModel>) {
                reportedWindow = window
                visible = visibleItems
                model.reportViewport(window, visibleItems)
            }
            override fun acknowledgeScrollEffect(effect: HistoryScrollEffect) {
                assertSame(model.pendingScrollEffect.value, effect)
                assertEquals(model.historyItems.value.generation, effect.generation)
                acknowledgments += effect
                model.acknowledgeScrollEffect(effect)
            }
        }
        var output: OffscreenScene? = null
        try {
            val retained = FixtureHistoryListState(observed)
            var mounted by mutableStateOf(true)
            val rendered = OffscreenScene.create {
                if (mounted) FixtureHistoryList(observed, targetIndex = 1, state = retained)
                else UiText("Paused History fixture")
            }.also { output = it }
            rendered.settle("initial latest rows") { model.loadState.value == AgentHistoryLoadState.Ready && rendered.hasText("Offscreen history 640") }
            val initial = model.historyItems.value
            assertTrue(initial.size in 128..256)
            assertTrue(visible.size in 1..20)
            assertSame(initial, reportedWindow)
            assertTrue(reads.isNotEmpty() && reads.min() > 400, "Initial paint must not read all 640 payloads.")
            val originalChildren = List(initial.size) { initial.peek(it) }
                .filterIsInstance<MessageHistoryItemViewModel>().associateBy { it.index }
            val position = rendered.text("Offscreen history 640").boundsInRoot.center
            for (step in 1..100) {
                rendered.scene.sendPointerEvent(
                    PointerEventType.Scroll, position, scrollDelta = Offset(0f, -800f),
                )
                rendered.advance()
                delay(1)
                if (visible.filterIsInstance<MessageHistoryItemViewModel>().any { it.index < 380 }) break
            }
            rendered.settle("wheel-driven older window") {
                visible.filterIsInstance<MessageHistoryItemViewModel>().any { it.index < 380 } &&
                    model.loadState.value == AgentHistoryLoadState.Ready
            }
            val older = model.historyItems.value
            assertTrue(older.hasNewer)
            assertFalse(model.followsLatest.value)
            assertTrue(older.size <= 256 && visible.size in 1..20)
            List(older.size) { older.peek(it) }.filterIsInstance<MessageHistoryItemViewModel>().forEach { item ->
                originalChildren[item.index]?.let { assertSame(it, item, "Retained rows keep their exact child.") }
            }
            assertTrue(reads.min() < 380)

            val previousAnchor = visible.first()
            mounted = false
            rendered.settle("temporary History surface unmount") { rendered.hasText("Paused History fixture") && visible.isEmpty() }
            mounted = true
            rendered.settle("retained product widget anchor") { visible.any { it === previousAnchor } }
            assertFalse(model.followsLatest.value, "Remount must not replace the retained position with Latest.")

            rendered.click("Fixture seeded target")
            rendered.settle("exact first-index effect") { acknowledgments.isNotEmpty() && rendered.hasText("Offscreen history 1") }
            val exact = acknowledgments.last()
            assertEquals(1, assertIs<MessageHistoryItemViewModel>(
                assertIs<HistoryScrollTarget.Item>(exact.target).item,
            ).index)
            assertNull(model.pendingScrollEffect.value)
            assertTrue(visible.filterIsInstance<MessageHistoryItemViewModel>().any { it.index == 1 })

            rendered.click("Fixture Latest")
            rendered.settle("Latest effect") { acknowledgments.size == 2 && rendered.hasText("Offscreen history 640") }
            assertSame(HistoryScrollTarget.Latest, acknowledgments.last().target)
            assertNull(model.pendingScrollEffect.value)
            assertTrue(model.followsLatest.value && !model.historyItems.value.hasNewer)
            assertTrue(model.historyItems.value.size <= 256)

            rendered.close()
            output = null
            assertTrue(visible.isEmpty(), "Unmount reports an empty viewport without closing its borrowed owner.")
            model.requestScrollToStorageIndex(2)
            withTimeout(5_000) { while (model.pendingScrollEffect.value == null) delay(1) }
            assertIs<HistoryScrollTarget.Item>(model.pendingScrollEffect.value?.target)
        } finally {
            output?.close()
            model.close()
            owner.coroutineContext.job.cancelAndJoin()
        }
    } }

    test("product list shares transient order, exact prefixed scroll and destructive empty-window replacement") { offscreenTest {
        val stored = initializedTestStorage()
        stored.commit(
            StableUserMessage(listOf(ContentItem.InputText("Committed row"))),
            timestamp = Instant.fromEpochMilliseconds(1_000),
        )
        val latest = MutableStateFlow(1)
        val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val model = createAgentHistoryViewModel(
            AgentHistorySource(stored, latest), owner, MutableStateFlow(false),
        )
        val pending = MutableStateFlow<List<PendingRecord>>(listOf(
            PendingAcpToolCall("first", title = "Running first", kind = "first"),
            PendingAcpToolCall("second", title = "Running second", kind = "second"),
        ))
        val streaming = MutableStateFlow<HistoryStreamingItem?>(HistoryStreamingItem.Started)
        val displayed = object : AgentHistoryViewModel by model {
            override val pendingTools = pending
            override val streamingItem = streaming
            override val presentation = null
        }
        val diagnostics = FixtureHistoryListState(displayed)
        val scene = OffscreenScene.create { FixtureHistoryList(displayed, targetIndex = 1, state = diagnostics) }
        try {
            scene.settle("transient and committed rows") {
                scene.hasText("Starting response…") && scene.hasText("Committed row") &&
                    scene.hasDescription("History tool: Running first") && scene.hasDescription("History tool: Running second")
            }
            fun toolY(name: String): Float = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History tool: Running $name") == true
            }.boundsInWindow.center.y
            assertTrue(scene.text("Starting response…").boundsInWindow.center.y > toolY("second"))
            assertTrue(toolY("second") > toolY("first"))
            assertTrue(toolY("first") > scene.text("Committed row").boundsInWindow.center.y)
            scene.click("Fixture seeded target")
            scene.settle("exact item after transient prefix") { diagnostics.acknowledgments == 1 && model.pendingScrollEffect.value == null }
            scene.click("Fixture Latest")
            scene.settle("exact newest transient key") { diagnostics.acknowledgments == 2 && model.pendingScrollEffect.value == null }
            pending.value = emptyList()
            streaming.value = null
            scene.settle { !scene.hasText("Starting response…") && !scene.hasDescription("History tool: Running first") }
            val generation = model.historyItems.value.generation
            stored.revert(1)
            latest.value = 0
            scene.settle("replacement uses a new bounded window") {
                model.loadState.value == AgentHistoryLoadState.Ready && model.historyItems.value.generation > generation &&
                    scene.hasText("No conversation history items")
            }
            assertFalse(scene.hasText("Committed row"))
            scene.click("Fixture Latest")
            scene.settle("empty newest marker acknowledgment") { diagnostics.acknowledgments == 3 && model.pendingScrollEffect.value == null }
            scene.frame()
        } finally {
            scene.close()
            model.close()
            owner.coroutineContext.job.cancelAndJoin()
        }
    } }
}

@Composable
private fun FixtureHistoryList(
    model: AgentHistoryViewModel, targetIndex: Int? = null, state: FixtureHistoryListState? = null,
) {
    val diagnostics = state ?: remember(model) { FixtureHistoryListState(model) }
    check(diagnostics.model === model)
    Box(Modifier.fillMaxWidth().height(300.dp)) {
        AgentHistoryContent(diagnostics.observed, rememberComposeHistoryListRenderer(diagnostics.view))
    }
    UiActions {
        UiAction("Fixture Latest", onClick = model::requestScrollToLatest)
        if (targetIndex != null) UiAction("Fixture seeded target", onClick = { model.requestScrollToStorageIndex(targetIndex) })
    }
}

private class FixtureHistoryListState(val model: AgentHistoryViewModel) {
    val view = ComposeHistoryViewState()
    var visible by mutableStateOf(emptyList<HistoryItemViewModel>())
    var acknowledgments by mutableIntStateOf(0)
    val observed = object : AgentHistoryViewModel by model {
        override fun reportViewport(window: HistoryItemWindow, visibleItems: List<HistoryItemViewModel>) {
            visible = visibleItems
            model.reportViewport(window, visibleItems)
        }
        override fun acknowledgeScrollEffect(effect: HistoryScrollEffect) {
            val exact = model.pendingScrollEffect.value === effect
            model.acknowledgeScrollEffect(effect)
            if (exact && model.pendingScrollEffect.value !== effect) acknowledgments++
        }
    }
}
