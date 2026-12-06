package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.*
import io.github.stream29.kodex.app.acp.*
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.ui.BrowserUiRenderer
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.*
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.cli.app.*
import io.github.stream29.kodex.cli.historyindex.HistoryIndexInteraction
import io.github.stream29.kodex.cli.historyindex.HistoryIndexMenuOpening
import io.github.stream29.kodex.cli.historyindex.HistoryIndexTarget
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SidebarContent
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.SettingsNavigationEntry
import io.github.stream29.kodex.cli.settings.SubmitKey
import io.github.stream29.kodex.cli.workingdirectory.WorkingDirectoryContent
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.test.*
import kotlin.time.Instant

val offscreenAcpTest by testSuite {
    test("ACP shows running feedback before tokens and renders the live tail below history") { offscreenTest {
        val acp = AcpTabProbe()
        val idle = checkNotNull(acp.state.value.session)
        val running = AcpSessionStateValue.Running("turn", AcpRunningPhase.Started)
        acp.state.value = acp.state.value.copy(
            session = idle.copy(state = running),
            timeline = listOf(AcpTimelineItem.User(0, "Check the project", 0)),
        )
        val scene = OffscreenScene.create {
            WithUiRenderer(AcpEditorProbe) {
                ComposeAcpSession(acp, rememberLazyListState(), NewLineKey.Enter) {}
            }
        }
        try {
            scene.settle { scene.hasText("Running…") && scene.hasText("Check the project") }
            assertTrue(scene.text("Running…").boundsInRoot.top > scene.text("Check the project").boundsInRoot.bottom)

            acp.state.value = acp.state.value.copy(
                session = idle.copy(state = running.copy(
                    phase = AcpRunningPhase.Cancelling,
                    activeToolCalls = listOf(AcpActiveToolCall("read", "Read project", "in_progress", inputSummary = "src/Main.kt")),
                )),
                liveThoughtText = "Inspecting sources",
                liveMessageText = "I found the entry point.",
            )
            val liveLabels = listOf(
                "• Think", "Inspecting sources", "→ Read project", "src/Main.kt",
                "Assistant", "I found the entry point.", "Cancelling…",
            )
            scene.settle { liveLabels.all(scene::hasText) }
            assertFalse(scene.hasText("Running…"))

            acp.state.value = acp.state.value.copy(session = idle, liveMessageText = "", liveThoughtText = "")
            scene.settle { liveLabels.none(scene::hasText) }
            assertTrue(scene.hasText("Check the project"))
        } finally { scene.close() }
    } }

    test("mixed tabs use the same strip and closing ACP does not stop its session") { offscreenTest {
        val agent = NavigationAgent()
        val builtIn = NavigationAgentTab(1, "Built-in", agent)
        val acp = AcpTabProbe()
        val acpEntry = ApplicationTab.AcpSession(acp)
        val app = object : NavigationApplication(listOf(builtIn)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            override suspend fun selectAcpTab(target: AcpSessionTabViewModel): Boolean {
                assertSame(acp, target)
                navigation.value = navigation.value.copy(selection = ApplicationTabSelection.SelectedTab(1))
                return true
            }
            override suspend fun closeAcpTab(target: AcpSessionTabViewModel): Boolean {
                assertSame(acp, target)
                navigation.value = builtInNavigation(listOf(builtIn), ApplicationTabSelection.SelectedTab(0))
                return true
            }
        }
        app.navigation.value = app.navigation.value.let { current ->
            current.copy(tabs = current.tabs + acpEntry, selection = ApplicationTabSelection.NewAcpSession)
        }
        lateinit var overlays: ApplicationOverlayState
        val scene = OffscreenScene.create {
            val navigation = app.navigation.collectAsState().value
            val scope = rememberCoroutineScope()
            overlays = rememberApplicationOverlays(null, SidebarContent.None, SidebarContent.None, app.popup.collectAsState().value)
            ComposeApplicationTabBar(
                app, navigation, collectApplicationTabBar(navigation),
                command = { work -> scope.launch { work() } },
                onOpenBuiltInMenu = { overlays.openMenu(ApplicationOverlayMenu.Tab(it)) },
                onOpenAcpMenu = { overlays.openMenu(ApplicationOverlayMenu.AcpTab(it)) },
                onOpenSettings = {},
            )
            ApplicationMenusContent(
                app, navigation, null, null, null, rememberComposeApplicationMenuRenderer(),
                admitTab = { false }, admitHistory = { false }, focusEditedComposer = {}, onOperationFailure = { throw it },
                acpTabOpening = (overlays.menu as? ApplicationOverlayMenu.AcpTab)?.opening,
                admitAcpTab = { expected ->
                    val current = overlays.menu as? ApplicationOverlayMenu.AcpTab
                    current?.opening === expected && overlays.dismissMenu(current)
                },
            )
        }
        try {
            scene.settle { scene.hasText("New ACP") && scene.hasText("ACP · Example") && scene.hasText("Built-in") }
            val builtInBounds = scene.text("Built-in").boundsInWindow
            assertEquals(builtInBounds.top, scene.text("ACP · Example").boundsInWindow.top)
            assertEquals(builtInBounds.top, scene.text("New ACP").boundsInWindow.top)
            scene.click("ACP · Example")
            scene.settle { app.navigation.value.selectedApplicationTab === acpEntry && !scene.hasText("New ACP") }
            scene.contextText("Built-in")
            scene.settle { overlays.menu is ApplicationOverlayMenu.Tab }
            val builtInMenu = assertIs<ApplicationOverlayMenu.Tab>(overlays.menu)
            val history = ApplicationOverlayMenu.History(ApplicationHistoryMenuOpening(
                builtIn, agent, 0, 0,
                object : MessageHistoryItemViewModel {
                    override val index = 0
                    override val state = MutableStateFlow<MessageHistoryItemState>(MessageHistoryItemState.Failed)
                    override suspend fun readTimestamp(): Instant? = null
                },
                object : ApplicationHistoryMenuPlacement {},
            ))
            val sidebar = ApplicationOverlayMenu.Index(SessionSidebarSide.Right, HistoryIndexMenuOpening(
                object : HistoryIndexInteraction {
                    override val target: HistoryIndexTarget get() = error("Only the ACP layer is rendered in this fixture.")
                    override val isPlaced = true
                },
            ))
            // Seed competing openings without mounting their pointer-capturing popup layers.
            for ((index, previous) in listOf(builtInMenu, history, sidebar).withIndex()) {
                overlays.openMenu(previous)
                scene.contextText("ACP · Example")
                scene.settle { scene.hasText("Close ACP tab") }
                assertIs<ApplicationOverlayMenu.AcpTab>(overlays.menu)
                assertFalse(overlays.dismissMenu(previous))
                if (index < 2) {
                    scene.escape()
                    scene.settle { overlays.menu == null && !scene.hasText("Close ACP tab") }
                }
            }
            scene.click("Close ACP tab")
            scene.settle { app.navigation.value.selectedTab === builtIn && !scene.hasText("ACP · Example") }
            assertEquals(0, acp.stops)
        } finally { scene.close() }
    } }

    test("the Web root arbitrates ACP tab menus, blocks resize, and renders Rename and Delete confirmations") { offscreenTest {
        val builtIn = object : NavigationSession(3, "Built-in", NavigationAgent()) {
            override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Loading)
        }.also { it.rootAgent.value = null }
        val acp = AcpTabProbe()
        val summary = checkNotNull(acp.state.value.session)
        val calls = mutableListOf<String>()
        val app = object : NavigationApplication(listOf(builtIn)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            fun reopen() {
                navigation.value = navigation.value.copy(tabs = navigation.value.tabs + ApplicationTab.AcpSession(acp))
            }
            override suspend fun closeAcpTab(target: AcpSessionTabViewModel): Boolean {
                assertSame(acp, target)
                navigation.value = builtInNavigation(listOf(builtIn), ApplicationTabSelection.SelectedTab(0))
                return true
            }
            override suspend fun closeAndArchiveAcpSession(target: AcpSessionTabViewModel): Boolean {
                assertSame(acp, target)
                calls += "archive"
                target.applySessionMetadata(summary.updatedAt, archived = true)
                return closeAcpTab(target)
            }
            override suspend fun unarchiveAcpSession(target: AcpSessionTabViewModel): Boolean {
                assertSame(acp, target)
                calls += "unarchive"
                target.applySessionMetadata(summary.updatedAt, archived = false)
                return true
            }
            override suspend fun openRenameAcpSessionPopup(target: AcpSessionTabViewModel): ApplicationPopupState.RenameSession {
                assertSame(acp, target)
                calls += "open rename"
                val rename = createSessionRenameViewModel(summary.title) { error("Unexpected submit") }
                val child = object : RenameSessionPopupViewModel, SessionRenameViewModel by rename {
                    override val target: PersistedSessionViewModel? = null
                }
                return ApplicationPopupState.RenameSession(child).also { popup.value = it }
            }
            override suspend fun openDeleteAcpSessionPopup(target: AcpSessionTabViewModel): ApplicationPopupState.DeleteAcpSession {
                assertSame(acp, target)
                calls += "open delete"
                val child = object : AcpSessionDeleteViewModel {
                    override val sessionId = target.sessionId
                    override val name = summary.title
                    override var isActive = true
                        private set
                    override suspend fun delete(): Boolean {
                        calls += "delete"
                        closeAcpTab(target)
                        close()
                        popup.value = ApplicationPopupState.Closed
                        return true
                    }
                    override fun close() { isActive = false }
                }
                return ApplicationPopupState.DeleteAcpSession(child).also { popup.value = it }
            }
            override fun dismissPopup(expected: ApplicationPopupState.Open): Boolean =
                popup.compareAndSet(expected, ApplicationPopupState.Closed)
        }
        app.selectTab(builtIn)
        app.reopen()
        val sidebars = TestSidebarPreferences(SidebarSettings(leftWidth = 30, activeLeft = ToolWindowId.Sessions))
        val newLineKey = MutableStateFlow(NewLineKey.Enter)
        val rasterEditors = object : UiRenderer by BrowserUiRenderer {
            @Composable
            override fun UiEditor(
                text: String, cursorOffset: Int, onChange: (String, Int) -> Long?, onSubmit: (String, Int) -> Unit,
                label: String, enabled: Boolean, readOnly: Boolean, autoFocus: Boolean, multiline: Boolean,
                maximumLines: Int, submitKey: SubmitKey, revision: Long?,
            ) {
                UiText(label)
            }
        }
        val scene = OffscreenScene.create(width = 1400, height = 650) {
            WithUiRenderer(rasterEditors) {
                ComposeApplicationScreen(app, newLineKey, sidebars, { throw it }, { false })
            }
        }
        fun description(label: String) = scene.nodes().single {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        suspend fun openAcpMenu() {
            scene.settle { scene.hasText("ACP · Example") }
            scene.contextText("ACP · Example")
            scene.settle("ACP tab menu") { scene.hasText("ACP Session #1") && scene.hasText("Close ACP tab") }
        }
        try {
            scene.settle { scene.hasDescription("Resize left sidebar") }
            val resize = description("Resize left sidebar")
            val resizeBeforeMenu = assertNotNull(resize.config.getOrNull(SemanticsActions.SetProgress)?.action)
            scene.contextText("Built-in")
            scene.settle { scene.hasText("Close Agent tab") }
            // The existing focusable popup consumes an outside press when it dismisses.
            scene.contextText("ACP · Example")
            scene.settle { !scene.hasText("Close Agent tab") }
            openAcpMenu()
            assertFalse(scene.hasText("Close Agent tab"))
            assertTrue(scene.hasText("Environment: daemon"))
            assertFalse(scene.hasText("Stop Session"))
            assertNotNull(description("Resize left sidebar").config.getOrNull(SemanticsProperties.Disabled))
            assertFalse(resizeBeforeMenu(41f))
            assertTrue(sidebars.resized.isEmpty())

            scene.click("Rename Session")
            scene.settle { scene.hasText("Rename session") && scene.hasText("Session name") && !scene.hasText("Close ACP tab") }
            val rename = assertIs<ApplicationPopupState.RenameSession>(app.popup.value)
            assertEquals("Example", rename.viewModel.draftName.value)
            scene.escape()
            scene.settle { app.popup.value == ApplicationPopupState.Closed && !rename.viewModel.isActive }

            openAcpMenu()
            scene.click("Archive Session and close tab")
            scene.settle { !scene.hasText("ACP · Example") }
            app.reopen()
            openAcpMenu()
            assertFalse(scene.hasText("Archive Session and close tab"))
            scene.click("Unarchive Session")
            scene.settle { acp.state.value.session?.archived == false && !scene.hasText("Unarchive Session") }

            acp.state.value = acp.state.value.copy(session = summary.copy(
                state = AcpSessionStateValue.Running("turn", AcpRunningPhase.Started),
            ))
            openAcpMenu()
            val delete = "Application menu action: delete"
            assertNotNull(description(delete).config.getOrNull(SemanticsProperties.Disabled))
            scene.settle { description("Application menu action: rename").config.getOrNull(SemanticsProperties.Focused) == true }
            scene.key(Key.MoveEnd)
            scene.settle { description("Application menu action: close-and-archive").config.getOrNull(SemanticsProperties.Focused) == true }
            scene.click("Delete Session")
            assertEquals(listOf("open rename", "archive", "unarchive"), calls)
            assertSame(ApplicationPopupState.Closed, app.popup.value)

            acp.state.value = acp.state.value.copy(session = summary)
            scene.settle { description(delete).config.getOrNull(SemanticsProperties.Disabled) == null }
            scene.click("Delete Session")
            scene.settle("Delete dialog has initial focus on Cancel") {
                scene.hasText("Delete Example?") && !scene.hasText("Close ACP tab") && scene.nodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Focused) == true && node.children.any { child ->
                        child.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Cancel" } == true
                    }
                }
            }
            assertTrue(scene.hasText("Permanently deletes Kodex's session record and history without deleting remote files."))
            scene.key(Key.Enter) // Cancel has initial focus.
            scene.settle { app.popup.value == ApplicationPopupState.Closed && !scene.hasText("Delete Example?") }
            assertEquals(listOf("open rename", "archive", "unarchive", "open delete"), calls)
            openAcpMenu()
            scene.click("Delete Session")
            scene.settle { scene.hasText("Delete Example?") }
            scene.click("Delete")
            scene.settle { !scene.hasText("ACP · Example") && !scene.hasText("Delete Example?") }
            assertEquals(listOf("open rename", "archive", "unarchive", "open delete", "open delete", "delete"), calls)
            assertSame(builtIn, app.navigation.value.selectedTab)
        } finally { scene.close() }
    } }

    test("ACP timeline reveals tool actions only when expanded, and option answers address the current question") { offscreenTest {
        val acp = AcpTabProbe()
        val question = AcpSessionStateValue.AwaitingAnswer(listOf(AcpQuestion("Continue?", listOf("Yes"))))
        val initial = acp.state.value
        acp.state.value = initial.copy(session = initial.session!!.copy(state = question))
        acp.setDraftText("Unsent prompt")
        val scene = OffscreenScene.create {
            AcpTimelineRow(AcpTimelineItem.User(0, "Prompt", 0))
            AcpTimelineRow(AcpTimelineItem.Assistant(1, "Response"))
            AcpTimelineRow(AcpTimelineItem.ToolGroup(2, listOf(AcpToolAction(2, "Read workspace", null))))
        }
        try {
            val toolLabel = "• Read workspace"
            scene.settle { scene.hasText("User") && scene.hasText("Assistant") && scene.hasText("Take 1 action") }
            assertFalse(scene.hasText(toolLabel))
            scene.click("Take 1 action")
            scene.settle { scene.hasText(toolLabel) }
            acp.answerOption(question, "Yes")
            assertEquals("Yes", acp.submissions.single().first)
            assertEquals(question, acp.submissions.single().second)
            assertEquals("Unsent prompt", acp.state.value.draft.text)
            acp.state.value = initial
            acp.answerOption(question, "Yes")
            assertEquals(1, acp.submissions.size)
        } finally { scene.close() }
    } }

    test("ACP history aligns elapsed labels and expands thought and tool details independently") { offscreenTest {
        val acp = AcpTabProbe()
        val detail = "{\n    \"output\": \"Workspace index\"\n}"
        val action = AcpToolAction(
            4, "Read files", "completed", toolName = "read_file", kind = "read",
            inputSummary = "src/Main.kt", detailJson = detail, elapsedLabel = "+1.2s",
        )
        acp.state.value = acp.state.value.copy(timeline = listOf(
            AcpTimelineItem.User(0, "Inspect the project", 0, elapsedLabel = "+4h 13m 55s"),
            AcpTimelineItem.ToolGroup(1, listOf(AcpToolAction(1, "Old action", "failed"))),
            AcpTimelineItem.Thought(2, "Check the source", elapsedLabel = "+6.4s"),
            AcpTimelineItem.ToolGroup(4, listOf(action)),
            AcpTimelineItem.Plan(5, listOf(
                AcpPlanEntry("Read the source", "completed"),
                AcpPlanEntry("Review tests", "in_progress"),
                AcpPlanEntry("Run checks", "pending"),
            ), elapsedLabel = "+420ms"),
            AcpTimelineItem.Assistant(6, "Done", elapsedLabel = "+10.1s"),
            AcpTimelineItem.TurnDivider(7, "Worked for 1m 32s", "end_turn"),
        ))
        val scene = OffscreenScene.create {
            WithUiRenderer(AcpEditorProbe) {
                ComposeAcpSession(acp, rememberLazyListState(), NewLineKey.Enter) {}
            }
        }
        try {
            val toolLabel = "✓ Read files · read · src/Main.kt"
            scene.settle { scene.hasText("Worked for 1m 32s") && scene.hasText(toolLabel) }
            val rightEdge = scene.text("+4h 13m 55s").boundsInRoot.right
            for ((title, elapsed) in listOf("User" to "+4h 13m 55s", "• Think" to "+6.4s",
                "Plan" to "+420ms", "Assistant" to "+10.1s", toolLabel to "+1.2s")) {
                val titleBounds = scene.text(title).boundsInRoot
                val elapsedBounds = scene.text(elapsed).boundsInRoot
                assertTrue(elapsedBounds.left > titleBounds.left, "$title timestamp is not on the right")
                assertTrue(elapsedBounds.top < titleBounds.bottom && elapsedBounds.bottom > titleBounds.top)
                assertEquals(rightEdge, elapsedBounds.right, 1f)
            }
            for (entry in listOf("[✓] Read the source", "[→] Review tests", "[ ] Run checks")) {
                assertTrue(scene.hasText(entry))
            }
            assertFalse(scene.hasText("Old action"))
            assertFalse(scene.hasText("Check the source"))
            assertFalse(scene.hasText(detail))
            scene.click("• Think")
            scene.settle { scene.hasText("Check the source") }
            scene.click(toolLabel)
            scene.settle { scene.hasText(detail) && scene.hasText("src/Main.kt") }
            scene.click(toolLabel)
            scene.settle { !scene.hasText(detail) }
            assertTrue(scene.hasText("Check the source"))
        } finally { scene.close() }
    } }

    test("New ACP uses the multiline editor and working directory, settings, and send controls") { offscreenTest {
        val business = AcpWebBusiness()
        val model = createNewAcpSessionViewModel(CoroutineScope(currentCoroutineContext()), business, { "/project" }, {})
        var browsed = false
        var settingsOpened = 0
        val scene = OffscreenScene.create(width = 1000, height = 650) {
            WithUiRenderer(AcpEditorProbe) {
                ComposeNewAcpSession(model, NewLineKey.Enter, { browsed = true }, { settingsOpened++ })
            }
        }
        try {
            scene.settle { scene.hasDescription("Working directory: desktop:/project") }
            assertFalse(scene.hasDescription("Environment: desktop"))
            assertTrue(scene.hasText("Describe a task to work on together."))
            scene.clickDescription("Working directory: desktop:/project")
            scene.click("Settings")
            assertTrue(browsed)
            assertEquals(1, settingsOpened)
            scene.click("Send")
            assertNull(business.spawn)
            model.setInitialPrompt("Two lines\nof prompt")
            scene.settle { model.state.value.canSend }
            scene.click("Send")
            scene.settle { business.spawn != null }
            assertEquals(listOf(AcpPromptPart.Text("Two lines\nof prompt")), business.spawn?.parts)
            assertEquals("desktop", business.spawn?.environment)
            assertNull(business.spawn?.clientId)
        } finally { scene.close(); model.close() }
    } }

    test("New ACP pairs model and thought level and selects client and directory through one picker") { offscreenTest {
        val probe = CompletableDeferred<List<AcpConfigOption>>()
        val business = AcpWebBusiness().apply {
            probedOptions = { probe.await() }
            clients["agy"] = acpClient("agy", "Agy", defaults = mapOf("model" to "fast"))
            clients["other"] = acpClient("other", "Other client", options = listOf(acpOptions.last()))
                .copy(environmentId = "laptop-id", environmentName = "laptop")
            clients["offline"] = acpClient("offline", "Spare").copy(online = false)
        }
        val scope = CoroutineScope(currentCoroutineContext())
        val model = createNewAcpSessionViewModel(scope, business, { "/project" }, {})
        val popup = MutableStateFlow<WorkspaceDirectoryViewModel?>(null)
        fun dismissPicker() { popup.value = null }
        val scene = OffscreenScene.create(width = 1000, height = 650) {
            WithUiRenderer(AcpEditorProbe) {
                ComposeNewAcpSession(model, NewLineKey.Enter, {
                    val state = model.state.value
                    popup.value = createWorkspaceDirectoryViewModel(
                        state.selectedClient!!.id, state.cwd,
                        MutableStateFlow(state.clients.map { client ->
                            acpEnvironment(client.id, if (client.online) EnvironmentStatus.Online else EnvironmentStatus.Offline)
                                .copy(displayName = "ACP Client: ${client.name}" + if (client.online) " · Online" else "")
                        }),
                        canChangeEnvironment = true,
                        createPicker = { path, id ->
                            val host = business.clients.getValue(id).environmentId
                            acpWebPicker(scope, path, host)
                        },
                    ) { id, dir ->
                        model.selectClient(business.clients.getValue(id))
                        model.setWorkingDirectory(dir)
                    }
                }, {})
                popup.collectAsState().value?.let {
                    WorkingDirectoryContent(it, rememberComposeDirectoryPickerRenderer(), ::dismissPicker, ::dismissPicker)
                }
            }
        }
        try {
            scene.settle { scene.hasDescription("Working directory: Agy:/project") && scene.hasText("Loading options…") }
            assertFalse(scene.hasDescription("ACP client: Agy"))
            probe.complete(acpOptions)
            scene.settle { scene.hasDescription("Style: Brief") && scene.hasDescription("Model: Fast Low") }
            assertFalse(scene.hasDescription("Thinking Level: Low"))
            assertTrue(scene.text("Settings").boundsInWindow.right < scene.text("Send").boundsInWindow.left)
            scene.clickDescription("Model: Fast Low")
            scene.settle { scene.hasDescription("Model: Pro") }
            scene.clickDescription("Model: Pro")
            scene.settle { scene.hasDescription("Model: High") }
            assertTrue(model.state.value.configOverrides.isEmpty())
            scene.clickDescription("Model: High")
            scene.settle { scene.hasDescription("Model: Pro High") }
            scene.selectAcpMenu("Mode", "Plan", "Act")
            scene.selectAcpMenu("Style", "Brief", "Full")
            assertEquals(mapOf("model" to "pro", "thought_level" to "high", "mode" to "act", "style" to "full"),
                model.state.value.configOverrides)

            suspend fun chooseOtherClient() {
                scene.clickDescription("Working directory: Agy:/project")
                val selector = "Target environment: ACP Client: Agy · Online"
                scene.settle { scene.hasDescription(selector) }
                scene.clickDescription(selector)
                scene.settle { scene.hasText("ACP Client: Other client · Online") && scene.hasText("ACP Client: Spare (offline)") }
                scene.click("ACP Client: Other client · Online")
                scene.settle { scene.hasText("review/") }
                assertEquals("agy", model.state.value.selectedClient?.id)
                assertEquals("/project", model.state.value.cwd)
            }
            chooseOtherClient()
            scene.click("Cancel")
            scene.settle { popup.value == null && !scene.hasText("Select directory") }
            chooseOtherClient()
            scene.click("review/")
            scene.settle { scene.hasText("ACP Client: Other client · Online:/laptop-id/home/review") }
            scene.click("Select")
            scene.settle {
                popup.value == null && scene.hasDescription("Working directory: Other client:/laptop-id/home/review") &&
                    scene.hasDescription("Style: Brief") && !scene.hasDescription("Model: Pro High")
            }
            assertTrue(model.state.value.configOverrides.isEmpty())
            scene.selectAcpMenu("Style", "Brief", "Full")
            model.setInitialPrompt("Start with this config")
            scene.settle { model.state.value.canSend }
            scene.click("Send")
            scene.settle { business.spawn != null }
            assertEquals("other", business.spawn?.clientId)
            assertEquals("/laptop-id/home/review", business.spawn?.cwd)
            assertNull(business.spawn?.environment)
            assertEquals(mapOf("style" to "full"), business.spawn?.overrides)
        } finally { scene.close(); popup.value?.close(); model.close() }
    } }

    test("ACP settings adds, probes, edits and deletes a client profile") { offscreenTest {
        val business = AcpWebBusiness()
        val model = createAcpConfigViewModel(CoroutineScope(currentCoroutineContext()), business)
        model.observeEnvironments(MutableStateFlow(listOf(
            acpEnvironment("offline", EnvironmentStatus.Offline),
            acpEnvironment("online", EnvironmentStatus.Online),
        )))
        val empty = "No ACP clients configured. Click Add to register an ACP client (e.g. agy) on an execution environment."
        val page = MutableStateFlow(SettingsPage.General)
        val scene = OffscreenScene.create(width = 1000, height = 800) {
            val renderer = withAcpSettings(rememberComposeSettingsRootRenderer(), model)
            renderer.Frame(
                page.collectAsState().value,
                listOf(SettingsNavigationEntry(SettingsPage.General, "General"), SettingsNavigationEntry(SettingsPage.Acp, "ACP")),
                { page.value = it }, {}, {},
            ) { UiText("Built-in settings") }
        }
        try {
            scene.settle { scene.hasText("Built-in settings") }
            scene.clickDescription("Settings page Acp")
            scene.settle { scene.hasText("ACP clients") && scene.hasText(empty) }
            assertFalse(scene.hasText("Built-in settings"))
            scene.click("Add")
            scene.awaitAcp { scene.hasText("Add ACP client") && scene.hasDescription("Environment: online") }
            scene.click("Save")
            scene.awaitAcp { scene.hasText("Client name cannot be blank.") }
            scene.editAcpField("Name", "Example ACP")
            scene.editAcpField("Command", "example-agent")
            scene.editAcpField("Arguments", "serve --stdio")
            scene.editAcpField("model", "fast")
            scene.clickDescription("Environment: online")
            scene.awaitAcp { scene.hasDescription("Environment: offline · Offline") }
            scene.clickDescription("Environment: offline · Offline")
            scene.awaitAcp { (model.state.value.dialog as? AcpClientDialog.Editing)?.environmentId == "offline" }
            scene.click("Save")
            scene.settle { scene.hasText("offline · example-agent") && scene.hasText("Offline") }
            val saved = business.clients.values.single()
            assertEquals(listOf("serve", "--stdio"), saved.args)
            assertEquals(mapOf("model" to "fast"), saved.defaults)
            scene.click("Example ACP")
            scene.settle { scene.hasText("ACP client details") }
            assertTrue(scene.hasText("Name: Example ACP"))
            assertTrue(scene.hasText("Environment: offline"))
            assertTrue(scene.hasText("Status: Offline"))
            assertTrue(scene.hasText("Command: example-agent"))
            assertTrue(scene.hasText("Arguments: serve --stdio"))
            assertTrue(scene.hasText("Defaults: model: fast"))
            assertTrue(scene.hasText("Cached options: 0"))

            scene.click("Edit")
            scene.awaitAcp { scene.hasText("Edit ACP client") }
            scene.clickDescription("Environment: offline · Offline")
            scene.awaitAcp { scene.hasDescription("Environment: online") }
            scene.clickDescription("Environment: online")
            scene.awaitAcp { (model.state.value.dialog as? AcpClientDialog.Editing)?.environmentId == "online" }
            scene.click("Save")
            scene.settle { scene.hasText("online · example-agent") && scene.hasText("Online") }

            scene.click("Example ACP")
            scene.settle { scene.hasText("Probe options") }
            scene.click("Probe options")
            scene.settle { scene.hasText("Cached options: ${acpOptions.size}") }
            scene.click("Edit")
            scene.awaitAcp { scene.hasDescription("Model: Fast") }
            scene.clickDescription("Model: Fast")
            scene.awaitAcp { scene.hasDescription("Model: Pro") }
            scene.clickDescription("Model: Pro")
            scene.awaitAcp { (model.state.value.dialog as? AcpClientDialog.Editing)?.defaults?.get("model") == "pro" }
            scene.click("Save")
            scene.settle { model.state.value.dialog == AcpClientDialog.Hidden }
            assertEquals(mapOf("model" to "pro"), business.clients.getValue(saved.id).defaults)

            scene.click("Example ACP")
            scene.settle { scene.hasText("Delete") }
            scene.click("Delete")
            scene.settle { scene.hasText("Delete 'Example ACP'?") }
            scene.click("Cancel")
            scene.settle { model.state.value.dialog == AcpClientDialog.Hidden }
            assertTrue(saved.id in business.clients, "Cancelled delete must leave the profile intact")
            scene.click("Example ACP")
            scene.settle { scene.hasText("Delete") }
            scene.click("Delete")
            scene.settle { scene.hasText("Delete 'Example ACP'?") }
            scene.click("Delete")
            scene.settle { scene.hasText(empty) && !scene.hasText("Delete ACP client") }
            assertTrue(business.clients.isEmpty())
        } finally { scene.close(); model.close() }
    } }

    test("ACP catalog renders three-level acp-path-session tree with client headers, disambiguation, and client-scoped +") {
        offscreenTest {
            val agySessionPush = AcpSessionSummary(
                sessionId = AcpSessionId(11),
                provider = AcpProvider.Agy,
                environmentName = "macbook-pro",
                cwd = "/Users/stream/push/BuildKodex",
                title = "Agy push task",
                online = true,
                state = AcpSessionStateValue.Running("turn-1", AcpRunningPhase.Streaming),
                createdAt = Instant.fromEpochSeconds(10),
                updatedAt = Instant.fromEpochSeconds(20),
                clientConfigId = "cfg-agy",
            )
            val agySessionWork = AcpSessionSummary(
                sessionId = AcpSessionId(12),
                provider = AcpProvider.Agy,
                environmentName = "macbook-pro",
                cwd = "/Users/stream/work/BuildKodex",
                title = "Agy work task",
                online = true,
                state = AcpSessionStateValue.Idle,
                createdAt = Instant.fromEpochSeconds(10),
                updatedAt = Instant.fromEpochSeconds(15),
                clientConfigId = "cfg-agy",
            )
            val offlineSession = AcpSessionSummary(
                sessionId = AcpSessionId(13),
                provider = AcpProvider.Agy,
                environmentName = "ubuntu",
                cwd = "/home/stream/BuildKodex",
                title = "Offline task",
                online = false,
                state = AcpSessionStateValue.Detached(AcpDetachReason.Disconnected),
                createdAt = Instant.fromEpochSeconds(5),
                updatedAt = Instant.fromEpochSeconds(5),
                clientConfigId = "cfg-ubuntu",
            )
            val newClientRequests = mutableListOf<Pair<String, String?>>()
            val archiveToggles = mutableListOf<String>()
            val catalog = object : AcpCatalogViewModel {
                override val state = MutableStateFlow(
                    AcpCatalogState(
                        groups = listOf(
                            AcpEnvironmentGroup(
                                environmentName = "macbook-pro",
                                online = true,
                                directories = listOf(
                                    AcpDirectoryGroup(agySessionPush.cwd, listOf(agySessionPush), title = "BuildKodex", disambiguation = "push"),
                                    AcpDirectoryGroup(agySessionWork.cwd, listOf(agySessionWork), title = "BuildKodex", disambiguation = "work"),
                                ),
                                groupId = "client:cfg-agy",
                                displayName = "agy-macbook",
                                clientConfigId = "cfg-agy",
                            ),
                            AcpEnvironmentGroup(
                                environmentName = "ubuntu",
                                online = false,
                                directories = listOf(
                                    AcpDirectoryGroup(offlineSession.cwd, listOf(offlineSession), title = "BuildKodex"),
                                ),
                                groupId = "client:cfg-ubuntu",
                                displayName = "agy-ubuntu",
                                clientConfigId = "cfg-ubuntu",
                            ),
                        ),
                        loading = false,
                    ),
                )
                override fun refresh() = Unit
                override fun toggleGroupArchived(groupId: String) {
                    archiveToggles += groupId
                    state.value = state.value.copy(groups = state.value.groups.map {
                        if (it.groupId == groupId) it.copy(showArchived = !it.showArchived) else it
                    })
                }
                override fun openSession(sessionId: AcpSessionId) = Unit
                override fun requestNewSession() = Unit
                override fun requestNewSessionInDirectory(environmentName: String, cwd: String) = Unit
                override fun requestNewSessionForClient(clientConfigId: String, cwd: String?) {
                    newClientRequests += clientConfigId to cwd
                }
                override fun stopSession(sessionId: AcpSessionId) = Unit
                override fun renameSession(sessionId: AcpSessionId, title: String) = Unit
                override fun setArchived(sessionId: AcpSessionId, archived: Boolean) = Unit
                override fun deleteSession(sessionId: AcpSessionId) = Unit
                override fun close() = Unit
            }
            val scene = OffscreenScene.create(width = 280, height = 520) {
                ComposeAcpCatalog(catalog, selected = agySessionPush.sessionId, endInset = androidx.compose.ui.unit.Dp(0f))
            }
            try {
                scene.settle(waitForIdle = false) {
                    scene.hasText("agy-macbook") &&
                        scene.hasText("@macbook-pro") &&
                        scene.hasText("push") &&
                        scene.hasText("work") &&
                        scene.hasText("Agy push task") &&
                        scene.hasText("agy-ubuntu") &&
                        scene.hasText("(offline)")
                }
                val options = "Options for ACP client agy-ubuntu"
                scene.clickDescription(options)
                scene.settle { scene.overlayTextFocused("Show archived") }
                scene.click("Show archived")
                scene.settle { !scene.hasText("Show archived") }
                assertEquals(listOf("client:cfg-ubuntu"), archiveToggles)
                assertFalse(catalog.state.value.groups.first().showArchived)
                assertTrue(catalog.state.value.groups.last().showArchived)
                scene.clickDescription("New ACP session with agy-macbook")
                // Move pointer off the level-1 "+" button so its hover tooltip dismisses before clicking the row below.
                scene.scene.sendPointerEvent(PointerEventType.Move, Offset(1f, 1f))
                scene.settle(waitForIdle = false) { scene.semanticsOwnerCount() == 1 }
                scene.clickDescription("New ACP session in agy-macbook:${agySessionPush.cwd}")
                assertEquals(
                    listOf("cfg-agy" to null, "cfg-agy" to agySessionPush.cwd),
                    newClientRequests,
                )
                // Collapsing Level 1 client header hides its directories and sessions.
                scene.clickDescription("agy-macbook")
                scene.settle(waitForIdle = false) { !scene.hasText("Agy push task") && scene.hasText("Offline task") }
            } finally { scene.close() }
        }
    }
}

private object AcpEditorProbe : UiRenderer by BrowserUiRenderer {
    @Composable
    override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
        onSubmit: (String, Int) -> Unit, label: String, enabled: Boolean, readOnly: Boolean,
        autoFocus: Boolean, multiline: Boolean, maximumLines: Int, submitKey: SubmitKey, revision: Long?,
    ) {
        assertTrue(multiline)
        assertEquals(SubmitKey.CtrlEnter, submitKey)
        assertEquals("", label)
        assertEquals(6, maximumLines)
    }
}

private suspend fun OffscreenScene.selectAcpMenu(field: String, from: String, to: String) {
    clickDescription("$field: $from")
    settle { hasDescription("$field: $to") }
    clickDescription("$field: $to")
    settle { !hasDescription("$field: $from") && hasDescription("$field: $to") }
}

private suspend fun OffscreenScene.awaitAcp(until: () -> Boolean) = settle(waitForIdle = false, until = until)

private fun OffscreenScene.editAcpField(label: String, text: String) {
    val root = nodes().first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
    fun action(node: SemanticsNode): ((AnnotatedString) -> Boolean)? =
        node.config.getOrNull(SemanticsActions.SetText)?.action ?: node.children.firstNotNullOfOrNull(::action)
    assertTrue(assertNotNull(action(root))(AnnotatedString(text)))
}

private val acpOptions = listOf(
    AcpConfigOption("model", "Model", currentValue = "pro", options = listOf(AcpConfigChoice("fast", "Fast"), AcpConfigChoice("pro", "Pro"))),
    AcpConfigOption("thought_level", "Thinking Level", currentValue = "low", options = listOf(AcpConfigChoice("low", "Low"), AcpConfigChoice("high", "High"))),
    AcpConfigOption("mode", "Mode", currentValue = "plan", options = listOf(AcpConfigChoice("plan", "Plan"), AcpConfigChoice("act", "Act"))),
    AcpConfigOption("style", "Style", currentValue = "brief", options = listOf(AcpConfigChoice("brief", "Brief"), AcpConfigChoice("full", "Full"))),
)

private fun acpEnvironment(id: String, status: EnvironmentStatus) =
    EnvironmentDescriptor(EnvironmentId(id), id, OsPlatform.Linux, id, EnvironmentCapabilities(), status)

private fun acpWebPicker(scope: CoroutineScope, path: String, host: String) =
    createDirectoryPickerViewModel(path, object : DirectoryPickerDependencies {
        override val browser = object : DirectoryPickerBrowser {
            override suspend fun load(directory: String): DirectoryPickerLoadResult {
                val resolved = if (directory == "~") "/$host/home" else directory
                val children = if (resolved == "/laptop-id/home") mapOf("$resolved/review" to "review") else emptyMap()
                return DirectoryPickerLoadResult.Success(DirectoryPickerListing(resolved, children.keys.toList(), null, children))
            }
            override suspend fun validate(directory: String) = DirectoryPickerValidationResult.Success(directory)
        }
    }, scope, environmentId = host)

private fun acpClient(
    id: String, name: String, defaults: Map<String, String> = emptyMap(), options: List<AcpConfigOption> = emptyList(),
) = AcpClientConfig(
    id, name, "desktop-id", "desktop", "example-agent",
    defaults = defaults, cachedConfigOptions = options, online = true, updatedAt = Instant.fromEpochSeconds(0),
)

private class AcpWebBusiness : AcpBusiness {
    data class Spawn(val environment: String?, val clientId: String?, val cwd: String, val overrides: Map<String, String>, val parts: List<AcpPromptPart>?)

    val clients = linkedMapOf<String, AcpClientConfig>()
    var probedOptions: suspend () -> List<AcpConfigOption> = { acpOptions }
    var spawn: Spawn? = null

    override suspend fun listEnvironments() = listOf("desktop", "laptop").map { AcpEnvironmentSummary(it, AcpProvider.Agy, online = true) }
    override suspend fun listConfigs(): List<AcpSourceConfig> = emptyList()
    override suspend fun listClientConfigs() = clients.values.toList()
    override suspend fun upsertClientConfig(
        id: String?, name: String, environmentId: String, command: String, args: List<String>, defaults: Map<String, String>,
    ): AcpClientConfig {
        val client = (id?.let(clients::getValue) ?: acpClient("new", name)).copy(
            name = name, environmentId = environmentId, environmentName = environmentId, command = command,
            args = args, defaults = defaults, online = environmentId == "online",
        )
        clients[client.id] = client
        return client
    }
    override suspend fun probeClientConfigOptions(id: String, cwd: String?): AcpClientConfig {
        val client = clients.getValue(id).copy(cachedConfigOptions = probedOptions())
        clients[id] = client
        return client
    }
    override suspend fun deleteClientConfig(id: String) = clients.remove(id) != null
    override suspend fun spawnSession(
        environmentName: String?, provider: AcpProvider, cwd: String, configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?, clientConfigId: String?,
    ): AcpSessionSummary {
        spawn = Spawn(environmentName, clientConfigId, cwd, configOverrides, initialParts)
        return AcpTabProbe().state.value.session!!
    }

    private fun unexpected(): Nothing = error("Unexpected ACP request")
    override suspend fun spawnSession(environmentName: String?, provider: AcpProvider, cwd: String, configOverrides: Map<String, String>, initialParts: List<AcpPromptPart>?) = unexpected()
    override suspend fun upsertConfig(provider: AcpProvider, defaults: Map<String, String>) = unexpected()
    override suspend fun listSessions(environmentName: String?, includeArchived: Boolean) = unexpected()
    override suspend fun getSession(sessionId: AcpSessionId) = unexpected()
    override suspend fun readEvents(sessionId: AcpSessionId, afterSeq: Int?, beforeSeq: Int?, limit: Int, view: AcpReadView) = unexpected()
    override fun streamSession(sessionId: AcpSessionId, afterSeq: Int?) = unexpected()
    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>) = unexpected()
    override suspend fun stopSession(sessionId: AcpSessionId) { unexpected() }
    override suspend fun setSessionConfig(sessionId: AcpSessionId, configId: String, value: String) = unexpected()
    override suspend fun renameSession(sessionId: AcpSessionId, title: String) = unexpected()
    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean) = unexpected()
    override suspend fun deleteSession(sessionId: AcpSessionId) = unexpected()
    override suspend fun queryAcpSql(sql: String) = unexpected()
    override suspend fun getAcpSqlSchema() = unexpected()
}

internal class AcpTabProbe : AcpSessionTabViewModel {
    override val sessionId = AcpSessionId(1)
    override val state = MutableStateFlow(AcpSessionTabState(session = AcpSessionSummary(
        sessionId, AcpProvider.Agy, "daemon", "/project", "Example", online = true,
        state = AcpSessionStateValue.Idle, createdAt = Instant.fromEpochSeconds(0), updatedAt = Instant.fromEpochSeconds(0),
    )))
    val submissions = mutableListOf<Pair<String, AcpSessionStateValue.AwaitingAnswer?>>()
    var stops = 0
    override fun setDraftText(text: String) { edit(state.value.draft.copy(text = text)) }
    override fun setDraftImages(images: List<AcpPromptPart.Image>) { edit(state.value.draft.copy(images = images)) }
    private fun edit(draft: AcpComposerDraft) {
        if (draft != state.value.draft) state.value = state.value.copy(draft = draft.copy(revision = draft.revision + 1))
    }
    override fun submitPrompt(expectedRevision: Long, expectedQuestion: AcpSessionStateValue.AwaitingAnswer?) {
        assertEquals(state.value.draft.revision, expectedRevision)
        submissions += state.value.draft.text to expectedQuestion
    }
    override fun stopSession() { stops++ }
    override fun setSessionConfig(configId: String, value: String) = Unit
    override fun renameSession(title: String) = Unit
    override fun setArchived(archived: Boolean) = Unit
    override fun applySessionMetadata(updatedAt: Instant, title: String?, archived: Boolean?) {
        val session = checkNotNull(state.value.session)
        state.value = state.value.copy(session = session.copy(
            title = title ?: session.title, archived = archived ?: session.archived, updatedAt = updatedAt,
        ))
    }
    override fun close() = Unit
}
