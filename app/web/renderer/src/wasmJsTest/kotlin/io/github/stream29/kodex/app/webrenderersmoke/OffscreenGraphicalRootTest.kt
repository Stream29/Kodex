@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentHistoryActionState
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.cli.history.AgentHistorySource
import io.github.stream29.kodex.history.testing.InMemoryHistoryProjectionPort
import io.github.stream29.kodex.history.testing.historyProjection
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.cli.history.createAgentHistoryViewModel
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.cli.app.SessionSidebarSide
import io.github.stream29.kodex.cli.settings.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.Json
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import kotlin.test.*

val offscreenGraphicalRootTest by testSuite {
    test("assistant display modes retain exact owner and reject stale menus during running") { runtimeScene { _, runtime, owner ->
        val firstBase = pageAgent("markdown-first", runtime, owner)
        val secondBase = pageAgent("markdown-second", runtime, owner)
        val firstStorage = initializedTestStorage()
        val secondStorage = initializedTestStorage()
        firstStorage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("# Alpha heading\n\n**Alpha result**"))))
        secondStorage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("# Beta heading\n\n**Beta result**"))))
        val firstHead = MutableStateFlow(firstStorage.currentHead())
        val firstHistory = createAgentHistoryViewModel(
            AgentHistorySource(InMemoryHistoryProjectionPort(firstStorage, firstHead)),
            owner, MutableStateFlow(false),
        )
        val secondHistory = createAgentHistoryViewModel(
            AgentHistorySource(secondStorage.historyProjection()),
            owner, MutableStateFlow(false),
        )
        val streaming = MutableStateFlow<HistoryStreamingItem?>(null)
        val firstAgent = object : AgentViewModel by firstBase {
            override val turnState = MutableStateFlow<TurnState>(activeTestTurnState())
            override val historyAction = MutableStateFlow<AgentHistoryActionState>(AgentHistoryActionState.None)
            override val history = object : AgentHistoryViewModel by firstHistory {
                override val streamingItem = streaming
                override val presentation = null
            }
        }
        val secondAgent = object : AgentViewModel by secondBase {
            override val turnState = MutableStateFlow<TurnState>(activeTestTurnState())
            override val historyAction = MutableStateFlow<AgentHistoryActionState>(AgentHistoryActionState.None)
            override val history = secondHistory
        }
        val first = object : NavigationAgentTab(51, "first markdown", firstAgent) {
            override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
        }
        val second = object : NavigationAgentTab(52, "second markdown", secondAgent) {
            override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
        }
        val app = object : NavigationApplication(listOf(first, second)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
        }
        app.selectTab(first)
        val failures = mutableListOf<Throwable>()
        val sidebars = TestSidebarPreferences(SidebarSettings(leftWidth = 12, rightWidth = 12))
        val newLineKey = MutableStateFlow(NewLineKey.Enter)
        val scene = OffscreenScene.create(width = 900, height = 800) {
            WithUiRenderer(RasterRootRenderer) {
                ComposeApplicationScreen(app, newLineKey, sidebars, failures::add, { false })
            }
        }
        suspend fun openHistoryMenu() {
            scene.settle("stored history row ready") { scene.hasDescription("History entry 1") }
            scene.contextDescription("History entry 1")
        }
        suspend fun openStreamingMenu() {
            scene.settle("streaming history row ready") { scene.hasDescription("Streaming assistant message") }
            scene.contextDescription("Streaming assistant message")
        }
        try {
            scene.settle("first rendered") { scene.hasText("Alpha heading") && scene.hasText("Alpha result") }
            openHistoryMenu()
            scene.settle { scene.hasText("Show raw") }
            assertFalse(scene.hasText("Revert to here"))
            assertFalse(scene.hasText("Fork from here"))
            scene.click("Show raw")
            scene.settle { scene.hasText("# Alpha heading\n\n**Alpha result**") }
            openHistoryMenu()
            scene.settle { scene.hasText("Show rendered") }
            val retained = assertNotNull(scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Application menu action: history-display-mode") == true
            }.config.getOrNull(SemanticsActions.OnClick)?.action)
            app.selectTab(second)
            retained()
            scene.settle("second rendered") { scene.hasText("Beta heading") && scene.hasText("Beta result") }
            openHistoryMenu()
            scene.settle { scene.hasText("Show raw") }
            scene.click("Show raw")
            scene.settle { scene.hasText("# Beta heading\n\n**Beta result**") }
            app.selectTab(first)
            scene.settle("first choice retained") { scene.hasText("# Alpha heading\n\n**Alpha result**") }

            val noLegacy = MutableSharedFlow<AgentStreamEvent>()
            val assistantStream = TurnStream(RevertClock(0), TurnClock(1), "root-stream-assistant", 0)
            streaming.value = HistoryStreamingItem.Output(
                HistoryStreamingKind.Message,
                noLegacy,
                HistoryStreamingOutput(
                    assistantStream,
                    listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "# Streaming heading\n\n**Streaming result**")),
                ),
            )
            scene.settle("stream rendered") { scene.hasText("Streaming heading") && scene.hasText("Streaming result") }
            openStreamingMenu()
            scene.settle { scene.hasText("Show raw") }
            assertFalse(scene.hasText("Revert to here"))
            scene.click("Show raw")
            scene.settle { scene.hasText("# Streaming heading\n\n**Streaming result**") }
            app.selectTab(second)
            scene.settle("second choice retained during stream") { scene.hasText("# Beta heading\n\n**Beta result**") }
            app.selectTab(first)
            scene.settle("stream choice survives remount") { scene.hasText("# Streaming heading\n\n**Streaming result**") }
            openStreamingMenu()
            scene.settle { scene.hasText("Show rendered") }
            val reasoningStream = TurnStream(RevertClock(0), TurnClock(2), "root-stream-reasoning", 0)
            streaming.value = HistoryStreamingItem.Output(
                HistoryStreamingKind.Reasoning,
                noLegacy,
                HistoryStreamingOutput(
                    reasoningStream,
                    listOf(HistoryStreamingPart.Reasoning(0u, "Reasoning-only stream")),
                ),
            )
            scene.settle("non-assistant stream has no assistant display menu") {
                scene.hasText("Reasoning-only stream") && !scene.hasDescription("Streaming assistant message")
            }
            streaming.value = null
            firstStorage.commit(StableAssistantMessage(listOf(ContentItem.OutputText("# Fresh heading\n\n**Fresh result**"))))
            firstHead.value = firstStorage.currentHead()
            scene.settle("committed message resets display mode") { scene.hasText("Fresh heading") && scene.hasText("Fresh result") }
            assertFalse(scene.hasText("# Fresh heading\n\n**Fresh result**"))
            assertTrue(failures.isEmpty())
        } finally {
            scene.close()
            firstHistory.close()
            secondHistory.close()
            firstBase.closeFixture()
            secondBase.closeFixture()
        }
    } }
    test("sidebar keyboard and accessibility resize exact sides while modal and zero budget preserve preferences") { settingsRootScene { fixture ->
        val session = loadingSession(12, "Keyboard widths")
        val app = object : NavigationApplication(listOf(session)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
        }
        app.navigation.value = app.navigation.value.copy(selection = ApplicationTabSelection.SelectedTab(0))
        val sidebars = TestSidebarPreferences(SidebarSettings(leftWidth = 30, rightWidth = 30))
        var viewport by mutableStateOf(1400)
        val failures = mutableListOf<Throwable>()
        val newLineKey = MutableStateFlow(NewLineKey.Enter)
        val scene = OffscreenScene.create(width = 1400, height = 600) {
            Box(Modifier.width(viewport.dp).height(600.dp)) {
                ComposeApplicationScreen(app, newLineKey, sidebars, failures::add, { false })
            }
        }
        try {
            scene.settle { scene.hasText("Loading Agent…") }
            scene.clickDescription("Sessions")
            scene.clickDescription("History Index")
            scene.settle("both docked splitters") { scene.hasDescription("Resize left sidebar") && scene.hasDescription("Resize right sidebar") }
            fun resizeNode(side: String) = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Resize $side sidebar") == true
            }
            assertTrue(assertNotNull(resizeNode("left").config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.key(Key.DirectionRight)
            scene.settle("left keyboard width; commits ${sidebars.resized}") { sidebars.state.value.leftWidth == 31 }
            assertEquals(ToolWindowSide.Left, sidebars.resized.last().first)
            assertTrue(assertNotNull(resizeNode("right").config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.key(Key.DirectionLeft)
            scene.settle("right keyboard width; commits ${sidebars.resized}") { sidebars.state.value.rightWidth == 31 }
            assertEquals(ToolWindowSide.Right, sidebars.resized.last().first)
            val retainedResize = assertNotNull(resizeNode("left").config.getOrNull(SemanticsActions.SetProgress)?.action)
            assertTrue(retainedResize(33f))
            scene.settle("accessible adjustment reaches the exact side") { sidebars.state.value.leftWidth == 33 }
            assertFalse(retainedResize(Float.NaN))
            val before = sidebars.resized.toList()
            val beforeDrag = scene.descriptionBounds("Left sidebar").width
            val start = scene.descriptionBounds("Resize left sidebar").center
            scene.scene.sendPointerEvent(PointerEventType.Press, start,
                buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            scene.advance()
            scene.scene.sendPointerEvent(PointerEventType.Move, start + Offset(48f, 0f),
                buttons = PointerButtons(isPrimaryPressed = true))
            scene.settle("preview before modal cancellation") { scene.descriptionBounds("Left sidebar").width > beforeDrag }
            assertEquals(before, sidebars.resized, "Drag preview is not a preference commit.")
            app.popup.value = ApplicationPopupState.Settings(null, fixture.root)
            scene.settle("modal disables splitter") { scene.hasText("Input") && resizeNode("left").config.getOrNull(SemanticsProperties.Disabled) != null }
            scene.scene.sendPointerEvent(PointerEventType.Release, start + Offset(48f, 0f),
                buttons = PointerButtons(), button = PointerButton.Primary)
            assertFalse(retainedResize(38f))
            assertEquals(before, sidebars.resized)
            assertEquals(beforeDrag, scene.descriptionBounds("Left sidebar").width, "Modal cancellation clears preview without committing.")
            app.popup.value = ApplicationPopupState.Closed
            scene.settle { !scene.hasText("Input") }
            val original = sidebars.state.value
            val width = scene.descriptionBounds("Left sidebar").width
            viewport = 32
            scene.settle { !scene.hasDescription("Left sidebar") && !scene.hasDescription("Right sidebar") }
            assertTrue(scene.railSelected("Sessions") && scene.railSelected("History Index"))
            assertEquals(original, sidebars.state.value)
            viewport = 1400
            scene.settle { scene.hasDescription("Left sidebar") && scene.descriptionBounds("Left sidebar").width == width }
            assertEquals(before, sidebars.resized)
            assertFalse(scene.hasDescription("Collapse Sessions"))
            scene.clickDescription("Sessions")
            scene.settle { !scene.hasDescription("Left sidebar") }
            scene.clickDescription("Sessions")
            scene.settle { scene.hasDescription("Left sidebar") }
            val collapse = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Collapse right sidebar") == true
            }
            assertTrue(assertNotNull(collapse.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.key(Key.Enter)
            scene.settle { !scene.hasDescription("Right sidebar") && scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History Index") == true &&
                    it.config.getOrNull(SemanticsProperties.Focused) == true
            } }
            scene.key(Key.Enter)
            scene.settle { scene.hasDescription("Collapse right sidebar") }
            assertTrue(failures.isEmpty())
            scene.frame()
        } finally { scene.close() }
    } }

    test("graphical root keeps captured tabs and converts physical sidebar drag into logical columns") { runtimeScene { _, runtime, owner ->
        val first = loadingSession(1, "first")
        val secondAgent = pageAgent("second", runtime, owner)
        val second = object : NavigationAgentTab(2, "second", secondAgent) {
            override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
        }
        val closed = mutableListOf<AgentTabViewModel>()
        val app = object : NavigationApplication(listOf(first, second)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            override suspend fun closeTab(target: AgentTabViewModel): Boolean {
                closed += target
                val current = navigation.value
                navigation.value = ApplicationNavigationState(
                    current.tabs.filterNot { (it as? ApplicationTab.BuiltInAgent)?.tab === target }, ApplicationTabSelection.SelectedTab(0),
                )
                return true
            }
        }
        app.navigation.value = app.navigation.value.copy(selection = ApplicationTabSelection.SelectedTab(0))
        val sidebars = TestSidebarPreferences(SidebarSettings(leftWidth = 30, rightWidth = 30))
        val failures = mutableListOf<Throwable>()
        val newLineKey = MutableStateFlow(NewLineKey.ShiftEnter)
        val scene = OffscreenScene.create(width = 1400, height = 600) {
            WithUiRenderer(RasterRootRenderer) {
                ComposeApplicationScreen(app, newLineKey, sidebars, failures::add, { false })
            }
        }
        try {
            scene.settle { scene.hasText("Loading Agent…") && sidebars.initialViewport != null }
            assertTrue(assertNotNull(sidebars.initialViewport) in 20..400) // scene width is 1400 physical pixels
            scene.click("second")
            scene.settle { app.selected.singleOrNull() === second }
            scene.contextTabText("second")
            scene.settle { scene.hasText("Session #2") && scene.hasText("Close tab") }
            scene.click("Close tab")
            scene.settle { closed.singleOrNull() === second && !scene.hasText("Session #2") }
            assertSame(first, app.navigation.value.selectedSession)
            assertFalse(scene.hasText("Sessions"))
            scene.clickDescription("Sessions")
            scene.clickDescription("History Index")
            scene.settle { scene.hasDescription("Left sidebar") && scene.hasDescription("Right sidebar") }
            val initial = scene.descriptionBounds("Left sidebar").width
            scene.dragRootSplitter(48f)
            scene.settle("one drag commit") { sidebars.resized.isNotEmpty() }
            val columns = sidebars.resized.single().second
            assertEquals(ToolWindowSide.Left, sidebars.resized.single().first)
            assertTrue(columns in 31.0..42.0, "Expected columns near the original 30, not a raw pixel value: $columns")
            assertTrue(scene.descriptionBounds("Left sidebar").width > initial)
            scene.clickDescription("Tasks")
            scene.settle { scene.hasText("Tasks unavailable") && scene.railSelected("Tasks") }
            assertFalse(scene.hasDescription("ACP Sessions"))
            scene.clickDescription("Schedules")
            scene.settle { scene.hasText("Schedules unavailable") && scene.railSelected("Schedules") }
            scene.clickDescription("Sessions")
            scene.settle { scene.railSelected("Sessions") }
            sidebars.resizeLeft(46)
            scene.settle("integer Settings width change") { scene.descriptionBounds("Left sidebar").width > initial * 1.4f }
            assertFalse(scene.hasDescription("Sidebar content right"))
            val rightWidth = scene.descriptionBounds("Right sidebar").width
            scene.clickDescription("Terminal")
            scene.settle { scene.railSelected("Terminal") && scene.hasText("Select a session to use this tool window.") }
            assertFalse(scene.railSelected("History Index"))
            assertTrue(scene.railSelected("Sessions"))
            assertEquals(rightWidth, scene.descriptionBounds("Right sidebar").width)
            scene.clickDescription("Sessions")
            scene.settle { !scene.hasDescription("Left sidebar") }
            assertEquals(ToolWindowId.TerminalSessions, sidebars.state.value.activeRight)
            assertTrue(scene.hasDescription("Right sidebar"))
            assertTrue(failures.isEmpty())
            scene.frame()
        } finally { scene.close() }
        assertEquals(0, first.closeCount + second.closeCount + app.closeCount)
    } }
    test("narrow loading root keeps finite main viewport and mounted sidebar controls without a DOM substitute") { offscreenTest {
        val session = loadingSession(4, "narrow")
        val app = object : NavigationApplication(listOf(session)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
        }
        app.navigation.value = app.navigation.value.copy(selection = ApplicationTabSelection.SelectedTab(0))
        val sidebars = TestSidebarPreferences(
            SidebarSettings(leftWidth = 12, rightWidth = 12, activeLeft = Json.decodeFromString<ToolWindowId>("\"acp_sessions\""),
                activeRight = ToolWindowId.HistoryIndex),
        )
        val failures = mutableListOf<Throwable>()
        val newLineKey = MutableStateFlow(NewLineKey.Enter)
        val scene = OffscreenScene.create {
            Box(Modifier.width(320.dp).height(500.dp)) {
                ComposeApplicationScreen(app, newLineKey, sidebars, failures::add, { false })
            }
        }
        try {
            scene.settle { scene.hasText("Loading Agent…") }
            scene.settle { scene.hasDescription("Left sidebar") && scene.hasDescription("Dismiss sidebar") }
            assertFalse(scene.hasDescription("Right sidebar"))
            val main = scene.descriptionBounds("Session surface")
            val left = scene.descriptionBounds("Left sidebar")
            assertTrue(main.width >= 150f && main.height > 0f)
            assertTrue(left.width >= 220f)
            assertEquals(main.left, left.left)
            assertTrue(left.right <= main.right)
            assertTrue(scene.descriptionBounds("Sessions").right <= main.left)
            assertTrue(main.right <= scene.descriptionBounds("History Index").left)
            assertTrue(scene.descriptionBounds("History Index").right <= 320f)
            scene.clickDescription("History Index")
            scene.settle { scene.hasDescription("Right sidebar") && !scene.hasDescription("Left sidebar") }
            val right = scene.descriptionBounds("Right sidebar")
            assertTrue(right.width >= 220f)
            assertEquals(main.right, right.right)
            assertTrue(failures.isEmpty())
            scene.frame()
        } finally { scene.close() }
        assertEquals(0, session.closeCount)
    } }
}

/** Raster-only editor leaf for an offscreen root; actual browser input needs a DOM viewport. */
private object RasterRootRenderer : UiRenderer {
    @Composable override fun UiTheme(content: @Composable () -> Unit) = content()
    @Composable override fun UiColumn(content: @Composable () -> Unit) { Column { content() } }
    @Composable override fun UiActions(content: @Composable () -> Unit) { Row { content() } }
    @Composable override fun UiText(text: String, role: UiTextRole, maximumLines: Int) {
        Text(text, maxLines = maximumLines)
    }
    @Composable override fun UiProse(text: String, role: UiTextRole) { Text(text) }
    @Composable override fun UiAction(
        label: String, onClick: () -> Unit, enabled: Boolean, autoFocus: Boolean, role: UiActionRole,
    ) { Button(onClick, enabled = enabled) { Text(label) } }
    @Composable override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
        onSubmit: (String, Int) -> Unit, label: String, enabled: Boolean, readOnly: Boolean,
        autoFocus: Boolean, multiline: Boolean, maximumLines: Int, submitKey: SubmitKey, revision: Long?,
    ) { Text(label) }
}

private fun loadingSession(index: Int, name: String): NavigationAgentTab =
    object : NavigationAgentTab(index, name, SidebarTestAgent()) {
        override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Loading)
    }.also { it.agent.value = null }

private fun OffscreenScene.railSelected(label: String): Boolean = nodes().any {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true &&
        it.config.getOrNull(SemanticsProperties.Selected) == true
}

private fun OffscreenScene.descriptionBounds(description: String) = nodes().first {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
}.boundsInWindow

private fun OffscreenScene.contextTabText(label: String) {
    val position = text(label).boundsInWindow.center
    scene.sendPointerEvent(PointerEventType.Press, position, buttons = PointerButtons(isSecondaryPressed = true), button = PointerButton.Secondary)
    scene.sendPointerEvent(PointerEventType.Release, position, buttons = PointerButtons(), button = PointerButton.Secondary)
}

private suspend fun OffscreenScene.dragRootSplitter(delta: Float) {
    val start = descriptionBounds("Resize left sidebar").center
    scene.sendPointerEvent(PointerEventType.Press, start, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
    advance()
    val end = start + Offset(delta, 0f)
    scene.sendPointerEvent(PointerEventType.Move, end, buttons = PointerButtons(isPrimaryPressed = true))
    settle("left splitter follows pointer") { descriptionBounds("Resize left sidebar").center.x > start.x }
    scene.sendPointerEvent(PointerEventType.Release, end, buttons = PointerButtons(), button = PointerButton.Primary)
}
