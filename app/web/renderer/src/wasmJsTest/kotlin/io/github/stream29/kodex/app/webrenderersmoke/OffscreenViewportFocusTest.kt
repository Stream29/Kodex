@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.ui.WithUiEditorSurface
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.ComposeHistoryViewState
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryListRenderer
import io.github.stream29.kodex.app.ui.compose.workspaceBackground
import io.github.stream29.kodex.cli.history.AgentHistoryContent
import io.github.stream29.kodex.cli.history.AgentHistorySource
import io.github.stream29.kodex.history.testing.historyProjection
import io.github.stream29.kodex.cli.history.createAgentHistoryViewModel
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant

val offscreenViewportFocusTest by testSuite {
    test("enlarged workspace skips both rails and splitters on Tab and directional traversal") { offscreenTest {
        val covered = mutableStateOf(false)
        val background = mutableStateOf(false)
        val rail = FocusRequester()
        val splitter = FocusRequester()
        val restore = FocusRequester()
        var restored = false
        var top = false
        OffscreenScene.create {
            Row {
                Button({}, Modifier.onFocusChanged { top = it.isFocused }) { Text("Global settings") }
                Box(Modifier.workspaceBackground(covered.value, background)) {
                    Row {
                        Button({}, Modifier.focusRequester(rail)) { Text("Sessions") }
                        Button({}, Modifier.focusRequester(splitter)) { Text("Resize right sidebar") }
                    }
                }
                Button({}, Modifier.focusRequester(restore).onFocusChanged { restored = it.isFocused }) {
                    Text("Restore preview to sidebar")
                }
            }
        }.use { scene ->
            scene.settle { scene.hasText("Sessions") }
            assertTrue(rail.requestFocus())
            scene.settle { background.value }
            covered.value = true
            scene.settle { scene.hasText("Restore preview to sidebar") }
            assertTrue(restore.requestFocus())
            scene.settle { restored && !background.value }
            assertFalse(splitter.requestFocus())
            assertFalse(rail.requestFocus())
            scene.key(Key.Tab, shift = true)
            scene.settle { top }
            scene.key(Key.DirectionRight)
            scene.settle { restored }
            covered.value = false
            scene.settle { restored }
            assertTrue(splitter.requestFocus())
            scene.settle { background.value }
        }
    } }

    test("a drawer evicts page focus and rejects late requests without focusing its scrim") {
        runtimeScene { _, runtime, owner ->
            val agent = pageAgent("Drawer focus", runtime, owner)
            val tab = NavigationAgentTab(23, "Drawer focus", agent)
            val app = object : NavigationApplication(listOf(tab)) {
                override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            }
            val sidebars = TestSidebarPreferences(SidebarSettings(activeLeft = null, activeRight = null))
            val newline = MutableStateFlow(NewLineKey.ShiftEnter)
            try {
                app.selectTab(tab)
                OffscreenScene.create(width = 600, height = 650) {
                    WithUiRenderer(ConfigPanelRasterRenderer) {
                        WithUiEditorSurface { ComposeApplicationScreen(app, newline, sidebars, { throw it }, { false }) }
                    }
                }.use { scene ->
                    fun surface() = scene.nodes().single { it.describes("Session surface") }
                    scene.settle { scene.hasDescription("Session surface") }
                    val target = surface().descendants().first {
                        it.config.getOrNull(SemanticsActions.RequestFocus)?.action != null &&
                            it.config.getOrNull(SemanticsProperties.Disabled) == null
                    }
                    scene.requestFocus(target)
                    scene.settle { surface().descendants().any { it.focused() } }
                    sidebars.toggle(ToolWindowId.Subagents)
                    scene.settle { scene.nodes().any { it.describes("Subagents") && it.focused() } }
                    val scrim = scene.nodes().single { it.describes("Dismiss sidebar") }
                    assertNull(scrim.config.getOrNull(SemanticsActions.RequestFocus))
                    val late = scene.nodes().single { it.id == target.id }
                    assertFalse(assertNotNull(late.config.getOrNull(SemanticsActions.RequestFocus)?.action)())
                    val collapse = scene.nodes().single { it.describes("Collapse right sidebar") }
                    scene.requestFocus(collapse)
                    for (key in listOf(Key.Tab, Key.DirectionLeft, Key.DirectionRight, Key.Tab)) {
                        scene.key(key)
                        scene.advance()
                        assertFalse(scene.nodes().any { it.id == target.id && it.focused() })
                        assertTrue(scene.nodes().any { it.focused() })
                    }
                    assertTrue(assertNotNull(scrim.config.getOrNull(SemanticsActions.OnClick)?.action)())
                    scene.settle {
                        !scene.hasDescription("Dismiss sidebar") &&
                            scene.nodes().any { it.describes("Subagents") && it.focused() }
                    }
                    scene.requestFocus(scene.nodes().single { it.id == target.id })
                }
            } finally {
                agent.closeFixture()
            }
        }
    }

    test("wheel keeps partial history focus and hands a pinned row to a fully visible entry") { offscreenTest {
        val storage = initializedTestStorage()
        for (index in 1..40) {
            storage.commit(
                StableUserMessage(listOf(ContentItem.InputText("Focus row $index"))),
                timestamp = Instant.fromEpochMilliseconds(index * 1_000L),
            )
        }
        val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val model = createAgentHistoryViewModel(
            AgentHistorySource(storage.historyProjection()), owner, MutableStateFlow(false),
        )
        val state = ComposeHistoryViewState()
        try {
            OffscreenScene.create(width = 480, height = 300) {
                AgentHistoryContent(model, rememberComposeHistoryListRenderer(state, canEditHistory = false))
            }.use { scene ->
                fun newest() = scene.nodes().single { it.describes("History entry 40") }
                fun focusedEntry() = scene.nodes().singleOrNull { node ->
                    node.focused() && node.config.getOrNull(SemanticsProperties.ContentDescription)
                        ?.any { it.startsWith("History entry ") } == true
                }
                scene.settle { scene.hasDescription("History entry 40") && model.pendingScrollEffect.value == null }
                scene.requestFocus(newest())
                scene.settle { newest().focused() }
                val newestKey = state.list.layoutInfo.visibleItemsInfo.first().key
                state.list.dispatchRawDelta(1f)
                scene.settle { state.list.firstVisibleItemScrollOffset > 0 }
                assertTrue(newest().focused())
                val pointer = Offset(4f, 120f)
                scene.scene.sendPointerEvent(
                    PointerEventType.Press, pointer,
                    buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary,
                )
                state.list.dispatchRawDelta(360f)
                scene.settle { state.list.layoutInfo.visibleItemsInfo.none { it.key == newestKey } }
                assertTrue(newest().focused(), "A press must keep ownership until release")
                scene.scene.sendPointerEvent(
                    PointerEventType.Release, pointer, buttons = PointerButtons(), button = PointerButton.Primary,
                )
                scene.settle { focusedEntry()?.let { !it.describes("History entry 40") } == true }
                val beforeWheel = assertNotNull(focusedEntry()).id
                scene.scene.sendPointerEvent(PointerEventType.Scroll, Offset(180f, 120f), scrollDelta = Offset(0f, -500f))
                scene.settle("wheel released pinned focus") {
                    !state.list.isScrollInProgress &&
                        focusedEntry()?.let { it.id != beforeWheel } == true
                }
                val target = assertNotNull(focusedEntry())
                assertTrue(target.positionInRoot.y >= 0f && target.positionInRoot.y + target.size.height <= 300f)
                val offset = state.list.firstVisibleItemIndex to state.list.firstVisibleItemScrollOffset
                repeat(4) { scene.advance() }
                assertEquals(offset, state.list.firstVisibleItemIndex to state.list.firstVisibleItemScrollOffset)
                assertTrue(scene.key(Key.PageUp))
                scene.settle { !state.list.isScrollInProgress && focusedEntry()?.id != target.id && focusedEntry() != null }
            }
        } finally {
            model.close()
            owner.coroutineContext.job.cancelAndJoin()
        }
    } }
}

private fun SemanticsNode.describes(label: String) =
    config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true

private fun SemanticsNode.focused() = config.getOrNull(SemanticsProperties.Focused) == true

private fun SemanticsNode.descendants(): Sequence<SemanticsNode> = sequence {
    for (child in children) {
        yield(child)
        yieldAll(child.descendants())
    }
}
