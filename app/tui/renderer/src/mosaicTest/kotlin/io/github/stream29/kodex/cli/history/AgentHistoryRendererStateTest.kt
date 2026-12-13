package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.focus.focusable
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.KeyboardEvent.Companion.ModifierShift
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.agent.contract.AgentShellSession
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryScrollTarget
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.OpenMessageCommitTailState
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemHeader
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupChildHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import io.github.stream29.kodex.cli.components.ScrollInputSource
import io.github.stream29.kodex.cli.components.ScrollInteraction
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val agentHistoryRendererStateTest by testSuite {
    test("sealed and open groups nest their actions and support independent disclosure") {
        fun action(name: String) = StableFallbackJsonTool(
            callId = name, name = name, arguments = JsonObject(emptyMap()), result = JsonPrimitive("ok"),
        )
        val storage = InMemoryKodexAgentStorage.importCommits(null, listOf(
            StableMessageCommit("Sealed note\nSecond line"),
            action("Folded action"),
            StableAssistantMessage(listOf(ContentItem.OutputText("Finished group"))),
            StableMessageCommit("Unsealed tail\nMore to come"),
            action("Tail action"),
        ).mapIndexed { index, commit -> IndexedAgentCommit(index + 1, commit, Instant.fromEpochSeconds(index.toLong())) })
        val model = createAgentHistoryViewModel(storage.mosaicHistorySource(), supervisorChildScope(), MutableStateFlow(false))
        try {
            val window = withContext(Dispatchers.Default) { withTimeout(5.seconds) { model.historyItems.first { it.size == 4 } } }
            val group = (0 until window.size).map(window::peek).filterIsInstance<WorkGroupHistoryItemViewModel>().single()
            val tail = assertIs<MessageCommitHistoryItemViewModel>(window.peek(1))
            assertTrue(assertIs<MessageCommitHistoryItemState.Open>(tail.state.value).expanded)
            runMosaicTest {
                val initial = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        Column(Modifier.width(44).height(20)) { AgentHistoryView(model, RendererShellSessions) }
                    }
                }
                val opened = settleRendererFrames() ?: initial
                assertTrue(opened.lines().single { it.startsWith("v Unsealed tail") }.trimEnd().endsWith("1 action +1s"), opened)
                assertTrue("\n  More to come\n" in opened, opened)
                assertFalse("(0 actions)" in opened, opened)
                assertTrue("\n│ > Tail action" in opened, opened)
                assertFalse("Sealed note" in opened || "Folded action" in opened, opened)

                val tailRow = opened.lines().indexOfFirst { it.startsWith("v Unsealed tail") }
                sendMouseEvent(MouseEvent(12, tailRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                sendMouseEvent(MouseEvent(12, tailRow, MouseEvent.Type.Release))
                val collapsed = withTimeout(5.seconds) {
                    var output = awaitSnapshot()
                    while (output.lines().none { it.startsWith("> Unsealed tail") } || "Tail action" in output) output = awaitSnapshot()
                    output
                }
                assertEquals(OpenMessageCommitTailState.Collapsed, model.historyItems.value.openMessageCommitTailState)
                assertTrue(collapsed.lines().any { it.startsWith("> Unsealed tail More to come") }, collapsed)
                assertFalse("Tail action" in collapsed, collapsed)

                val collapsedRow = collapsed.lines().indexOfFirst { it.startsWith("> Unsealed tail") }
                sendMouseEvent(MouseEvent(12, collapsedRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
                sendMouseEvent(MouseEvent(12, collapsedRow, MouseEvent.Type.Release))
                val reopened = withTimeout(5.seconds) {
                    var output = awaitSnapshot()
                    while ("│ > Tail action" !in output) output = awaitSnapshot()
                    output
                }
                assertEquals(OpenMessageCommitTailState.Expanded, model.historyItems.value.openMessageCommitTailState)
                assertTrue("\n│ > Tail action" in reopened, reopened)

                group.expand()
                val note = withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) { group.state.first { it is WorkGroupHistoryItemState.Expanded } }
                }.let { assertIs<WorkGroupHistoryItemState.Expanded>(it) }
                    .children.single().let { assertIs<MessageCommitHistoryItemViewModel>(it) }
                val groupExpanded = settleRendererFrames() ?: awaitSnapshot()
                val noteHeading = groupExpanded.lines().single { it.startsWith("│ > Sealed note") }.trimEnd()
                assertTrue(noteHeading.startsWith("│ > Sealed note Second line"), groupExpanded)
                assertTrue(noteHeading.endsWith(" 1 action +1s"), groupExpanded)
                assertFalse("Folded action" in groupExpanded, groupExpanded)

                note.toggle()
                withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) { note.state.first { it is MessageCommitHistoryItemState.Expanded } }
                }
                val expanded = settleRendererFrames() ?: awaitSnapshot()
                assertTrue("│ │ > Folded action" in expanded, expanded)
                assertTrue("\nv Unsealed tail" in expanded, expanded)
                assertFalse("(0 actions)" in expanded, expanded)
                assertTrue("\n│ > Tail action" in expanded, expanded)
            }
        } finally {
            model.close()
        }
    }

    test("open-tail guides and collapse apply only to owned Mosaic live rows") {
        val seed = RendererHistoryModel(RendererWindow(emptyList()))
        val streaming = seed.streamingItem
        streaming.value = HistoryStreamingItem.Started
        seed.pendingTools.value = listOf(PendingAcpToolCall("call", title = "Pending work"))
        fun window(tail: OpenMessageCommitTailState) = object : HistoryItemWindow by seed.historyItems.value {
            override val openMessageCommitTailState = tail
        }
        val windows = MutableStateFlow<HistoryItemWindow>(window(OpenMessageCommitTailState.Expanded))
        val model = object : AgentHistoryViewModel by seed {
            override val historyItems = windows
            override val pendingToolsFailure = MutableStateFlow(HistoryReadFailure(IllegalStateException("read diagnostic")))
        }
        val stream = TurnStream(RevertClock(0), TurnClock(1), "final-mosaic", 0)
        runMosaicTest {
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Column(Modifier.width(70).height(16)) { AgentHistoryView(model, RendererShellSessions) }
                }
            }
            val opened = settleRendererFrames() ?: initial
            assertTrue("│ Starting response…" in opened, opened)
            assertTrue("│ > Pending work" in opened, opened)
            assertTrue(opened.lines().any { it.startsWith("Could not read pending tools: read diagnostic") }, opened)

            windows.value = window(OpenMessageCommitTailState.Collapsed)
            streaming.value = HistoryStreamingItem.Output(
                HistoryStreamingKind.Message, MutableSharedFlow(),
                HistoryStreamingOutput(stream, listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "Independent reply"))),
            )
            val closed = withTimeout(5.seconds) {
                var output = awaitSnapshot()
                while ("Independent reply" !in output || "Pending work" in output) output = awaitSnapshot()
                output
            }
            assertTrue(closed.lines().none { it.startsWith("│") }, closed)
            assertFalse("Starting response…" in closed, closed)
            assertTrue("read diagnostic" in closed, closed)
        }
    }

    for (newer in listOf(false, true)) {
        val direction = if (newer) "newer" else "older"
        test("published $direction window cannot borrow old provider readiness before anchored edge input") {
            var originalDemands = 0
            var replacementDemands = 0
            val originalItems = (30 downTo 1).map { RendererMessage(it) }
            val original = RendererWindow(
                originalItems, hasNewer = true, hasOlder = true,
                onOlderDemand = { if (!newer) originalDemands++ },
                onNewerDemand = { if (newer) originalDemands++ },
            )
            val model = RendererHistoryModel(original)
            val viewState = AgentHistoryViewState()
            try {
                runMosaicTest {
                    try {
                        setContentAndSnapshot {
                            io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                            Column(Modifier.width(40).height(8)) {
                                AgentHistoryView(model, RendererShellSessions, viewState)
                            }
                        }
                        }
                        settleRendererFrames()
                        repeat(2) {
                            sendMouseEvent(MouseEvent(1, 1, MouseEvent.Type.Press, MouseEvent.Button.WheelUp))
                        }
                        settleRendererFrames()
                        assertFalse(model.followsLatest.value, "Genuine input must leave follow before paging.")
                        val layout = viewState.listState.layoutInfo
                        val anchor = layout.visibleItemsInfo.first()
                        assertTrue(original.isMeasuredHistoryWindow(
                            model, layout, viewState.listState.canScrollBackward,
                        ))
                        model.loadState.value = AgentHistoryLoadState.LoadingOlder
                        assertFalse(original.isMeasuredHistoryWindow(
                            model, layout, viewState.listState.canScrollBackward,
                        ), "A lagging Ready emission cannot authorize an owner that is now loading.")
                        model.loadState.value = AgentHistoryLoadState.Ready
                        val demandsBefore = originalDemands
                        val replacement = RendererWindow(
                            if (newer) listOf(RendererMessage(31)) + originalItems.dropLast(1)
                            else originalItems.drop(1) + RendererMessage(0),
                            hasNewer = true, hasOlder = true,
                            onOlderDemand = { if (!newer) replacementDemands++ },
                            onNewerDemand = { if (newer) replacementDemands++ },
                        )

                        // Publication is deliberately before the next renderer frame. Count and
                        // every visible key still match the OLD candidate, exactly as a lagging
                        // combine collector can observe while the owner has already advanced.
                        model.historyItems.value = replacement
                        assertSame(layout, viewState.listState.layoutInfo)
                        assertFalse(original.isMeasuredHistoryWindow(
                            model, layout, viewState.listState.canScrollBackward,
                        ), "An emitted old window must not authorize navigation from the new model value.")
                        assertFalse(replacement.isMeasuredHistoryWindow(
                            model, layout, viewState.listState.canScrollBackward,
                        ), "Equal row counts are not provider identity.")

                        settleRendererFrames()
                        val measured = viewState.listState.layoutInfo
                        assertTrue(replacement.isMeasuredHistoryWindow(
                            model, measured, viewState.listState.canScrollBackward,
                        ))
                        val restored = measured.visibleItemsInfo.first()
                        assertSame(anchor.key, restored.key, "Publication alone must retain the actual anchor.")
                        assertEquals(anchor.offset, restored.offset)
                        assertEquals(demandsBefore, originalDemands, "No obsolete edge is requested.")
                        assertEquals(0, replacementDemands, "An anchored middle viewport is not edge demand.")

                        // Logical list intent is resolved by the provider used for measurement;
                        // never call requestOlder/requestNewer or a VM navigation command here.
                        if (newer) viewState.listState.requestScrollToStart()
                        else viewState.listState.requestScrollToEnd()
                        settleRendererFrames()
                        val edge = replacement.peek(if (newer) 0 else replacement.size - 1)
                        assertTrue(viewState.listState.layoutInfo.visibleItemsInfo.any { it.key === edge })
                        assertEquals(0, replacementDemands, "Paging belongs to owner access hints, not renderer markers.")
                        assertTrue(edge in replacement.accessedItems)
                        assertFalse(model.followsLatest.value, "Programmatic edge positioning is not user intent.")
                    } finally {
                        cancel()
                    }
                }
            } finally {
                model.close()
            }
        }
    }

    test("genuine pointer and keyboard input owns follow intent, not programmatic positioning") {
        val model = RendererHistoryModel(rendererWindow())
        val viewState = AgentHistoryViewState()
        val interactions = mutableListOf<ScrollInteraction>()
        runMosaicTest {
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                viewState.scrollInteractionSource.interactions.collect { interactions += it }
            }
            try {
                val initial = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Column(Modifier.width(40).height(8)) {
                        AgentHistoryView(model, RendererShellSessions, viewState)
                    }
                }
                }
                settleRendererFrames()
                assertTrue("row-30" in initial)
                sendMouseEvent(MouseEvent(1, 1, MouseEvent.Type.Press, MouseEvent.Button.WheelDown))
                settleRendererFrames()
                assertTrue(model.followsLatest.value, "A zero-consumption attempt cannot exit follow.")

                repeat(2) {
                    sendMouseEvent(MouseEvent(1, 1, MouseEvent.Type.Press, MouseEvent.Button.WheelUp))
                }
                val older = awaitSnapshot()
                settleRendererFrames()
                assertFalse(model.followsLatest.value)
                assertFalse("row-30" in older, "Pointer input must really scroll away from newest.")
                assertTrue(interactions.any { it.source == ScrollInputSource.Pointer && it.consumedDelta < 0 })

                // Widget-only positioning must not re-enable follow at newest.
                viewState.listState.requestScrollToStart()
                val programmaticNewest = awaitSnapshot()
                settleRendererFrames()
                assertTrue("row-30" in programmaticNewest)
                assertFalse(model.followsLatest.value)

                sendKeyEvent(KeyboardEvent(9)) // Real focus traversal into a stored entry.
                settleRendererFrames()
                sendKeyEvent(KeyboardEvent(KeyboardEvent.PageUp))
                val keyboardOlder = awaitSnapshot()
                settleRendererFrames()
                assertFalse(model.followsLatest.value)
                assertFalse("row-30" in keyboardOlder)
                assertTrue(interactions.any { it.source == ScrollInputSource.Keyboard && it.consumedDelta < 0 })

                var latestOutput = keyboardOlder
                repeat(40) {
                    if (viewState.listState.canScrollForward) {
                        sendKeyEvent(KeyboardEvent(KeyboardEvent.PageDown))
                        latestOutput = awaitSnapshot()
                        settleRendererFrames()
                    }
                }
                assertFalse(viewState.listState.canScrollForward)
                assertTrue("row-30" in latestOutput)
                assertTrue(model.followsLatest.value, "Only genuine return to newest restores follow.")
                assertTrue(model.visibleItems.isNotEmpty(), "Visible children must be reported by real layout.")
            } finally {
                collector.cancel()
                collector.join()
            }
        }
    }

    test("real focus relocation does not become a user scroll intent") {
        val model = RendererHistoryModel(rendererWindow())
        val viewState = AgentHistoryViewState()
        val interactions = mutableListOf<ScrollInteraction>()
        runMosaicTest {
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                viewState.scrollInteractionSource.interactions.collect { interactions += it }
            }
            try {
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Column(Modifier.width(40).height(5)) {
                        AgentHistoryView(model, RendererShellSessions, viewState)
                    }
                }
                }
                sendKeyEvent(KeyboardEvent(9))
                // Shift+Tab walks real rows, including a beyond-bounds row. It is keyboard
                // input, but its resulting scroll source is FocusRelocation, not Keyboard.
                repeat(12) {
                    sendKeyEvent(KeyboardEvent(9, modifiers = ModifierShift))
                    settleRendererFrames()
                }
                assertTrue(interactions.any { it.source == ScrollInputSource.FocusRelocation })
                assertTrue(model.followsLatest.value, "Focus relocation must not exit follow intent.")
                val rows = viewState.listState.layoutInfo.visibleItemsInfo
                assertTrue(rows.any { it.key is MessageHistoryItemViewModel })
                assertTrue(rows.any { (it.key as? MessageHistoryItemViewModel)?.index == 30 })
            } finally {
                collector.cancel()
                collector.join()
            }
        }
    }

    test("real VM navigation accepted before mount renders and acknowledges its exact target") {
        coroutineScope {
            val storage = mosaicHistoryStorage((1..30).map { "row-$it" })
            val model = createAgentHistoryViewModel(
                storage.mosaicHistorySource(),
                supervisorChildScope(), MutableStateFlow(false),
            )
            val viewState = AgentHistoryViewState()
            try {
                withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) {
                        model.loadState.first { it == AgentHistoryLoadState.Ready }
                        model.requestScrollToStorageIndex(3)
                        model.pendingScrollEffect.first { it != null }
                    }
                }
                val effect = model.pendingScrollEffect.value!!
                val target = (effect.target as HistoryScrollTarget.Item).item
                val window = model.historyItems.value
                val position = (0 until window.size).single { window.peek(it) === target }
                val targetKey = window.keyAt(position)
                assertSame(effect, model.pendingScrollEffect.value)
                runMosaicTest {
                    var output = setContentAndSnapshot {
                        io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                        Column(Modifier.width(40).height(8)) {
                            AgentHistoryView(model, RendererShellSessions, viewState)
                        }
                    }
                    }
                    repeat(20) {
                        settleRendererFrames()?.let { output = it }
                    }
                    assertNull(model.pendingScrollEffect.value)
                    assertTrue("row-3" in output, "Late mount must show the accepted storage target:\n$output")
                    assertTrue(viewState.listState.layoutInfo.visibleItemsInfo.any { it.key == targetKey })
                }
            } finally {
                model.close()
            }
        }
    }

    test("repeated targets resolve current transient prefix instead of a VM row index") {
        val window = rendererWindow(hasNewer = false)
        val model = RendererHistoryModel(window)
        val viewState = AgentHistoryViewState()
        model.streamingItem.value = HistoryStreamingItem.Started
        model.pendingTools.value = listOf(
            PendingAcpToolCall(toolCallId = "a", title = "alpha", status = "in_progress"),
            PendingAcpToolCall(toolCallId = "b", title = "beta", status = "in_progress"),
        )
        model.requestScrollToStorageIndex(15)
        val first = model.pendingScrollEffect.value!!
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Column(Modifier.width(40).height(8)) {
                    AgentHistoryView(model, RendererShellSessions, viewState)
                }
            }
            }
            repeat(5) { settleRendererFrames() }
            assertSame(first, model.acknowledgedEffects.single())
            val target = (first.target as HistoryScrollTarget.Item).item
            var measured = viewState.listState.layoutInfo.visibleItemsInfo.single { it.key === target }
            assertEquals(3 + 15, measured.index, "stream + two pending")

            model.streamingItem.value = null
            model.pendingTools.value = emptyList()
            model.requestScrollToStorageIndex(15)
            val second = model.pendingScrollEffect.value!!
            assertNotSame(first, second)
            val output = awaitSnapshot()
            repeat(5) { settleRendererFrames() }
            assertTrue("row-15" in output)
            assertSame(second, model.acknowledgedEffects.last())
            measured = viewState.listState.layoutInfo.visibleItemsInfo.single { it.key === target }
            assertEquals(15, measured.index, "No transient live-tail prefix remains.")
            assertNull(model.pendingScrollEffect.value)
        }
    }

    test("exact renderer state survives tab unmount without mirroring a business window") {
        val model = RendererHistoryModel(rendererWindow())
        model.followsLatest.value = false
        val viewState = AgentHistoryViewState()
        var mounted by mutableStateOf(true)
        runMosaicTest {
            setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Column(Modifier.width(40).height(9)) {
                    Column(Modifier.height(8)) {
                        if (mounted) AgentHistoryView(model, RendererShellSessions, viewState)
                        else Text("other tab")
                    }
                    // The real host has a tab/composer focus owner outside History. Without
                    // one, remount activates the first partially visible History row and
                    // legitimate FocusRelocation brings that row fully into view.
                    Text("host focus", Modifier.focusable(autoFocus = true))
                }
            }
            }
            sendMouseEvent(MouseEvent(1, 1, MouseEvent.Type.Press, MouseEvent.Button.WheelUp))
            val firstScrolledOutput = awaitSnapshot()
            val before = settleRendererFrames() ?: firstScrolledOutput
            val anchor = viewState.listState.layoutInfo.visibleItemsInfo.first()
            val anchorIndex = viewState.listState.firstVisibleItemIndex
            val anchorOffset = viewState.listState.firstVisibleItemScrollOffset
            mounted = false
            assertTrue("other tab" in awaitSnapshot())
            assertTrue(model.visibleItems.isEmpty(), "Unmount clears portable viewport retention.")
            mounted = true
            val firstRemountOutput = awaitSnapshot()
            val after = settleRendererFrames() ?: firstRemountOutput
            assertEquals(before, after)
            val restored = viewState.listState.layoutInfo.visibleItemsInfo.first()
            assertSame(anchor.key, restored.key)
            assertEquals(anchor.offset, restored.offset)
            assertEquals(anchorIndex, viewState.listState.firstVisibleItemIndex)
            assertEquals(anchorOffset, viewState.listState.firstVisibleItemScrollOffset)
        }
    }

    test("expanded Work Group reports its actual top-level row and renders children from real input") {
        val group = RendererWorkGroup()
        val model = RendererHistoryModel(RendererWindow(listOf(group)))
        val viewState = AgentHistoryViewState()
        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Column(Modifier.width(40).height(8)) {
                    AgentHistoryView(model, RendererShellSessions, viewState)
                }
            }
            }
            settleRendererFrames()
            assertTrue("> Take 2 actions" in collapsed)
            val row = viewState.listState.layoutInfo.visibleItemsInfo.single { it.key === group }
            sendMouseEvent(MouseEvent(1, row.offset, MouseEvent.Type.Press, MouseEvent.Button.Left))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(1, row.offset, MouseEvent.Type.Release))
            val firstReleaseOutput = awaitSnapshot()
            val expanded = settleRendererFrames() ?: firstReleaseOutput
            assertTrue(group.state.value is WorkGroupHistoryItemState.Expanded,
                "Real pointer release must expand the group at ${row.offset}:\n$expanded")
            assertTrue("v Take 2 actions" in expanded, "Expanded header must render:\n$expanded")
            assertTrue("Think" in expanded, "Expanded children must render:\n$expanded")
            assertEquals(listOf(group), model.visibleItems)
            assertEquals(1, model.historyItems.value.size)
            assertEquals(2, (group.state.value as WorkGroupHistoryItemState.Expanded).children.size)
        }
    }

    test("expanded work group renders children in ascending storage order between adjacent messages and binds original indices") {
        fun toolItem(storageIndex: Int, title: String, output: String): ToolHistoryItemViewModel {
            val header = ToolHistoryItemHeader.Summary(title, "completed", Duration.ZERO)
            val states = MutableStateFlow<ToolHistoryItemState>(ToolHistoryItemState.Collapsed(header))
            return object : ToolHistoryItemViewModel {
                override val index = storageIndex
                override val state = states
                override fun expand() {
                    states.value = ToolHistoryItemState.Expanded(
                        header,
                        StableFallbackJsonTool(
                            callId = "call-$storageIndex",
                            name = title,
                            arguments = JsonObject(emptyMap()),
                            result = JsonPrimitive(output),
                        ),
                    )
                }
                override fun collapse() { states.value = ToolHistoryItemState.Collapsed(header) }
            }
        }
        fun groupItem(range: IntRange, childrenNewestFirst: List<WorkGroupChildHistoryItemViewModel>): WorkGroupHistoryItemViewModel {
            val states = MutableStateFlow<WorkGroupHistoryItemState>(WorkGroupHistoryItemState.Collapsed(Duration.ZERO))
            return object : WorkGroupHistoryItemViewModel {
                override val indexRange = range
                override val itemCount = childrenNewestFirst.size
                override val state = states
                override fun expand() { states.value = WorkGroupHistoryItemState.Expanded(childrenNewestFirst, Duration.ZERO) }
                override fun collapse() { states.value = WorkGroupHistoryItemState.Collapsed(Duration.ZERO) }
            }
        }

        val before = RendererMessage(438)
        val openPage = toolItem(439, "Open page", "opened-439")
        val snapshot = toolItem(442, "Take snapshot", "snap-442")
        val clickBtn = toolItem(445, "Click button", "clicked-445")
        val fillInput = toolItem(448, "Fill input", "filled-448")
        val fourGroup = groupItem(439..448, listOf(fillInput, clickBtn, snapshot, openPage))
        val after = RendererMessage(449)
        val singleStep = toolItem(450, "Single step", "single-450")
        val singleGroup = groupItem(450..450, listOf(singleStep))
        // Window is strictly newest-first; LazyColumn(reverseLayout = true) places older rows above newer rows.
        val model = RendererHistoryModel(RendererWindow(listOf(singleGroup, after, fourGroup, before)))
        val menuTargets = mutableListOf<Pair<Int, HistoryItemViewModel>>()

        runMosaicTest {
            val viewState = AgentHistoryViewState()
            val initial = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Column(modifier = Modifier.width(72).height(28)) {
                        AgentHistoryView(
                            model = model,
                            shellSessions = RendererShellSessions,
                            viewState = viewState,
                            onOpenEntryContextMenu = { _, storageIndex, item, _, _ ->
                                menuTargets += storageIndex to item
                            },
                        )
                    }
                }
            }
            val collapsed = settleRendererFrames() ?: initial
            assertTrue(collapsed.indexOf("row-438") < collapsed.indexOf("> Take 4 actions"), collapsed)
            assertTrue(collapsed.indexOf("> Take 4 actions") < collapsed.indexOf("row-449"), collapsed)
            assertTrue(collapsed.indexOf("row-449") < collapsed.indexOf("> Take 1 action"), collapsed)

            fourGroup.expand()
            singleGroup.expand()
            val expanded = settleRendererFrames() ?: awaitSnapshot()
            fun assertAscendingOrder(screen: String) {
                val markers = listOf(
                    "row-438",
                    "v Take 4 actions",
                    "Open page",
                    "Take snapshot",
                    "Click button",
                    "Fill input",
                    "row-449",
                    "v Take 1 action",
                    "Single step",
                )
                val offsets = markers.map { marker ->
                    val pos = screen.indexOf(marker)
                    assertTrue(pos >= 0, "Missing '$marker' in:\n$screen")
                    marker to pos
                }
                for ((first, second) in offsets.zipWithNext()) {
                    assertTrue(first.second < second.second, "Expected ${first.first} before ${second.first} in:\n$screen")
                }
            }
            assertAscendingOrder(expanded)

            // Collapse and re-expand preserves identical ascending order.
            fourGroup.collapse()
            settleRendererFrames()
            fourGroup.expand()
            val reexpanded = settleRendererFrames() ?: awaitSnapshot()
            assertAscendingOrder(reexpanded)

            // Right-clicking children targets their exact original storage indices.
            fun rightClickLabel(screen: String, label: String) {
                val lines = screen.lines()
                val y = lines.indexOfFirst { label in it }
                assertTrue(y >= 0, "Missing '$label' in:\n$screen")
                val x = lines[y].indexOf(label) + 1
                sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Press, MouseEvent.Button.Right))
                sendMouseEvent(MouseEvent(x, y, MouseEvent.Type.Release))
            }
            rightClickLabel(reexpanded, "Open page")
            settleRendererFrames()
            rightClickLabel(reexpanded, "Fill input")
            settleRendererFrames()
            assertEquals(listOf<Pair<Int, HistoryItemViewModel>>(439 to openPage, 448 to fillInput), menuTargets)

            // Expanding a child opens its own detail without shifting sibling order.
            openPage.expand()
            val withDetail = settleRendererFrames() ?: awaitSnapshot()
            assertTrue("Tool: Open page" in withDetail, withDetail)
            assertTrue(withDetail.indexOf("Tool: Open page") < withDetail.indexOf("Take snapshot"), withDetail)
        }
    }
}

private suspend fun TestMosaic<String>.settleRendererFrames(): String? {
    var lastOutput: String? = null
    repeat(4) {
        try {
            lastOutput = awaitSnapshot(100.milliseconds)
        } catch (_: TimeoutCancellationException) {
            // Frames still execute effects when geometry/output does not need another redraw.
        }
    }
    return lastOutput
}

private fun rendererWindow(hasNewer: Boolean = false): RendererWindow =
    RendererWindow((30 downTo 1).map { RendererMessage(it) }, hasNewer)

private class RendererWindow(
    val items: List<HistoryItemViewModel>,
    override val hasNewer: Boolean = false,
    override val hasOlder: Boolean = false,
    private val onOlderDemand: () -> Unit = {},
    private val onNewerDemand: () -> Unit = {},
) : HistoryItemWindow {
    val accessedItems = mutableSetOf<HistoryItemViewModel>()
    override val generation = 0L
    override val size: Int get() = items.size
    override fun peek(index: Int): HistoryItemViewModel = items[index]
    override fun get(index: Int): HistoryItemViewModel {
        val item = items[index]
        accessedItems += item
        return item
    }
}

private fun rendererMessagePayload(index: Int) = MessageHistoryItemState.Ready(
    StableUserMessage(listOf(ContentItem.InputText("row-$index"))), Duration.ZERO,
)

private class RendererMessage(
    override val index: Int,
) : MessageHistoryItemViewModel {
    override val state = MutableStateFlow<MessageHistoryItemState>(rendererMessagePayload(index))
    override suspend fun readTimestamp(): Instant? = null
}

private class RendererWorkGroup : WorkGroupHistoryItemViewModel {
    override val indexRange = 2..3
    override val itemCount = 2
    override val state = MutableStateFlow<WorkGroupHistoryItemState>(
        WorkGroupHistoryItemState.Collapsed(Duration.ZERO),
    )
    override fun expand() {
        state.value = WorkGroupHistoryItemState.Expanded(
            listOf(ReasoningHistoryItemViewModel(3, Duration.ZERO),
                ReasoningHistoryItemViewModel(2, Duration.ZERO)),
            Duration.ZERO,
        )
    }
    override fun collapse() {
        state.value = WorkGroupHistoryItemState.Collapsed(Duration.ZERO)
    }
}

private class RendererHistoryModel(window: RendererWindow) : AgentHistoryViewModel {
    override val historyItems = MutableStateFlow<HistoryItemWindow>(window)
    override val loadState = MutableStateFlow<AgentHistoryLoadState>(AgentHistoryLoadState.Ready)
    override val pendingTools = MutableStateFlow<List<PendingRecord>>(emptyList())
    override val streamingItem = MutableStateFlow<HistoryStreamingItem?>(null)
    override val activeTurnDuration = MutableStateFlow<Duration?>(null)
    override val followsLatest = MutableStateFlow(true)
    override val pendingScrollEffect = MutableStateFlow<HistoryScrollEffect?>(null)
    var visibleItems: List<HistoryItemViewModel> = emptyList()
        private set
    val acknowledgedEffects = mutableListOf<HistoryScrollEffect>()

    override fun reportViewport(window: HistoryItemWindow, visibleItems: List<HistoryItemViewModel>) {
        if (historyItems.value === window) this.visibleItems = visibleItems.toList()
    }
    override fun setFollowsLatest(window: HistoryItemWindow, followsLatest: Boolean) {
        if (historyItems.value === window && (!followsLatest || !window.hasNewer)) {
            this.followsLatest.value = followsLatest
        }
    }
    override fun acknowledgeScrollEffect(effect: HistoryScrollEffect) {
        if (pendingScrollEffect.compareAndSet(effect, null)) acknowledgedEffects += effect
    }
    override fun contains(generation: Long, storageIndex: Int): Boolean =
        generation == historyItems.value.generation &&
            (historyItems.value as RendererWindow).items.any {
                (it as? MessageHistoryItemViewModel)?.index == storageIndex
            }
    override fun requestScrollToLatest() {
        followsLatest.value = true
        pendingScrollEffect.value = HistoryScrollEffect(
            historyItems.value.generation, HistoryScrollTarget.Latest,
        )
    }
    override fun requestScrollToStorageIndex(storageIndex: Int) {
        val window = historyItems.value as RendererWindow
        val target = window.items.first { (it as? MessageHistoryItemViewModel)?.index == storageIndex }
        followsLatest.value = false
        pendingScrollEffect.value = HistoryScrollEffect(window.generation, HistoryScrollTarget.Item(target))
    }
    override fun close() {
        pendingScrollEffect.value = null
        visibleItems = emptyList()
    }
}

private object RendererShellSessions : AgentShellSessionRegistry {
    override val activeSessions = MutableStateFlow<Map<Int, AgentShellSession>>(emptyMap())
}
