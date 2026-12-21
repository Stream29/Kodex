@file:OptIn(
    androidx.compose.ui.InternalComposeUiApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.window.ComposeViewport
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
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
import io.github.stream29.kodex.app.history.contract.item.HistoryMessageEvent
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemState as Note
import io.github.stream29.kodex.app.history.contract.item.ProgressNoteHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemHeader
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.app.ui.WithBrowserComponentRenderers
import io.github.stream29.kodex.app.ui.WithBrowserFocusHost
import io.github.stream29.kodex.cli.history.AgentHistoryContent
import io.github.stream29.kodex.cli.history.HistoryListRenderer
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.PlanItemArg
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.wasm.onWasmReady
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLDivElement
import org.w3c.dom.HTMLElement
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val historyStreamingScrollStabilityTest by testSuite {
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

    test("streaming AssistantMarkdownText settles wrapped height in one frame with zero height creep over 20 frames") {
        withContext(Dispatchers.Default) {
            awaitStabilityWasmReady()
            val streamHost = AssistantStreamingMarkdownHost()
            var markdown by mutableStateOf("Single line streaming prefix.")
            var measuredHeight = 0

            val scene = ImageComposeScene(width = 480, height = 800, density = Density(1f)) {
                WithBrowserComponentRenderers {
                    MaterialTheme {
                        Box(Modifier.fillMaxWidth().onGloballyPositioned { measuredHeight = it.size.height }) {
                            AssistantMarkdownText(markdown, streamingHost = streamHost)
                        }
                    }
                }
            }
            var frame = 0L
            try {
                repeat(4) {
                    frame += 16_000_000L
                    scene.render(frame).close()
                }
                val initialHeight = measuredHeight
                assertTrue(initialHeight > 0, "Initial Markdown height must be positive: $initialHeight")

                markdown = "Single line streaming prefix. " +
                    List(42) { "wrappedToken$it" }.joinToString(" ") +
                    "\n\nSecond paragraph with **bold emphasis** and `inline_code` forcing additional wrapped lines across the viewport."

                val heights = mutableListOf<Int>()
                repeat(24) {
                    frame += 16_000_000L
                    scene.render(frame).close()
                    heights += measuredHeight
                }

                val firstChanged = heights.indexOfFirst { it != initialHeight }
                assertTrue(firstChanged in 0..2, "Expected wrapped height change within 2 frames, got idx=$firstChanged heights=$heights")
                val targetHeight = heights[firstChanged]
                assertTrue(targetHeight > initialHeight + 60, "Expected substantial multi-line growth: $initialHeight -> $targetHeight")

                val afterGrowth = heights.subList(firstChanged + 1, firstChanged + 21)
                assertTrue(
                    afterGrowth.all { it == targetHeight },
                    "Expected 0px height creep across 20 subsequent frames after target=$targetHeight, got $afterGrowth",
                )
            } finally {
                scene.close()
            }
        }
    }

    test("real ComposeViewport WebGL Scene D holds zero reading-depth jitter per rAF while bottom streaming Message grows") {
        val items = (1L..12L).map { idx ->
            stabilityAssistantMessage(
                index = 13L - idx,
                text = "Committed message #${13L - idx}\n\n" +
                    List(4) { "Line $it of committed history for WebGL viewport depth." }.joinToString("\n"),
            )
        }
        val window = StabilityTestWindow(
            items = items,
            keys = items.map { it.rowKey },
            depths = List(items.size) { 0 },
        )
        val model = StabilityTestHistoryModel(window)
        val stream = streamOf("webgl-scene-d")
        var streamingText = List(26) {
            "Initial streaming paragraph $it with enough content to exceed the viewport height cleanly."
        }.joinToString("\n\n")
        model.streamingItem.value = outputOf(stream, HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, streamingText))
        val viewState = ComposeHistoryViewState()

        var recording = false
        var baselineDTop = 0
        var drawFrames = 0
        val jitterSamples = mutableListOf<String>()

        fun recordDrawFrame(source: String) {
            if (!recording) return
            drawFrames++
            val anchor = viewState.list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }
            if (anchor == null) {
                jitterSamples += "$source: missing index=0 anchor"
                return
            }
            val dTop = anchor.size + anchor.offset
            if (dTop != baselineDTop) {
                jitterSamples += "$source: dTop=$dTop expected=$baselineDTop (size=${anchor.size} offset=${anchor.offset} scrollOff=${viewState.list.firstVisibleItemScrollOffset})"
            }
        }

        withStabilityBrowserViewport(
            content = {
                val follows by model.followsLatest.collectAsState()
                ComposeSessionPageLayout(description = "Agent page") {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .layoutId(SessionHistoryRegion)
                            .semantics { contentDescription = SessionHistoryRegion }
                            .drawWithContent {
                                drawContent()
                                recordDrawFrame("draw")
                            },
                    ) {
                        AgentHistoryContent(model, rememberComposeHistoryListRenderer(viewState))
                    }
                    ComposeHistorySeparator(
                        label = "Running",
                        showScrollToLatest = !follows,
                        actionDescription = "Scroll to latest",
                        onScrollToLatest = {},
                    )
                }
            },
        ) {
            assertTrue(
                waitUntilStability { viewState.list.layoutInfo.visibleItemsInfo.any { it.index == 0 } },
                "Initial streaming row did not lay out in ComposeViewport",
            )
            model.followsLatest.value = false
            viewState.list.requestScrollToItem(0, 150)
            assertTrue(
                waitUntilStability {
                    viewState.list.firstVisibleItemIndex == 0 &&
                        viewState.list.firstVisibleItemScrollOffset == 150 &&
                        viewState.list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }?.offset == -150
                },
                "Viewport did not settle at (0, 150): idx=${viewState.list.firstVisibleItemIndex} off=${viewState.list.firstVisibleItemScrollOffset}",
            )
            pumpStabilityFrames(3)

            val initialAnchor = assertNotNull(viewState.list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 })
            val initialSize = initialAnchor.size
            baselineDTop = initialAnchor.size + initialAnchor.offset
            recording = true

            repeat(16) { step ->
                streamingText += "\n\nStreaming delta paragraph $step with wrapped text that increases the bottom anchor row height in WebGL."
                model.streamingItem.value = outputOf(stream, HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, streamingText))
                nextStabilityFrame()
                recordDrawFrame("raf-$step")
            }
            pumpStabilityFrames(4)
            recording = false

            val finalAnchor = assertNotNull(viewState.list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 })
            assertTrue(drawFrames >= 16, "Expected >=16 observed WebGL draw/rAF frames, got $drawFrames")
            assertTrue(
                finalAnchor.size > initialSize + 300,
                "Expected streaming Message to grow by >300px: $initialSize -> ${finalAnchor.size}",
            )
            assertEquals(emptyList(), jitterSamples, "Detected same-frame reading-depth jitter in Scene D: $jitterSamples")
            assertEquals(0, viewState.list.firstVisibleItemIndex)
            assertFalse(model.followsLatest.value)
        }
    }

    test("real ComposeViewport WebGL Scene E keeps zero displacement on all visible committed rows above growing streaming Reasoning") {
        val openNote = stabilityProgressNote(
            commitIndex = 12L,
            message = "Active phase note",
            state = Note.Open(expanded = true, hasLiveTail = true),
        )
        val openGroup = stabilityWorkGroup(
            itemCount = 2,
            progressNoteCount = 1,
            state = WorkGroupHistoryItemState.Open(expanded = true, committedWorkCount = 2, progressNoteCount = 1, elapsed = 2.seconds),
        )
        val completedTool = stabilityTool(index = 10L, summary = "Run verification checks", status = "completed")
        val markdownMessages = (9L downTo 1L).map { idx ->
            stabilityAssistantMessage(
                index = idx,
                text = "Committed markdown #$idx with **bold** and `code`.\n\nSecond paragraph line for committed row $idx.",
            )
        }
        val committedItems: List<HistoryItemViewModel> = listOf(openNote, openGroup, completedTool) + markdownMessages
        val committedKeys = listOf(
            HistoryRowKey(12L, 0),
            HistoryRowKey.openWorkGroup(HistoryPosition(11L, 0)),
            HistoryRowKey(10L, 0),
        ) + markdownMessages.map { it.rowKey }
        val committedDepths = listOf(1, 0, 0) + List(markdownMessages.size) { 0 }
        val window = StabilityTestWindow(
            items = committedItems,
            keys = committedKeys,
            depths = committedDepths,
            liveTailState = HistoryLiveTailState(visible = true, depth = 2),
        )
        val model = StabilityTestHistoryModel(window)
        val stream = streamOf("webgl-scene-e")
        var reasoningText = "Initial reasoning line 1\n\nInitial reasoning line 2 for depth-2 live tail."
        val tallMessageText = List(16) { "Offscreen trailing message paragraph $it." }.joinToString("\n\n")
        model.streamingItem.value = outputOf(
            stream,
            HistoryStreamingPart.Reasoning(0u, reasoningText),
            HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, tallMessageText),
        )
        val viewState = ComposeHistoryViewState()

        var recording = false
        var baselineReasoningDTop = 0
        var baselineCommittedOffsets = emptyMap<Any, Int>()
        val displacements = mutableListOf<String>()

        fun checkFrame(tag: String) {
            if (!recording) return
            val visible = viewState.list.layoutInfo.visibleItemsInfo
            val reasoning = visible.firstOrNull { it.index == 1 }
            if (reasoning == null) {
                displacements += "$tag: missing index=1 reasoning anchor"
                return
            }
            val dTop = reasoning.size + reasoning.offset
            if (dTop != baselineReasoningDTop) {
                displacements += "$tag: reasoning dTop=$dTop expected=$baselineReasoningDTop (size=${reasoning.size} off=${reasoning.offset})"
            }
            val currentOffsets = visible.filter { it.index >= 2 }.associate { it.key to it.offset }
            for ((key, expectedOffset) in baselineCommittedOffsets) {
                val actual = currentOffsets[key]
                if (actual != expectedOffset) {
                    displacements += "$tag: committed row $key moved $expectedOffset -> $actual"
                }
            }
        }

        withStabilityBrowserViewport(
            content = {
                val follows by model.followsLatest.collectAsState()
                ComposeSessionPageLayout(description = "Agent page") {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .layoutId(SessionHistoryRegion)
                            .semantics { contentDescription = SessionHistoryRegion }
                            .drawWithContent {
                                drawContent()
                                checkFrame("draw")
                            },
                    ) {
                        AgentHistoryContent(model, rememberComposeHistoryListRenderer(viewState))
                    }
                    ComposeHistorySeparator(
                        label = "Running",
                        showScrollToLatest = !follows,
                        actionDescription = "Scroll to latest",
                        onScrollToLatest = {},
                    )
                }
            },
        ) {
            assertTrue(
                waitUntilStability { viewState.list.layoutInfo.visibleItemsInfo.isNotEmpty() },
                "Scene E list did not lay out in ComposeViewport",
            )
            model.followsLatest.value = false
            viewState.list.requestScrollToItem(1, 10)
            assertTrue(
                waitUntilStability {
                    viewState.list.firstVisibleItemIndex == 1 &&
                        viewState.list.firstVisibleItemScrollOffset == 10 &&
                        viewState.list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 1 }?.offset == -10
                },
                "Scene E did not settle at (1, 10): idx=${viewState.list.firstVisibleItemIndex} off=${viewState.list.firstVisibleItemScrollOffset}",
            )
            pumpStabilityFrames(3)

            val initialVisible = viewState.list.layoutInfo.visibleItemsInfo
            assertTrue(initialVisible.none { it.index == 0 }, "Streaming Message at index 0 should be offscreen")
            val initialReasoning = assertNotNull(initialVisible.firstOrNull { it.index == 1 })
            val initialReasoningSize = initialReasoning.size
            baselineReasoningDTop = initialReasoning.size + initialReasoning.offset
            baselineCommittedOffsets = initialVisible.filter { it.index >= 2 }.associate { it.key to it.offset }
            assertTrue(
                baselineCommittedOffsets.size >= 4,
                "Expected >=4 visible committed rows (ProgressNote, WorkGroup, Tool, Markdown), got ${baselineCommittedOffsets.size}",
            )

            recording = true
            repeat(12) { step ->
                reasoningText += "\n\nReasoning delta $step expanding live reasoning height while committed rows above stay frozen."
                model.streamingItem.value = outputOf(
                    stream,
                    HistoryStreamingPart.Reasoning(0u, reasoningText),
                    HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, tallMessageText),
                )
                nextStabilityFrame()
                checkFrame("raf-$step")
            }
            pumpStabilityFrames(4)
            recording = false

            val finalReasoning = assertNotNull(viewState.list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 1 })
            assertTrue(
                finalReasoning.size > initialReasoningSize + 100,
                "Expected streaming Reasoning to grow by >100px: $initialReasoningSize -> ${finalReasoning.size}",
            )
            assertEquals(emptyList(), displacements, "Detected committed-row displacement in Scene E: $displacements")
        }
    }

    test("SideEffect preserves surviving live-tail anchor across window updates and large prefix shifts, and falls back only when live-tail disappears") {
        withContext(Dispatchers.Default) {
            awaitStabilityWasmReady()
            val baseCommitted = (10L downTo 1L).map { idx ->
                stabilityAssistantMessage(
                    index = idx,
                    text = "Committed base #$idx\n\nParagraph content for item $idx.",
                )
            }
            val initialWindow = StabilityTestWindow(
                items = baseCommitted,
                keys = baseCommitted.map { it.rowKey },
                depths = List(baseCommitted.size) { 0 },
            )
            val model = StabilityTestHistoryModel(initialWindow)
            val stream = streamOf("scene-g")
            val tallStreamingText = List(36) {
                "Tall live streaming paragraph $it keeping anchor row over 1000px high."
            }.joinToString("\n\n")
            model.streamingItem.value = outputOf(stream, HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, tallStreamingText))
            val viewState = ComposeHistoryViewState()

            val scene = ImageComposeScene(width = 800, height = 640, density = Density(1f)) {
                WithBrowserComponentRenderers {
                    MaterialTheme {
                        AgentHistoryContent(model, rememberComposeHistoryListRenderer(viewState))
                    }
                }
            }
            var frame = 0L
            fun pump(count: Int = 3) {
                repeat(count) {
                    frame += 16_000_000L
                    scene.render(frame).close()
                }
            }
            try {
                pump(4)
                model.followsLatest.value = false
                viewState.list.requestScrollToItem(0, 150)
                pump(4)

                val beforeAnchor = assertNotNull(viewState.list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 })
                val liveKey = beforeAnchor.key
                val beforeDTop = beforeAnchor.size + beforeAnchor.offset
                assertEquals(0, viewState.list.firstVisibleItemIndex)
                assertEquals(150, viewState.list.firstVisibleItemScrollOffset)

                // Scene G: prepend 5 newly committed rows while live streaming row survives -> must NOT jump to (5, 0)!
                val prepended = (15L downTo 11L).map { idx ->
                    stabilityAssistantMessage(index = idx, text = "Newly committed #$idx\n\nAdded while reading live tail.")
                }
                val updatedItems = prepended + baseCommitted
                val window2 = StabilityTestWindow(
                    items = updatedItems,
                    keys = updatedItems.map { it.rowKey },
                    depths = List(updatedItems.size) { 0 },
                )
                model.historyItems.value = window2
                pump(4)

                val afterAnchor = assertNotNull(viewState.list.layoutInfo.visibleItemsInfo.firstOrNull {
                    it.index == viewState.list.firstVisibleItemIndex
                })
                assertEquals(liveKey, afterAnchor.key, "Surviving live-tail key must remain anchored after window update")
                assertEquals(0, viewState.list.firstVisibleItemIndex)
                assertEquals(150, viewState.list.firstVisibleItemScrollOffset)
                assertEquals(beforeDTop, afterAnchor.size + afterAnchor.offset)

                // Large prefix shift (>= 90): add 95 newer streaming message segments in front of part 0u while updating window.
                val shiftedParts = buildList {
                    add(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, tallStreamingText))
                    for (i in 1..95) {
                        add(HistoryStreamingPart.Message(i.toUInt(), MessagePhase.Commentary, "Prefix segment #$i"))
                    }
                }
                model.streamingItem.value = outputOf(stream, *shiftedParts.toTypedArray())
                model.historyItems.value = StabilityTestWindow(
                    items = updatedItems,
                    keys = updatedItems.map { it.rowKey },
                    depths = List(updatedItems.size) { 0 },
                )
                pump(4)

                val shiftedAnchor = assertNotNull(viewState.list.layoutInfo.visibleItemsInfo.firstOrNull {
                    it.index == viewState.list.firstVisibleItemIndex
                })
                assertEquals(liveKey, shiftedAnchor.key, "Live-tail anchor must survive >=90 prefix shift via explicit requestScrollToItem")
                assertEquals(95, viewState.list.firstVisibleItemIndex)
                assertEquals(150, viewState.list.firstVisibleItemScrollOffset)

                // Restore single short streaming row so committed items are visible above it, then remove live tail via hasNewer = true.
                // With Unowned liveTailState, Reasoning produces [0=Message, 1=Reasoning, 2=StandaloneWorkGroupHeading, 3+=Committed].
                val shortStream = streamOf("scene-g-fallback")
                model.streamingItem.value = outputOf(
                    shortStream,
                    HistoryStreamingPart.Reasoning(0u, "Transient reasoning row above message"),
                    HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, "Transient message below reasoning"),
                )
                pump(4)
                viewState.list.requestScrollToItem(1, 10)
                pump(4)
                val visibleCommittedBeforeHasNewer = viewState.list.layoutInfo.visibleItemsInfo.firstOrNull { it.index >= 3 }
                assertNotNull(visibleCommittedBeforeHasNewer, "Expected committed row visible above live-tail reasoning and heading")
                val expectedFallbackKey = visibleCommittedBeforeHasNewer.key

                // Flip hasNewer -> true: live-tail disappears (first.key !in newPrefixKeys) -> falls back to visible committed row.
                model.historyItems.value = window2.copyWith(hasNewer = true)
                pump(4)
                val fallbackAfterHasNewer = assertNotNull(viewState.list.layoutInfo.visibleItemsInfo.firstOrNull {
                    it.index == viewState.list.firstVisibleItemIndex
                })
                assertEquals(expectedFallbackKey, fallbackAfterHasNewer.key, "Must fall back to visible committed row when hasNewer hides live tail")
                assertEquals(0, viewState.list.firstVisibleItemScrollOffset)

                // Re-enable live tail, anchor on streaming message with committed rows visible above it, then commit/clear streaming.
                model.historyItems.value = window2.copyWith(hasNewer = false)
                model.streamingItem.value = outputOf(
                    streamOf("scene-g-commit"),
                    HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "Short streaming message about to commit."),
                )
                pump(4)
                viewState.list.requestScrollToItem(0, 10)
                pump(4)
                val visibleCommittedBeforeCommit = assertNotNull(viewState.list.layoutInfo.visibleItemsInfo.firstOrNull { it.index >= 1 })
                val expectedCommitFallbackKey = visibleCommittedBeforeCommit.key

                val committedFinal = stabilityAssistantMessage(index = 16L, text = "Short streaming message about to commit.")
                val postCommitItems = listOf(committedFinal) + updatedItems
                model.streamingItem.value = null
                model.historyItems.value = StabilityTestWindow(
                    items = postCommitItems,
                    keys = postCommitItems.map { it.rowKey },
                    depths = List(postCommitItems.size) { 0 },
                )
                pump(4)
                val fallbackAfterCommit = assertNotNull(viewState.list.layoutInfo.visibleItemsInfo.firstOrNull {
                    it.index == viewState.list.firstVisibleItemIndex
                })
                assertEquals(
                    expectedCommitFallbackKey,
                    fallbackAfterCommit.key,
                    "Must fall back to previously visible committed row when streaming row is replaced by a committed item",
                )
                assertEquals(1, viewState.list.firstVisibleItemIndex)
            } finally {
                scene.close()
            }
        }
    }

    test("ComposeSessionPageLayout active wheel scroll with streaming growth throws zero MeasureAndLayoutDelegate exceptions and keeps scroll animation active") {
        withContext(Dispatchers.Default) {
            awaitStabilityWasmReady()
            val items = (1L..12L).map { idx ->
                stabilityAssistantMessage(
                    index = 13L - idx,
                    text = "Committed message #${13L - idx}\n\n" +
                        List(4) { "Line $it of committed content for scroll space." }.joinToString("\n"),
                )
            }
            val window = StabilityTestWindow(
                items = items,
                keys = items.map { it.rowKey },
                depths = List(items.size) { 0 },
            )
            val model = StabilityTestHistoryModel(window)
            val stream = streamOf("wheel-repro")
            var streamingText = List(16) {
                "Streaming line $it with enough words to fill a tall live tail row."
            }.joinToString("\n\n")
            model.streamingItem.value = outputOf(stream, HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, streamingText))
            val viewState = ComposeHistoryViewState()

            val scene = ImageComposeScene(width = 900, height = 600, density = Density(1f)) {
                WithBrowserComponentRenderers {
                    MaterialTheme {
                        val follows by model.followsLatest.collectAsState()
                        ComposeSessionPageLayout(description = "Agent page") {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .layoutId(SessionHistoryRegion)
                                    .semantics { contentDescription = SessionHistoryRegion },
                            ) {
                                AgentHistoryContent(model, rememberComposeHistoryListRenderer(viewState))
                            }
                            ComposeHistorySeparator(
                                label = "Running",
                                showScrollToLatest = !follows,
                                actionDescription = "Scroll to latest",
                                onScrollToLatest = {},
                            )
                        }
                    }
                }
            }
            var frame = 0L
            try {
                repeat(4) {
                    frame += 16_000_000L
                    scene.render(frame).close()
                }
                var sawGrowthWhileInProgress = false
                var previousAnchorSize = viewState.list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }?.size ?: 0

                repeat(12) { step ->
                    scene.sendPointerEvent(
                        eventType = PointerEventType.Scroll,
                        position = Offset(450f, 300f),
                        scrollDelta = Offset(0f, -2f),
                        timeMillis = frame / 1_000_000L,
                    )
                    streamingText += "\n\nStreaming delta chunk $step adding multiple wrapped lines to grow the bottom anchor row."
                    model.streamingItem.value = outputOf(stream, HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, streamingText))
                    repeat(2) {
                        frame += 16_000_000L
                        scene.render(frame).close()
                        val anchor = viewState.list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }
                        if (anchor != null) {
                            if (anchor.size > previousAnchorSize && !model.followsLatest.value && viewState.list.isScrollInProgress) {
                                sawGrowthWhileInProgress = true
                            }
                            previousAnchorSize = anchor.size
                        }
                    }
                }
                assertFalse(model.followsLatest.value, "Wheel scroll should detach from bottom")
                assertTrue(
                    sawGrowthWhileInProgress,
                    "Expected at least one frame where streaming anchor grew while !followsLatest && isScrollInProgress == true",
                )
                assertTrue(
                    viewState.list.firstVisibleItemIndex > 0 || viewState.list.firstVisibleItemScrollOffset > 0,
                    "Expected upward scroll displacement",
                )
            } finally {
                scene.close()
            }
        }
    }

    test("ComposeHistorySeparator keeps constant 32dp height across showScrollToLatest toggle and streamingContentChanged skips redundant requestScrollToItem at (0, 0)") {
        withContext(Dispatchers.Default) {
            awaitStabilityWasmReady()
            var showButton by mutableStateOf(false)
            var separatorLabel by mutableStateOf<String?>("Running")
            var separatorHeight = 0

            val items = (1L..14L).map { idx ->
                stabilityAssistantMessage(
                    index = 15L - idx,
                    text = "History message #$idx\n\n" +
                        List(4) { "Line $it of message $idx ensuring scrollable overflow beyond viewport." }.joinToString("\n"),
                )
            }
            val window = StabilityTestWindow(
                items = items,
                keys = items.map { it.rowKey },
                depths = List(items.size) { 0 },
            )
            val model = StabilityTestHistoryModel(window)
            val stream = streamOf("separator-dedup")
            model.streamingItem.value = outputOf(
                stream,
                HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "Streaming content at bottom."),
            )
            val viewState = ComposeHistoryViewState()
            var capturedRenderer: HistoryListRenderer? = null
            var capturedScope: CoroutineScope? = null

            val scene = ImageComposeScene(width = 800, height = 600, density = Density(1f)) {
                WithBrowserComponentRenderers {
                    MaterialTheme {
                        capturedScope = rememberCoroutineScope()
                        val renderer = rememberComposeHistoryListRenderer(viewState)
                        capturedRenderer = renderer
                        ComposeSessionPageLayout(description = "Agent page") {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .layoutId(SessionHistoryRegion)
                                    .semantics { contentDescription = SessionHistoryRegion },
                            ) {
                                AgentHistoryContent(model, renderer)
                            }
                            Box(Modifier.fillMaxWidth().onGloballyPositioned { separatorHeight = it.size.height }) {
                                ComposeHistorySeparator(
                                    label = separatorLabel,
                                    showScrollToLatest = showButton,
                                    actionDescription = "Scroll to latest",
                                    onScrollToLatest = {},
                                )
                            }
                        }
                    }
                }
            }
            var frame = 0L
            fun pump(count: Int = 3) {
                repeat(count) {
                    frame += 16_000_000L
                    scene.render(frame).close()
                }
            }
            fun historyRegionHeight(): Float = scene.semanticsOwners
                .flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }
                .single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(SessionHistoryRegion) == true }
                .boundsInRoot.height

            try {
                pump(4)
                val heightFalse = historyRegionHeight()
                assertEquals(32, separatorHeight, "Separator height with showScrollToLatest=false must be 32px")

                showButton = true
                pump(3)
                val heightTrue = historyRegionHeight()
                assertEquals(32, separatorHeight, "Separator height with showScrollToLatest=true must stay 32px")
                assertEquals(0f, abs(heightTrue - heightFalse), "SessionHistoryRegion height must change by 0px")

                separatorLabel = null
                showButton = false
                pump(3)
                assertEquals(32, separatorHeight, "Separator height with label=null and showScrollToLatest=false must stay 32px")
                assertEquals(0f, abs(historyRegionHeight() - heightFalse), "SessionHistoryRegion height must stay invariant")

                // Verify streamingContentChanged skips redundant requestScrollToItem(0) when already at (0, 0).
                val renderer = assertNotNull(capturedRenderer)
                val scope = assertNotNull(capturedScope)
                assertEquals(0, viewState.list.firstVisibleItemIndex)
                assertEquals(0, viewState.list.firstVisibleItemScrollOffset)
                assertTrue(model.followsLatest.value)

                var activeScrollCancelled = false
                val holdScroll = scope.launch {
                    try {
                        viewState.list.scroll { awaitCancellation() }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        activeScrollCancelled = true
                        throw e
                    }
                }
                pump(2)
                assertTrue(viewState.list.isScrollInProgress, "Expected active scroll session before dedup check")

                // At (0, 0), streamingContentChanged must skip requestScrollToItem(0), so the active scroll is NOT cancelled.
                renderer.streamingContentChanged(model)
                pump(2)
                assertFalse(activeScrollCancelled, "streamingContentChanged at (0, 0) must not call redundant requestScrollToItem(0)")
                assertTrue(viewState.list.isScrollInProgress, "Active scroll gesture at (0, 0) must stay alive")

                holdScroll.cancel()
                pump(2)

                // Away from (0, 0) while followsLatest == true, streamingContentChanged must still call requestScrollToItem(0).
                viewState.list.requestScrollToItem(2, 20)
                pump(3)
                assertEquals(2, viewState.list.firstVisibleItemIndex)
                renderer.streamingContentChanged(model)
                pump(3)
                assertEquals(0, viewState.list.firstVisibleItemIndex)
                assertEquals(0, viewState.list.firstVisibleItemScrollOffset)
            } finally {
                scene.close()
            }
        }
    }

    test("offscreen streaming rows keep zero displacement across growth, duration ticks, hasNewer flips, and committed prepends (Scenes H and H2)") {
        withContext(Dispatchers.Default) {
            awaitStabilityWasmReady()
            val openNote = stabilityProgressNote(
                commitIndex = 12L,
                message = "Open progress note",
                state = Note.Open(expanded = true, hasLiveTail = true),
            )
            val openGroup = stabilityWorkGroup(
                itemCount = 2,
                progressNoteCount = 1,
                state = WorkGroupHistoryItemState.Open(expanded = true, committedWorkCount = 2, progressNoteCount = 1, elapsed = 3.seconds),
            )
            val tool = stabilityTool(index = 10L, summary = "Inspect logs", status = "completed")
            val messages = (9L downTo 1L).map { idx ->
                stabilityAssistantMessage(
                    index = idx,
                    text = "Offscreen control message #$idx\n\n" +
                        List(3) { "Control paragraph $it for message $idx." }.joinToString("\n"),
                )
            }
            var committedItems: List<HistoryItemViewModel> = listOf(openNote, openGroup, tool) + messages
            var committedKeys = listOf(
                HistoryRowKey(12L, 0),
                HistoryRowKey.openWorkGroup(HistoryPosition(11L, 0)),
                HistoryRowKey(10L, 0),
            ) + messages.map { it.rowKey }
            var committedDepths = listOf(1, 0, 0) + List(messages.size) { 0 }

            var window = StabilityTestWindow(
                items = committedItems,
                keys = committedKeys,
                depths = committedDepths,
                liveTailState = HistoryLiveTailState(visible = true, depth = 2),
            )
            val model = StabilityTestHistoryModel(window)
            val stream = streamOf("scene-h")
            var reasoningText = "Offscreen reasoning initial."
            var messageText = "Offscreen message initial."
            model.streamingItem.value = outputOf(
                stream,
                HistoryStreamingPart.Reasoning(0u, reasoningText),
                HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, messageText),
            )
            val viewState = ComposeHistoryViewState()

            val scene = ImageComposeScene(width = 880, height = 640, density = Density(1f)) {
                WithBrowserComponentRenderers {
                    MaterialTheme {
                        ComposeSessionPageLayout(description = "Agent page") {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .layoutId(SessionHistoryRegion)
                                    .semantics { contentDescription = SessionHistoryRegion },
                            ) {
                                AgentHistoryContent(model, rememberComposeHistoryListRenderer(viewState))
                            }
                        }
                    }
                }
            }
            var frame = 0L
            fun pump(count: Int = 3) {
                repeat(count) {
                    frame += 16_000_000L
                    scene.render(frame).close()
                }
            }
            try {
                pump(4)
                model.followsLatest.value = false
                // Index 0 = streaming Message, index 1 = streaming Reasoning, index 2+ = committed rows.
                viewState.list.requestScrollToItem(2, 10)
                pump(4)

                assertEquals(2, viewState.list.firstVisibleItemIndex)
                assertEquals(10, viewState.list.firstVisibleItemScrollOffset)
                assertTrue(viewState.list.layoutInfo.visibleItemsInfo.none { it.index < 2 }, "All streaming rows must be offscreen")
                val baselineOffsets = viewState.list.layoutInfo.visibleItemsInfo.associate { it.key to it.offset }
                assertTrue(baselineOffsets.size >= 4, "Expected >=4 visible committed rows in Scene H")

                // Scene H: grow both offscreen streaming rows and tick activeTurnDuration across 10 steps -> 0px displacement.
                repeat(10) { step ->
                    reasoningText += "\n\nOffscreen reasoning growth step $step."
                    messageText += "\n\nOffscreen message growth step $step with extra markdown text."
                    model.streamingItem.value = outputOf(
                        stream,
                        HistoryStreamingPart.Reasoning(0u, reasoningText),
                        HistoryStreamingPart.Message(1u, MessagePhase.FinalAnswer, messageText),
                    )
                    model.activeTurnDuration.value = (step + 1).seconds
                    pump(2)

                    assertEquals(2, viewState.list.firstVisibleItemIndex)
                    assertEquals(10, viewState.list.firstVisibleItemScrollOffset)
                    val currentOffsets = viewState.list.layoutInfo.visibleItemsInfo.associate { it.key to it.offset }
                    assertEquals(baselineOffsets, currentOffsets, "Scene H committed row offsets drifted at step $step")
                }

                // Scene H2: 3 rounds of hasNewer flips + prepending newly committed rows -> 0px displacement on all anchored rows.
                var nextCommitIndex = 13L
                repeat(3) { round ->
                    window = window.copyWith(hasNewer = true)
                    model.historyItems.value = window
                    pump(3)
                    val offsetsDetached = viewState.list.layoutInfo.visibleItemsInfo.associate { it.key to it.offset }
                    for ((key, expectedOffset) in baselineOffsets) {
                        assertEquals(expectedOffset, offsetsDetached[key], "Scene H2 round $round hasNewer=true shifted row $key")
                    }

                    val added = stabilityAssistantMessage(
                        index = nextCommitIndex++,
                        text = "Prepended committed message round $round\n\nExtra line.",
                    )
                    committedItems = listOf(added) + committedItems
                    committedKeys = listOf(added.rowKey) + committedKeys
                    committedDepths = listOf(0) + committedDepths
                    window = StabilityTestWindow(
                        items = committedItems,
                        keys = committedKeys,
                        depths = committedDepths,
                        liveTailState = HistoryLiveTailState(visible = true, depth = 2),
                        hasNewer = false,
                    )
                    model.historyItems.value = window
                    pump(3)
                    val offsetsReattached = viewState.list.layoutInfo.visibleItemsInfo.associate { it.key to it.offset }
                    for ((key, expectedOffset) in baselineOffsets) {
                        assertEquals(expectedOffset, offsetsReattached[key], "Scene H2 round $round prepend shifted row $key")
                    }
                }
            } finally {
                scene.close()
            }
        }
    }
}

private suspend fun awaitStabilityWasmReady() {
    suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
}

private suspend fun nextStabilityFrame() {
    val frame = CompletableDeferred<Unit>()
    val id = window.requestAnimationFrame { frame.complete(Unit) }
    try {
        withTimeout(5_000) { frame.await() }
    } finally {
        window.cancelAnimationFrame(id)
    }
}

private suspend fun pumpStabilityFrames(count: Int = 4) {
    repeat(count) { nextStabilityFrame() }
}

private suspend fun waitUntilStability(timeoutMs: Long = 5_000L, predicate: () -> Boolean): Boolean {
    val deadline = stabilityNowMs() + timeoutMs
    while (stabilityNowMs() < deadline) {
        if (predicate()) return true
        nextStabilityFrame()
    }
    return predicate()
}

private fun stabilityNowMs(): Double = js("performance.now()")

private fun findStabilityCanvas(host: HTMLElement): HTMLCanvasElement? = js("""{
    if (host.shadowRoot) {
        const direct = host.shadowRoot.querySelector('canvas');
        if (direct) return direct;
    }
    for (const node of host.querySelectorAll('div')) {
        if (!node.shadowRoot) continue;
        const c = node.shadowRoot.querySelector('canvas');
        if (c) return c;
    }
    return host.querySelector('canvas');
}""")

private suspend fun withStabilityBrowserViewport(
    content: @Composable () -> Unit,
    verify: suspend () -> Unit,
) {
    withContext(Dispatchers.Default) {
        awaitStabilityWasmReady()
        val host = (document.createElement("div") as HTMLDivElement).apply {
            style.cssText = "position:fixed;left:0;top:0;width:1040px;height:680px;overflow:auto;z-index:9999;background:#fff"
        }
        document.body!!.appendChild(host)
        var mounted by mutableStateOf(true)
        try {
            ComposeViewport(host) {
                if (mounted) {
                    WithBrowserFocusHost(host) {
                        WithBrowserComponentRenderers {
                            MaterialTheme { content() }
                        }
                    }
                }
            }
            assertTrue(waitUntilStability(5_000L) { findStabilityCanvas(host) != null }, "ComposeViewport canvas did not mount")
            pumpStabilityFrames(4)
            verify()
        } finally {
            mounted = false
            pumpStabilityFrames(4)
            host.remove()
        }
    }
}

private fun stabilityAssistantMessage(index: Long, text: String): MessageHistoryItemViewModel =
    object : MessageHistoryItemViewModel {
        override val index: Long = index
        override val message: HistoryMessageEvent = HistoryMessageEvent.Assistant(
            AssistantMessage.Final(listOf(ContentItem.OutputText(text))),
        )
        override val elapsed: Duration = Duration.ZERO
        override suspend fun readTimestamp(): Instant? = null
    }

private fun stabilityProgressNote(
    commitIndex: Long,
    message: String,
    state: Note,
): ProgressNoteHistoryItemViewModel = object : ProgressNoteHistoryItemViewModel {
    override val commitIndex = commitIndex
    override val message = message
    override val todo: List<PlanItemArg>? = null
    override val workItemCount = 1
    override val elapsed = Duration.ZERO
    override val state = MutableStateFlow(state)
    override fun toggle() = Unit
}

private fun stabilityWorkGroup(
    itemCount: Int,
    progressNoteCount: Int,
    state: WorkGroupHistoryItemState,
): WorkGroupHistoryItemViewModel = object : WorkGroupHistoryItemViewModel {
    override val indexRange = 10L..12L
    override val positionRange = PositionSpan.ofCommits(10L, 12L)
    override val itemCount = itemCount
    override val progressNoteCount = progressNoteCount
    override val state = MutableStateFlow(state)
    override fun expand() = Unit
    override fun collapse() = Unit
}

private fun stabilityTool(index: Long, summary: String, status: String): ToolHistoryItemViewModel =
    object : ToolHistoryItemViewModel {
        override val index = index
        override val state = MutableStateFlow<ToolHistoryItemState>(
            ToolHistoryItemState.Collapsed(ToolHistoryItemHeader.Summary(summary, status, 1.seconds)),
        )
        override fun expand() = Unit
        override fun collapse() = Unit
    }

private class StabilityTestWindow(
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
    ): StabilityTestWindow = StabilityTestWindow(items, keys, depths, liveTailState, hasNewer)
}

private class StabilityTestHistoryModel(window: HistoryItemWindow) : AgentHistoryViewModel {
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
