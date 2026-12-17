package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.FrontendToastHost
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.compose.*
import io.github.stream29.kodex.cli.agent.*
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.cli.settings.NewLineKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*
import kotlin.time.Instant
import kotlin.time.Duration.Companion.milliseconds

val offscreenApplicationMenusTest by testSuite {
    test("whole-tab menus copy exact IDs, enforce entity-scoped archive vs completion, and disable subtree deletion live") { offscreenTest {
        val root = NavigationAgentTab(61, "Root fixture", NavigationAgent())
        val childAgent = NavigationAgent()
        val child = NavigationAgentTab(62, "Child fixture", childAgent, AgentTabRole.Subagent(root.agentId, root.agentId))
        val operations = mutableListOf<String>()
        val closed = mutableListOf<AgentId>()
        val copied = mutableListOf<String>()
        val toastHost = FrontendToastHost(CoroutineScope(currentCoroutineContext()))
        val app = object : NavigationApplication(listOf(root, child)) {
            override suspend fun archiveSession(target: AgentTabViewModel, closeTab: Boolean): Boolean {
                operations += (if (closeTab) "archive-and-close" else "archive") + ":${target.agentId.value}"
                return true
            }
            override suspend fun unarchiveSession(target: AgentTabViewModel): Boolean {
                operations += "unarchive:${target.agentId.value}"
                return true
            }
            override suspend fun completeAgent(target: AgentTabViewModel, outcome: AgentCompletionOutcome): Boolean {
                operations += "complete:${target.agentId.value}:$outcome"
                return true
            }
            override suspend fun reopenAgent(target: AgentTabViewModel): Boolean {
                operations += "reopen:${target.agentId.value}"
                return true
            }
            override suspend fun closeTab(target: AgentTabViewModel): Boolean {
                closed += target.agentId
                return true
            }
        }
        app.navigation.value = builtInNavigation(listOf(root, child), ApplicationTabSelection.SelectedTab(0),
            mapOf(child.agentId to root.agentId))
        var opening by mutableStateOf<ApplicationTabMenuTarget?>(null)
        val scene = OffscreenScene.create(width = 550, height = 460) {
            val navigation by app.navigation.collectAsState()
            val tabs = collectApplicationTabBar(navigation)
            val copy = rememberBrowserIdCopy(toastHost) { copied += it; true }
            Box {
                ApplicationTabBarContent(app, navigation, tabs, rememberComposeSessionTabBarRenderer(), { throw it }, { opening = it })
                ApplicationMenusContent(
                    app, navigation, null, opening, null, rememberComposeApplicationMenuRenderer(),
                    admitTab = { candidate -> if (opening === candidate) { opening = null; true } else false },
                    admitHistory = { false }, focusEditedComposer = {}, onOperationFailure = { throw it },
                    onCopyText = copy, tabs = tabs,
                )
            }
            FrontendToastOverlay(toastHost.toasts.collectAsState().value, toastHost::dismissToast, Modifier.height(40.dp))
        }
        fun assertNoMiddleDot() {
            val texts = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
            assertTrue(texts.none { '\u00B7' in it }, "Menus must not render U+00B7: $texts")
        }
        try {
            scene.settle { scene.hasDescription("Close tab: Root fixture") && scene.hasDescription("Close tab: Child fixture") }
            scene.contextDescription("Close tab: Root fixture")
            scene.settle { scene.menuFocused("copy-id") }
            assertTrue(scene.hasText("Session #61") && scene.hasText("Status: Active"))
            assertTrue(scene.hasText("Archive") && scene.hasText("Archive and close"))
            assertFalse(scene.hasText("Complete as successful") || scene.hasText("Complete as failed") || scene.hasText("Reopen") || scene.hasText("Stop"))
            assertNoMiddleDot()
            assertTrue(closed.isEmpty())
            childAgent.turnState.value = activeTestTurnState()
            child.running.value = true
            scene.settle(waitForIdle = false) {
                scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Application menu action: delete") == true &&
                        it.config.getOrNull(SemanticsProperties.Disabled) != null
                }
            }
            scene.click("Delete")
            assertNotNull(opening)
            scene.key(Key.MoveEnd)
            scene.settle(waitForIdle = false) { scene.menuFocused("archive-and-close") }
            scene.key(Key.MoveHome)
            scene.settle(waitForIdle = false) { scene.menuFocused("copy-id") }
            scene.key(Key.Enter)
            scene.settle(waitForIdle = false) { copied == listOf("61") && scene.hasText("Session ID copied") && opening == null }
            childAgent.turnState.value = TurnState.NotActive
            child.running.value = false
            scene.contextDescription("Close tab: Root fixture")
            scene.settle { scene.hasText("Archive and close") }
            scene.click("Archive and close")
            scene.settle { operations == listOf("archive-and-close:61") }
            scene.contextDescription("Close tab: Root fixture")
            scene.settle { scene.hasText("Archive") }
            scene.click("Archive")
            scene.settle { operations == listOf("archive-and-close:61", "archive:61") }

            // Scheduled and unloaded (null) root lifecycles omit all archive items.
            root.sessionLifecycle.value = SessionLifecycle.Scheduled
            scene.contextDescription("Close tab: Root fixture")
            scene.settle { scene.hasText("Status: Scheduled") && scene.hasText("Delete") }
            assertFalse(scene.hasText("Archive") || scene.hasText("Archive and close") || scene.hasText("Unarchive"))
            assertFalse(scene.hasText("Complete as successful") || scene.hasText("Reopen"))
            assertNoMiddleDot()
            scene.escape()
            scene.settle { opening == null }

            root.sessionLifecycle.value = null
            scene.contextDescription("Close tab: Root fixture")
            scene.settle { scene.hasText("Session #61") && scene.hasText("Delete") }
            assertFalse(scene.hasText("Archive") || scene.hasText("Archive and close") || scene.hasText("Unarchive"))
            scene.escape()
            scene.settle { opening == null }

            root.sessionLifecycle.value = SessionLifecycle.Archived(Instant.parse("2026-12-01T00:00:00Z"))
            scene.contextDescription("Close tab: Root fixture")
            scene.settle { scene.hasText("Status: Archived") && scene.hasText("Unarchive") }
            assertFalse(scene.hasText("Archive") || scene.hasText("Reopen") || scene.hasText("Complete as successful"))
            scene.click("Unarchive")
            scene.settle { operations.lastOrNull() == "unarchive:61" }

            // Child tab allows completion while running and never closes the tab on completion.
            childAgent.turnState.value = activeTestTurnState()
            child.running.value = true
            scene.contextDescription("Close tab: Child fixture")
            scene.settle(waitForIdle = false) { scene.menuFocused("copy-id") && scene.hasText("Copy agent ID") }
            assertTrue(scene.hasText("Agent #62") && scene.hasText("Status: Open, Running"))
            assertTrue(scene.hasText("Complete as successful") && scene.hasText("Complete as failed"))
            assertFalse(scene.hasText("Complete as successful and close") || scene.hasText("Rename") ||
                scene.hasText("Archive") || scene.hasText("Unarchive") || scene.hasText("Delete") || scene.hasText("Stop"))
            assertNoMiddleDot()
            scene.key(Key.Enter)
            scene.settle(waitForIdle = false) { copied == listOf("61", "62") && scene.hasText("Agent ID copied") && opening == null }
            scene.key(Key.F10, shift = true)
            scene.settle(waitForIdle = false) { scene.hasText("Complete as successful") }
            scene.click("Complete as successful")
            scene.settle(waitForIdle = false) { operations.size == 4 && operations.last() == "complete:62:Success" }
            assertTrue(closed.isEmpty(), "Completing a child tab must not close the tab")

            child.completion.value = AgentStateValue.Completed.Failure(null, false)
            scene.contextDescription("Close tab: Child fixture")
            scene.settle(waitForIdle = false) { scene.hasText("Status: Failed, Running") && scene.hasText("Reopen") }
            scene.click("Reopen")
            scene.settle(waitForIdle = false) { operations.size == 5 && operations.last() == "reopen:62" }
            childAgent.turnState.value = TurnState.NotActive
            child.running.value = false

            child.lifecycle.value = PersistedSessionLifecycleState.Failed("open failed")
            child.agent.value = null
            scene.contextDescription("Close tab: Child fixture")
            scene.settle { scene.hasText("Copy agent ID") && scene.hasText("Close tab") }
            assertFalse(scene.hasText("Reopen") || scene.hasText("Complete as successful") || scene.hasText("Complete as failed"))
            scene.click("Close tab")
            scene.settle { closed == listOf(child.agentId) }
        } finally { scene.close() }
    } }

    test("read-only assistant menu exposes display only and never admits history edits") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("markdown-menu", runtime, owner)
        agent.turnState.value = activeTestTurnState()
        val session = NavigationAgentTab(91, "markdown", agent)
        val app = object : NavigationApplication(listOf(session)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
        }
        app.navigation.value = builtInNavigation(listOf(session), ApplicationTabSelection.SelectedTab(0))
        var timestampReads = 0
        val message = object : MessageHistoryItemViewModel {
            override val index = 1
            override val state = MutableStateFlow<MessageHistoryItemState>(MessageHistoryItemState.Ready(
                StableAssistantMessage(listOf(ContentItem.OutputText("# Test"))), 0.milliseconds, null,
            ))
            override suspend fun readTimestamp(): Instant? { timestampReads++; return null }
        }
        var toggles = 0
        val placement = object : ApplicationHistoryMenuPlacement {}
        var opening by mutableStateOf<ApplicationHistoryMenuOpening?>(null)
        var observed = emptyList<ApplicationMenuEntry>()
        val scene = OffscreenScene.create {
            val graphical = rememberComposeApplicationMenuRenderer()
            val renderer = object : ApplicationMenuRenderer by graphical {
                override fun isHistoryPlaced(placement: ApplicationHistoryMenuPlacement) = true
                @Composable override fun History(
                    placement: ApplicationHistoryMenuPlacement, entries: List<ApplicationMenuEntry>, onDismiss: () -> Unit,
                ) { observed = entries }
            }
            ApplicationMenusContent(
                app, app.navigation.collectAsState().value, agent, null, opening, renderer,
                admitTab = { false },
                admitHistory = { expected ->
                    if (opening === expected) { opening = null; true } else false
                },
                focusEditedComposer = {},
                onOperationFailure = { throw it },
            )
        }
        try {
            scene.settle { agent.history.historyItems.value.size > 0 }
            opening = ApplicationHistoryMenuOpening(session, agent, agent.history.historyItems.value.generation,
                1, message, placement, ApplicationHistoryDisplayOption("Show raw") { toggles++ })
            scene.settle { observed.isNotEmpty() }
            val actions = observed.filterIsInstance<ApplicationMenuEntry.Action>()
            assertEquals(listOf("history-display-mode"), actions.map { it.key })
            actions.single().onClick()
            assertEquals(1, toggles)
            assertEquals(0, timestampReads)
            agent.turnState.value = TurnState.NotActive
            session.running.value = false
            scene.settle { observed.filterIsInstance<ApplicationMenuEntry.Action>().any { it.key == "revert-to-here" } }
            assertTrue(observed.filterIsInstance<ApplicationMenuEntry.Action>().any { it.key == "history-display-mode" })
        } finally { scene.close(); agent.closeFixture() }
    } }
    test("shared command consumption rechecks current VM before consuming a retained History opening") { runtimeScene { _, runtime, owner ->
        val source = pageAgent("admission", runtime, owner)
        val agent = object : AgentViewModel by source {
            override val historyAction = MutableStateFlow<AgentHistoryActionState>(AgentHistoryActionState.None)
        }
        val session = NavigationAgentTab(9, "Admission owner", agent)
        val app = object : NavigationApplication(listOf(session)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
        }
        app.selectTab(session)
        var opening by mutableStateOf<ApplicationHistoryMenuOpening?>(null)
        var revert: (() -> Unit)? = null
        var consumed = 0
        var placed = true
        val failures = mutableListOf<Throwable>()
        val scene = OffscreenScene.create {
            val navigation = app.navigation.collectAsState().value
            val graphical = rememberComposeApplicationMenuRenderer()
            val menu = object : ApplicationMenuRenderer by graphical {
                override fun isHistoryPlaced(placement: ApplicationHistoryMenuPlacement): Boolean =
                    placed && graphical.isHistoryPlaced(placement)
                @Composable override fun History(
                    placement: ApplicationHistoryMenuPlacement, entries: List<ApplicationMenuEntry>, onDismiss: () -> Unit,
                ) {
                    revert = entries.filterIsInstance<ApplicationMenuEntry.Action>().single { it.key == "revert-to-here" }.onClick
                    graphical.History(placement, entries, onDismiss)
                }
            }
            val historyState = remember { ComposeHistoryViewState() }
            val graphicalPage = rememberComposeAgentPageRenderer(historyState, onOpenHistoryContextMenu = { generation, index, item, placement ->
                opening = ApplicationHistoryMenuOpening(session, agent, generation, index, item, placement)
            })
            val page = object : AgentPageRenderer by graphicalPage {
                @Composable override fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit) {
                    graphicalPage.Frame(inputs) { slots ->
                        content(object : AgentPageRenderScope by slots {
                            @Composable override fun Composer(viewModel: ComposerViewModel, newLineKey: NewLineKey, autoFocus: Boolean) {
                                UiText("Composer slot")
                            }
                        })
                    }
                }
            }
            AgentPageContent(agent, NewLineKey.ShiftEnter, page, {}, {})
            ApplicationMenusContent(app, navigation, agent, null, opening, menu,
                admitTab = { error("No tab opening") },
                admitHistory = { expected ->
                    if (opening === expected) { consumed++; opening = null; true } else false
                }, focusEditedComposer = {}, onOperationFailure = failures::add,
            )
        }
        try {
            scene.settle { scene.hasDescription("History entry 1") }
            scene.contextDescription("History entry 1")
            scene.settle { revert != null && scene.hasText("Revert to here") }
            val retained = assertNotNull(revert)
            placed = false
            retained()
            assertEquals(0, consumed, "An unplaced anchor must be checked without awaiting dismissal/recomposition.")
            placed = true
            source.turnState.value = activeTestTurnState()
            retained()
            assertEquals(0, consumed, "Running changes must be checked without awaiting recomposition.")
            source.turnState.value = TurnState.NotActive
            app.navigation.value = app.navigation.value.copy(selection = ApplicationTabSelection.NewSession)
            retained()
            assertEquals(0, consumed, "A retained opening must not act on an unselected owner.")
            assertEquals("retained admission", agent.composer.state.value.text)
            assertTrue(failures.isEmpty())
        } finally { scene.close(); source.closeFixture() }
    } }

    test("retained tab command rejects an unplaced origin before host dismissal") { offscreenTest {
        val session = object : NavigationAgentTab(19, "Placed owner", SidebarTestAgent()) {
            override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
        }
        val app = NavigationApplication(listOf(session))
        app.selectTab(session)
        var opening by mutableStateOf<ApplicationTabMenuTarget?>(null)
        var retained: (() -> Unit)? = null
        var placed = true
        var consumed = 0
        var description = ""
        val failures = mutableListOf<Throwable>()
        val scene = OffscreenScene.create {
            val navigation = app.navigation.collectAsState().value
            val projection = collectApplicationTabBar(navigation)
            description = "Session tab: ${projection.state.tabs.single().identity.value}"
            ApplicationTabBarContent(app, navigation, projection, rememberComposeSessionTabBarRenderer(),
                failures::add, { opening = it })
            val graphical = rememberComposeApplicationMenuRenderer()
            val menu = object : ApplicationMenuRenderer by graphical {
                override fun isTabPlaced(placement: io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuPlacement): Boolean =
                    placed && graphical.isTabPlaced(placement)
                @Composable override fun Tab(
                    placement: io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuPlacement,
                    entries: List<ApplicationMenuEntry>, onDismiss: () -> Unit,
                ) {
                    retained = entries.filterIsInstance<ApplicationMenuEntry.Action>().single { it.key == "rename" }.onClick
                    graphical.Tab(placement, entries, onDismiss)
                }
            }
            ApplicationMenusContent(app, navigation, null, opening, null, menu,
                admitTab = { expected -> if (opening === expected) { consumed++; opening = null; true } else false },
                admitHistory = { error("No history menu") }, focusEditedComposer = {}, onOperationFailure = failures::add)
        }
        try {
            scene.settle { description.isNotEmpty() && scene.hasDescription(description) }
            scene.contextDescription(description)
            scene.settle { retained != null && scene.hasText("Rename") }
            placed = false
            assertNotNull(retained).invoke()
            assertEquals(0, consumed)
            assertTrue(failures.isEmpty())
            assertNotNull(opening)
            placed = true
            session.lifecycle.value = PersistedSessionLifecycleState.Failed("binding lost")
            assertNotNull(retained).invoke()
            assertEquals(0, consumed)
            scene.settle { opening == null && !scene.hasText("Rename") }
        } finally { scene.close() }
        assertEquals(0, session.closeCount)
    } }

    test("real tab origin retains keyboard focus across optional metadata and closes on source unmount") { offscreenTest {
        val fullName = "Full keyboard-accessible session name " + "完整名称 ".repeat(20)
        val created = CompletableDeferred<Instant>()
        var reads = 0
        val session = object : NavigationAgentTab(42, fullName, SidebarTestAgent()) {
            override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
            override suspend fun readCreatedAt(): Instant { reads++; return created.await() }
            override suspend fun readUpdatedAt(): Instant? = error("optional read failure")
        }
        val closedTargets = mutableListOf<AgentTabViewModel>()
        val app = object : NavigationApplication(listOf(session)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            override suspend fun closeTab(target: AgentTabViewModel): Boolean {
                closedTargets += target
                return true
            }
        }
        var opening by mutableStateOf<ApplicationTabMenuTarget?>(null)
        var lastAdmitted: ApplicationTabMenuTarget? = null
        var sourceMounted by mutableStateOf(true)
        var sourceOffset by mutableStateOf(0)
        var tabDescription = ""
        val failures = mutableListOf<Throwable>()
        val scene = OffscreenScene.create {
            val navigation = app.navigation.collectAsState().value
            val tabs = collectApplicationTabBar(navigation)
            tabDescription = "Session tab: ${tabs.state.tabs.single().identity.value}"
            Spacer(Modifier.height(sourceOffset.dp))
            if (sourceMounted) ApplicationTabBarContent(
                app, navigation, tabs, rememberComposeSessionTabBarRenderer(), failures::add, { opening = it },
            )
            ApplicationMenusContent(
                app, navigation, null, opening, null, rememberComposeApplicationMenuRenderer(),
                admitTab = { expected ->
                    if (opening === expected) { lastAdmitted = expected; opening = null; true } else false
                },
                admitHistory = { false },
                focusEditedComposer = {},
                onOperationFailure = failures::add,
            )
            DropdownMenuItem({ Text("Baseline menu action") }, {},
                modifier = Modifier.semantics { contentDescription = "Baseline menu action" })
        }
        try {
            scene.settle { scene.hasText(fullName) }
            scene.contextDescription(tabDescription)
            scene.settle { scene.hasText("Session #42") && scene.menuFocused("rename") }
            assertEquals(2, scene.nodes().count {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == fullName } == true
            }, "The existing keyboard menu exposes the complete untruncated name without hover.")
            val baselineHeight = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Baseline menu action") == true
            }.boundsInRoot.height
            val actions = scene.nodes().filter {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text -> text.startsWith("Application menu action: ") } == true
            }
            assertEquals(6, actions.size)
            assertTrue(scene.hasText("Status: Active"))
            assertTrue(actions.all { it.boundsInRoot.height < baselineHeight })
            val first = assertNotNull(opening)
            assertEquals(1, reads)
            scene.key(Key.DirectionDown)
            scene.settle { scene.menuFocused("close") }
            val beforeMove = scene.text("Rename").boundsInWindow.top
            sourceOffset = 40
            scene.settle { scene.text("Rename").boundsInWindow.top > beforeMove + 30 }
            assertTrue(scene.menuFocused("close"))
            created.complete(Instant.parse("2026-09-08T01:02:03Z"))
            scene.settle { scene.nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text.startsWith("Created at: ") } == true } }
            assertTrue(scene.menuFocused("close"))
            assertFalse(scene.nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text.startsWith("Updated at: ") } == true })
            scene.key(Key.Enter)
            scene.settle { closedTargets.size == 1 && opening == null }
            assertSame(first, lastAdmitted)
            assertSame(session, closedTargets.single())
            scene.clickDescription(tabDescription)
            scene.key(Key.F10, shift = true)
            scene.settle { opening != null && scene.menuFocused("rename") }
            assertNotSame(first, opening)
            assertEquals(2, reads)
            scene.escape()
            scene.settle {
                opening == null && scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(tabDescription) == true &&
                        it.config.getOrNull(SemanticsProperties.Focused) == true
                }
            }
            scene.key(Key.Menu)
            scene.settle { opening != null && scene.menuFocused("rename") }
            assertEquals(3, reads)
            sourceMounted = false
            scene.settle { opening == null && !scene.hasText("Rename") }
            assertTrue(failures.isEmpty())
            scene.frame()
        } finally { scene.close() }
        assertEquals(0, session.closeCount + app.closeCount)
    } }
    test("actual History origin delivers captured edit boundary and invalidates when its row unmounts") { runtimeScene { _, runtime, owner ->
        val actual = pageAgent("menu", runtime, owner)
        actual.settings.value = actual.settings.value.copy(runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test-client")))
        val reverted = mutableListOf<Pair<Int, Long>>()
        val agent = object : AgentViewModel by actual {
            override suspend fun revertHistory(untilExclusive: Int, expectedGeneration: Long) {
                reverted += untilExclusive to expectedGeneration
            }
        }
        val session = NavigationAgentTab(8, "History owner", agent)
        val app = object : NavigationApplication(listOf(session)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
        }
        app.navigation.value = builtInNavigation(listOf(session), ApplicationTabSelection.SelectedTab(0))
        var opening by mutableStateOf<ApplicationHistoryMenuOpening?>(null)
        var lastAdmitted: ApplicationHistoryMenuOpening? = null
        var sourceMounted by mutableStateOf(true)
        var customMenus by mutableStateOf(false)
        val scene = OffscreenScene.create {
            val historyState = remember(agent.history) { ComposeHistoryViewState() }
            val graphical = rememberComposeAgentPageRenderer(historyState, onOpenHistoryContextMenu =
                if (customMenus) { { generation, index, item, placement ->
                    opening = ApplicationHistoryMenuOpening(session, agent, generation, index, item, placement)
                } } else null,
            )
            val renderer = object : AgentPageRenderer by graphical {
                @Composable override fun Frame(inputs: AgentPageMeasureInputs, content: @Composable (AgentPageRenderScope) -> Unit) {
                    graphical.Frame(inputs) { slots ->
                        content(object : AgentPageRenderScope by slots {
                            @Composable override fun Composer(viewModel: ComposerViewModel, newLineKey: NewLineKey, autoFocus: Boolean) {
                                UiText("Composer slot")
                            }
                        })
                    }
                }
            }
            if (sourceMounted) AgentPageContent(agent, NewLineKey.ShiftEnter, renderer, {}, {})
            ApplicationMenusContent(
                app, app.navigation.collectAsState().value, agent, null, opening, rememberComposeApplicationMenuRenderer(),
                admitTab = { false },
                admitHistory = { expected ->
                    if (opening === expected) { lastAdmitted = expected; opening = null; true } else false
                },
                focusEditedComposer = {},
                onOperationFailure = { throw it },
            )
        }
        try {
            scene.settle { scene.hasText("History menu") && scene.hasDescription("History entry 1") }
            val baseText = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .map { it.text }.toSet()
            scene.contextText("History menu")
            scene.settle { scene.semanticsOwnerCount() == 2 }
            // Discover the default action in this host's locale before installing the application menu.
            val selectionAction = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .map { it.text }.filterNot { it in baseText }.distinct().single()
            assertTrue(selectionAction.isNotBlank())
            scene.click("Composer slot")
            scene.settle { scene.semanticsOwnerCount() == 1 }
            customMenus = true
            scene.settle { true }
            scene.contextText("History menu")
            scene.settle {
                scene.hasText("Revert to here") && scene.hasText("Revert and edit") && scene.hasText("Fork from here")
            }
            assertFalse(scene.hasText(selectionAction), "The History menu must own a secondary press on selectable text.")
            assertEquals(2, scene.semanticsOwnerCount(), "Only the scene and its History menu should be present.")
            val first = assertNotNull(opening)
            assertSame(agent, first.agent)
            assertSame(session, first.tab)
            assertEquals(1, first.storageIndex)
            assertEquals(agent.history.historyItems.value.generation, first.generation)
            scene.click("Revert and edit")
            scene.settle { reverted.size == 1 && opening == null && actual.composer.state.value.text == "History menu" }
            assertSame(first, lastAdmitted)
            assertEquals(listOf(1 to first.generation), reverted)
            scene.contextDescription("History entry 1")
            scene.settle { opening != null && scene.hasText("Fork from here") }
            actual.coreSync.value = AgentCoreSyncState.Reconnecting
            scene.settle {
                opening == null && !scene.hasText("Revert to here") && !scene.hasText("Revert and edit") &&
                    !scene.hasText("Fork from here")
            }
            actual.coreSync.value = AgentCoreSyncState.Ready
            scene.settle { scene.hasDescription("History entry 1") }
            scene.contextDescription("History entry 1")
            scene.settle { opening != null && scene.hasText("Fork from here") }
            sourceMounted = false
            scene.settle { opening == null && !scene.hasText("Fork from here") }
            customMenus = false
            sourceMounted = true
            scene.settle { scene.hasText("History menu") }
            scene.contextText("History menu")
            scene.settle { scene.hasText(selectionAction) }
            assertNull(opening, "A standalone renderer must retain its text-selection context menu.")
            assertFalse(scene.hasText("Fork from here"))
            scene.frame()
        } finally {
            try { scene.close(); assertEquals(0, actual.historyCloses + actual.closeCount + session.closeCount) }
            finally { actual.closeFixture() }
        }
    } }
    test("revert confirmation keeps exact request id and cancels stale or unmounted requests") { runtimeScene { _, runtime, owner ->
        val actual = pageAgent("confirmation", runtime, owner)
        actual.settings.value = actual.settings.value.copy(runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test-client")))
        val action = MutableStateFlow<AgentHistoryActionState>(AgentHistoryActionState.None)
        val dismissed = mutableListOf<Long>()
        val confirmed = mutableListOf<Long>()
        val agent = object : AgentViewModel by actual {
            override val historyAction = action
            override fun dismissHistoryRevert(requestId: Long) { dismissed += requestId }
            override fun confirmHistoryRevert(requestId: Long) { confirmed += requestId }
        }
        val app = object : NavigationApplication(emptyList()) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
        }
        var mounted by mutableStateOf(true)
        val scene = OffscreenScene.create {
            if (mounted) ApplicationMenusContent(
                app, app.navigation.value, agent, null, null, rememberComposeApplicationMenuRenderer(),
                { false }, { false }, {}, {},
            )
        }
        try {
            scene.settle { actual.history.historyItems.value.size > 0 }
            val generation = actual.history.historyItems.value.generation
            action.value = AgentHistoryActionState.ConfirmRevert(11, 2, generation)
            scene.settle { scene.overlayTextFocused("Cancel") }
            assertTrue(scene.hasText("Keep the selected entry and rewind conversation history and continuation state to that point."))
            assertTrue(scene.hasText("This cannot be undone. Filesystem and terminal side effects are not rolled back."))
            scene.key(Key.Tab)
            scene.settle { scene.overlayTextFocused("Revert") }
            scene.key(Key.Enter)
            scene.settle { confirmed == listOf(11L) }
            action.value = AgentHistoryActionState.ConfirmRevert(12, 2, generation)
            scene.settle { dismissed.contains(11) }
            scene.click("Cancel")
            scene.settle { dismissed.contains(12) }
            action.value = AgentHistoryActionState.ConfirmRevert(13, 2, generation + 1)
            scene.settle { dismissed.contains(13) && !scene.hasText("Revert history to here?") }
            action.value = AgentHistoryActionState.ConfirmRevert(14, 2, generation)
            scene.settle { scene.hasText("Revert history to here?") }
            mounted = false
            scene.settle { dismissed.contains(14) && !scene.hasText("Revert history to here?") }
            assertEquals(listOf(11L), confirmed)
            scene.frame()
        } finally {
            try { scene.close(); assertEquals(0, actual.closeCount + actual.historyCloses) }
            finally { actual.closeFixture() }
        }
    } }
}

private fun OffscreenScene.menuFocused(key: String): Boolean = nodes().any {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Application menu action: $key") == true &&
        it.config.getOrNull(SemanticsProperties.Focused) == true
}
