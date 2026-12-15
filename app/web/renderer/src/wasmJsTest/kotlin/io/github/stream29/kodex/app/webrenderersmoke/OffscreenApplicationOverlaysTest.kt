@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.RenameSessionPopupViewModel
import io.github.stream29.kodex.app.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.compose.*
import io.github.stream29.kodex.cli.sessioncatalog.SessionCatalogPanel
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.cli.historyindex.HistoryIndexMenuAction
import io.github.stream29.kodex.cli.historyindex.HistoryIndexMenuOpening
import io.github.stream29.kodex.cli.historyindex.HistoryIndexRenderer
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.cli.settings.SidebarContent
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val offscreenApplicationOverlaysTest by testSuite {
    test("only the top scene restores a safe button after a real focus gap") { offscreenTest {
        var open by mutableStateOf(false)
        lateinit var root: SceneFocusScope
        lateinit var dialog: SceneFocusScope
        lateinit var clearRoot: () -> Unit
        lateinit var clearDialog: () -> Unit
        val scene = OffscreenScene.create {
            root = checkNotNull(LocalSceneFocusScope.current)
            val manager = LocalFocusManager.current
            clearRoot = { manager.clearFocus() }
            CompactTextButton({}) { Text("First") }
            CompactTextButton({}, Modifier.sceneFocusAnchor()) { Text("Safe") }
            if (open) EditorDialog({ open = false }) {
                dialog = checkNotNull(LocalSceneFocusScope.current)
                val popupManager = LocalFocusManager.current
                clearDialog = { popupManager.clearFocus() }
                Column {
                    CompactTextButton({}) { Text("Other") }
                    CompactTextButton({}, Modifier.sceneFocusAnchor()) { Text("Cancel") }
                }
            }
        }
        try {
            scene.settle { scene.overlayTextFocused("Safe") }
            clearRoot()
            assertFalse(root.hasFocus)
            scene.advance()
            assertFalse(root.hasFocus)
            scene.settle { scene.overlayTextFocused("Safe") }
            open = true
            scene.settle { scene.overlayTextFocused("Cancel") }
            assertTrue(dialog.isTop && !root.isTop)
            clearRoot()
            clearDialog()
            scene.settle { scene.overlayTextFocused("Cancel") }
            assertFalse(root.hasFocus)
            open = false
            scene.settle { root.isTop && scene.overlayTextFocused("Safe") }
        } finally { scene.close() }
    } }

    for (kind in FocusOverlayKind.entries) {
        test("$kind hides only the underlying independent scene's focus ring") { offscreenTest {
            var open by mutableStateOf(false)
            var color = Color.Unspecified
            val position = object : PopupPositionProvider {
                override fun calculatePosition(
                    anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
                ): IntOffset = IntOffset(160, 90)
            }
            val scene = OffscreenScene.create(width = 440, height = 360) {
                color = MaterialTheme.colorScheme.primary
                Surface {
                    Row {
                        ToolWindowIconButton("Main rail", ToolWindowIcon.Sessions, {})
                        Box(Modifier.padding(start = 160.dp, top = 90.dp)) {
                            val layer: @Composable () -> Unit = {
                                Column {
                                    Text("Overlay")
                                    CompactTextButton({}, modifier = Modifier.width(100.dp)) { Text("Layer action") }
                                }
                            }
                            when (kind) {
                                FocusOverlayKind.Dialog -> if (open) EditorDialog(
                                    { open = false }, DialogProperties(scrimColor = Color.Transparent), content = layer,
                                )
                                FocusOverlayKind.Popup -> if (open) EditorPopup(
                                    position, { open = false }, PopupProperties(focusable = true), content = layer,
                                )
                                FocusOverlayKind.Dropdown -> EditorDropdownMenu(open, { open = false }) { layer() }
                                FocusOverlayKind.PassivePopup -> if (open) EditorPopup(position, content = { Text("Overlay") })
                            }
                        }
                    }
                }
            }
            fun rail() = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Main rail") == true
            }
            fun focused() = rail().config.getOrNull(SemanticsProperties.Focused) == true
            fun hasRing(): Boolean {
                val bounds = rail().boundsInWindow
                return color in scene.pixels(bounds.center.x.toInt(), bounds.top.toInt()..(bounds.top.toInt() + 1))
            }
            try {
                scene.settle { scene.hasDescription("Main rail") }
                scene.requestFocus(rail())
                scene.settle { focused() }
                assertTrue(hasRing())
                open = true
                scene.settle { scene.hasTextInSeparateOwnerFromDescription("Overlay", "Main rail") }
                assertTrue(focused(), "The main scene retains physical focus")
                assertEquals(kind == FocusOverlayKind.PassivePopup, hasRing())
                if (kind != FocusOverlayKind.PassivePopup) {
                    val action = generateSequence(scene.text("Layer action")) { it.parent }.first {
                        it.config.contains(SemanticsProperties.Focused)
                    }
                    scene.requestFocus(action)
                    scene.settle { scene.overlayTextFocused("Layer action") }
                    val bounds = scene.text("Layer action").boundsInWindow
                    assertTrue(color in scene.pixels(
                        bounds.center.x.toInt(), (bounds.top.toInt() - 10)..(bounds.top.toInt() - 1),
                    ))
                }
                open = false
                scene.settle { !scene.hasText("Overlay") }
                assertTrue(focused())
                assertTrue(hasRing())
            } finally { scene.close() }
        } }
    }

    test("catalog menu dismissal cannot steal focus from the root dialog its action opened") { offscreenTest {
        var dialog by mutableStateOf(false)
        val entry = catalogFixtureRow(AgentId(88), "Dialog source")
        val scene = OffscreenScene.create {
            val focusManager = LocalFocusManager.current
            CompositionLocalProvider(LocalSidebarFocusRestoreAllowed provides { !dialog }) {
                SessionCatalogPanel(
                    "Sessions", listOf(SessionGroupRow.Entry(null, entry, false)), false, {},
                    rememberComposeSessionGroupsRenderer(), { throw it }, onOpen = {}, onSetCompletion = null,
                    onRename = {
                        dialog = true
                        focusManager.clearFocus()
                    }, current = { true },
                )
                if (dialog) ApplicationDialog("Rename root", { dialog = false }) {
                    UiActions { UiAction("Dismiss dialog", { dialog = false }, autoFocus = true) }
                }
            }
        }
        try {
            scene.settle { scene.hasText("Dialog source") }
            scene.contextText("Dialog source")
            scene.settle { scene.overlayTextFocused("Rename") && scene.overlayTextFocused("Dialog source") }
            scene.click("Rename")
            scene.settle { !scene.hasText("Rename") && scene.overlayTextFocused("Dismiss dialog") }
            scene.advance()
            assertTrue(scene.overlayTextFocused("Dismiss dialog"))
            assertFalse(scene.overlayTextFocused("Dialog source"))
        } finally { scene.close() }
    } }

    test("ACP Index mutating actions require a ready idle binding and recheck retained callbacks") { offscreenTest {
        val firstIndex = IndexRenderFixture(listOf(3))
        val otherIndex = IndexRenderFixture(listOf(3))
        firstIndex.window.value = firstIndex.window.value.copy(entries = firstIndex.window.value.entries.map {
            it.copy(editableUserText = "editable")
        })
        val requests = mutableListOf<Pair<Int, Long>>()
        val first = object : SidebarTestAgent(historyIndex = firstIndex) {
            override val state = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.Empty)
            override val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
            override val coreSync = MutableStateFlow(AgentCoreSyncState.Ready)
            override val settings = MutableStateFlow(KodexAgentSettings(
                cwd = AgentCwd("local", "."),
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test-client")),
            ))
            override suspend fun forkHistory(untilExclusive: Int, expectedGeneration: Long): AgentId {
                requests += untilExclusive to expectedGeneration
                return AgentId(81)
            }
        }
        val other = object : SidebarTestAgent(historyIndex = otherIndex) {
            override val state = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.Empty)
            override val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
        }
        val firstTab = NavigationSession(13, "source", first)
        val otherTab = NavigationSession(25, "other", other)
        val opened = mutableListOf<AgentId>()
        val app = object : NavigationApplication(listOf(firstTab, otherTab)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            override suspend fun openSession(rootAgentId: AgentId): PersistedSessionViewModel {
                opened += rootAgentId
                return firstTab
            }
        }
        app.selectTab(firstTab)
        var actions: List<HistoryIndexMenuAction> = emptyList()
        val scene = OffscreenScene.create {
            val navigation by app.navigation.collectAsState()
            val agent = assertNotNull(navigation.selectedTab?.agent?.value)
            RootSidebarHost(
                agent, SidebarContent.TerminalSessions, ApplicationPopupState.Closed,
                application = app,
                readActions = { actions = it },
            )
        }
        try {
            fun hasAllEdits() =
                scene.hasText("Revert to here") && scene.hasText("Revert and edit") && scene.hasText("Fork from here")
            fun hasOnlyNavigation() =
                scene.hasText("Go to") && !scene.hasText("Revert to here") && !scene.hasText("Revert and edit") &&
                    !scene.hasText("Fork from here")
            scene.settle { scene.hasDescription("History index 3") }
            scene.contextDescription("History index 3")
            scene.settle { hasAllEdits() }
            val runningStaleFork = actions.single { it.label == "Fork from here" }.onClick
            first.turnState.value = activeTestTurnState()
            runningStaleFork() // Before recomposition, admission must consult the actual Agent state.
            scene.settle { hasOnlyNavigation() }
            assertTrue(requests.isEmpty())
            first.turnState.value = TurnState.NotActive
            scene.settle { hasAllEdits() }
            val syncingStaleFork = actions.single { it.label == "Fork from here" }.onClick
            first.coreSync.value = AgentCoreSyncState.Reconnecting
            syncingStaleFork()
            scene.settle { hasOnlyNavigation() }
            assertTrue(requests.isEmpty())
            first.coreSync.value = AgentCoreSyncState.Ready
            scene.settle { hasAllEdits() }
            val selectionStaleFork = actions.single { it.label == "Fork from here" }.onClick
            app.selectTab(otherTab)
            selectionStaleFork()
            scene.settle { !scene.hasText("Go to") }
            assertTrue(requests.isEmpty())
            app.selectTab(firstTab)
            scene.settle { scene.hasDescription("History index 3") }
            scene.contextDescription("History index 3")
            scene.settle { scene.hasText("Fork from here") }
            scene.click("Fork from here")
            scene.settle { opened == listOf(AgentId(81)) }
            assertEquals(listOf(4 to 7L), requests)
            assertEquals(ApplicationTabSelection.SelectedTab(0), app.navigation.value.selection)
        } finally { scene.close(); firstIndex.close(); otherIndex.close() }
    } }
    test("root admits exact Shell and Index children and stale dismiss cannot close a replacement menu") { offscreenTest {
        val firstShell = SidebarTestShell(7, "first")
        val secondShell = SidebarTestShell(8, "second")
        val firstIndex = IndexRenderFixture(listOf(3))
        val secondIndex = IndexRenderFixture(listOf(3))
        val first = SidebarTestAgent(MutableStateFlow(terminalMap(firstShell)), firstIndex)
        val second = SidebarTestAgent(MutableStateFlow(terminalMap(secondShell)), secondIndex)
        var selected by mutableStateOf<AgentViewModel>(first)
        var state: ApplicationOverlayState? = null
        val scene = OffscreenScene.create {
            RootSidebarHost(selected, SidebarContent.TerminalSessions, ApplicationPopupState.Closed) { state = it }
        }
        try {
            scene.settle { scene.hasDescription(firstShell.description) && scene.hasDescription("History index 3") }
            scene.contextDescription(firstShell.description)
            scene.settle { scene.hasText("Kill terminal") }
            assertTrue(scene.hasText("Terminal: ${firstShell.id.value}"))
            assertTrue(scene.hasText("Environment: ${firstShell.environmentName}"))
            val overlays = assertNotNull(state)
            val oldShellMenu = assertIs<ApplicationOverlayMenu.Shell>(overlays.menu)
            assertSame(firstShell, oldShellMenu.opening.interaction.session)
            scene.escape()
            scene.settle { overlays.menu == null }
            scene.contextDescription("History index 3")
            scene.settle { scene.hasText("Go to") && !scene.hasText("Kill terminal") }
            val indexMenu = assertIs<ApplicationOverlayMenu.Index>(overlays.menu)
            assertSame(firstIndex, indexMenu.opening.interaction.target.viewModel)
            assertFalse(overlays.dismissMenu(oldShellMenu))
            scene.click("Go to")
            scene.settle { overlays.menu == null && firstIndex.scrolled.size == 1 }
            assertEquals(listOf(7L to 3), firstIndex.scrolled)
            scene.contextDescription(firstShell.description)
            scene.settle { scene.hasText("Kill terminal") }
            selected = second
            scene.settle { overlays.menu == null && !scene.hasText("Kill terminal") }
            assertEquals(0, firstShell.closeCount + secondShell.closeCount)
            scene.contextDescription(secondShell.description)
            scene.settle { scene.hasText("Kill terminal") }
            val replacement = assertIs<ApplicationOverlayMenu.Shell>(overlays.menu)
            assertSame(secondShell, replacement.opening.interaction.session)
            assertFalse(overlays.dismissMenu(oldShellMenu))
            scene.click("Kill terminal")
            scene.settle { overlays.menu == null && secondShell.closeCount == 1 }
            assertEquals(0, firstShell.closeCount)
            assertTrue(secondIndex.scrolled.isEmpty())
            scene.frame()
        } finally { scene.close(); firstIndex.close(); secondIndex.close() }
        assertEquals(0, first.closeCount + second.closeCount)
    } }
    test("root content and Application popup changes retire hover without disposing borrowed processes") { offscreenTest {
        val shell = SidebarTestShell(7, "echo full hover", "Inspect hover fixture")
        val index = IndexRenderFixture(listOf(3))
        val agent = SidebarTestAgent(MutableStateFlow(terminalMap(shell)), index)
        val session = NavigationSession(31, "popup owner", agent)
        val rename = createSessionRenameViewModel("popup owner") { error("No rename operation in overlay context fixture") }
        val dialog = ApplicationPopupState.RenameSession(object : RenameSessionPopupViewModel, SessionRenameViewModel by rename {
            override val target = session
        })
        var content by mutableStateOf(SidebarContent.TerminalSessions)
        var popup by mutableStateOf<ApplicationPopupState>(ApplicationPopupState.Closed)
        var state: ApplicationOverlayState? = null
        val scene = OffscreenScene.create { RootSidebarHost(agent, content, popup) { state = it } }
        try {
            scene.settle { scene.hasDescription(shell.description) }
            scene.moveOver(shell.description)
            scene.settle { scene.hasText("Terminal: ${shell.id.value}") && scene.hasText(shell.command) }
            assertTrue(scene.hasText("Inspect hover fixture"))
            val overlays = assertNotNull(state)
            val oldHover = assertNotNull(overlays.hover)
            content = SidebarContent.None
            scene.settle { overlays.hover == null && !scene.hasText(shell.command) }
            content = SidebarContent.TerminalSessions
            scene.settle { scene.hasDescription(shell.description) }
            scene.moveOver("History index 3")
            scene.moveOver(shell.description)
            scene.settle { scene.hasText("Terminal: ${shell.id.value}") && scene.hasText(shell.command) }
            val replacement = assertNotNull(overlays.hover)
            assertNotSame(oldHover, replacement)
            assertFalse(overlays.dismissHover(oldHover))
            assertSame(replacement, overlays.hover)
            popup = dialog
            scene.settle { overlays.hover == null && overlays.menu == null && !scene.hasText(shell.command) }
            assertEquals(0, shell.closeCount + agent.closeCount + session.closeCount)
            scene.frame()
        } finally { scene.close(); rename.close(); index.close() }
    } }
}

private enum class FocusOverlayKind { Dialog, Popup, Dropdown, PassivePopup }

/** Real sidebar/menu/hover renderer, without an Application dialog or DOM editor host. */
@Composable
private fun RootSidebarHost(
    selected: AgentViewModel, left: SidebarContent, popup: ApplicationPopupState,
    application: ApplicationViewModel? = null,
    readActions: ((List<HistoryIndexMenuAction>) -> Unit)? = null,
    observe: (ApplicationOverlayState) -> Unit = {},
) {
    val state = rememberApplicationOverlays(selected, left, SidebarContent.HistoryIndex, popup)
    observe(state)
    @Composable fun renderer(side: SessionSidebarSide) = rememberComposeSessionSidebarRenderer(
        onShellHoverChanged = { origin, entered -> state.hoverChanged(ApplicationOverlayHover.Shell(side, origin), entered) },
        onOpenShellMenu = { state.openMenu(ApplicationOverlayMenu.Shell(side, it)) },
        onIndexHoverChanged = { origin, entered -> state.hoverChanged(ApplicationOverlayHover.Index(side, origin), entered) },
        onOpenIndexMenu = { state.openMenu(ApplicationOverlayMenu.Index(side, it)) },
    )
    val shell = renderer(SessionSidebarSide.Left)
    val right = renderer(SessionSidebarSide.Right)
    Row(Modifier.fillMaxWidth().height(280.dp)) {
        Box(Modifier.width(340.dp)) { SessionSidebarContent(SessionSidebarSide.Left, left, selected, shell, {}) }
        Box(Modifier.width(340.dp)) { SessionSidebarContent(SessionSidebarSide.Right, SidebarContent.HistoryIndex, selected, right, {}) }
    }
    val index = rememberComposeHistoryIndexRenderer()
    val capturing = if (readActions == null) index else object : HistoryIndexRenderer by index {
        @Composable override fun Menu(
            opening: HistoryIndexMenuOpening, timestamp: String?, actions: List<HistoryIndexMenuAction>,
            onDismiss: () -> Unit,
        ) {
            readActions(actions)
            index.Menu(opening, timestamp, actions, onDismiss)
        }
    }
    ApplicationSidebarOverlaysContent(state, selected, shell, capturing, application = application)
}

private fun OffscreenScene.moveOver(description: String) {
    val node = nodes().first {
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
    }
    scene.sendPointerEvent(PointerEventType.Move, node.boundsInWindow.center)
}
