package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val offscreenAcpTest by testSuite {
    test("ACP usage shares the context label and hover help without implying a speed sample") { offscreenTest {
        val acp = AcpTabProbe()
        val idle = checkNotNull(acp.state.value.session)
        val scene = OffscreenScene.create(width = 760, height = 420) {
            WithUiRenderer(AcpEditorProbe) { ComposeAcpSession(acp, remember { ComposeAcpSessionState() }, NewLineKey.Enter) {} }
        }
        try {
            fun usage(used: AcpContextUsage?) { acp.state.value = acp.state.value.copy(session = idle.copy(usage = used)) }
            usage(AcpContextUsage(12, 100))
            val known = "12t/100t(12%)"
            val knownTip = "Current context: 12 of 100 tokens (12% of the effective context window)."
            scene.settle { scene.hasText(known) }
            scene.scene.sendPointerEvent(PointerEventType.Move, scene.text(known).boundsInWindow.center)
            scene.settle("ACP known capacity hover") { scene.hasText(knownTip) }
            scene.scene.sendPointerEvent(PointerEventType.Move, Offset(0f, 0f))
            scene.settle { !scene.hasText(knownTip) }

            usage(AcpContextUsage(12, 0))
            scene.settle { scene.hasText("12t") }
            scene.scene.sendPointerEvent(PointerEventType.Move, scene.text("12t").boundsInWindow.center)
            scene.settle("ACP unknown capacity hover") {
                scene.hasText("Current context: 12 tokens (context window size unknown).")
            }
            usage(null)
            scene.settle { !scene.hasText("12t") }
            assertFalse(scene.hasText("— tokens"))
        } finally { scene.close() }
    } }
    test("ACP shows running feedback before tokens and renders the live tail below history") { offscreenTest {
        val acp = AcpTabProbe()
        val idle = checkNotNull(acp.state.value.session)
        val running = AcpSessionStateValue.Running("turn", AcpRunningPhase.Started)
        acp.state.value = acp.state.value.copy(
            session = idle.copy(state = running),
        )
        acp.history.window.value = AcpWebWindow(listOf(AcpHistoryItem.User(0, Instant.fromEpochSeconds(0), "Check the project", 0)))
        val scene = OffscreenScene.create {
            WithUiRenderer(AcpEditorProbe) {
                ComposeAcpSession(acp, remember { ComposeAcpSessionState() }, NewLineKey.Enter) {}
            }
        }
        try {
            scene.awaitAcp { scene.hasText("Running…") && scene.hasText("Check the project") }
            assertTrue(scene.text("Running…").boundsInRoot.top > scene.text("Check the project").boundsInRoot.bottom)

            acp.state.value = acp.state.value.copy(
                session = idle.copy(state = running.copy(phase = AcpRunningPhase.Cancelling)),
            )
            acp.history.activeToolCalls.value = listOf(AcpActiveToolCall("read", "Read project", "in_progress", inputSummary = "src/Main.kt"))
            acp.history.liveThoughtText.value = "Inspecting sources"
            acp.history.liveMessageText.value = "I found the entry point."
            acp.history.activeTurnDuration.value = 12.seconds
            val liveLabels = listOf(
                "Think", "Inspecting sources", "→ Read project", "src/Main.kt",
                "Assistant", "I found the entry point.", "Cancelling…", "Worked for 12s",
            )
            scene.awaitAcp { liveLabels.all(scene::hasText) }
            assertFalse(scene.hasText("Running…"))

            acp.state.value = acp.state.value.copy(session = idle)
            acp.history.activeTurnDuration.value = null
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

    test("offline ACP questionnaire focuses Other, submits once, and preserves the independent prompt draft") { offscreenTest {
        val acp = AcpTabProbe()
        val options = listOf("Source", "Tests").map { AcpAskUserQuestionOption(it, "Inspect $it") }
        val question = AcpAskUserQuestion("topics", "Scope", "What should be inspected?", isOther = false,
            options = options, isMultiSelect = true)
        val freeForm = AcpAskUserQuestion("code", "Access", "Supply the confirmation code", isSecret = true)
        acp.askUser.state.value = AcpAskUserState.Pending(37, listOf(question, freeForm), emptyMap(), 4L,
            AcpAskUserSubmission.Editing, canSubmit = false)
        acp.composer.state.value = AcpComposerState("Unsent prompt", cursorOffset = 5, revision = 9L, awaitingAnswer = true)
        acp.composer.pendingInputs.value = listOf(QueuedAcpPrompt("queued-1", listOf(AcpPromptPart.Text("Queued follow-up")), 0L))
        val scene = OffscreenScene.create(width = 760, height = 760) {
            WithUiRenderer(AcpEditorProbe) {
                ComposeAcpSession(acp, remember { ComposeAcpSessionState() }, NewLineKey.Enter) {}
            }
        }
        try {
            scene.settle { scene.hasText("Source") && scene.hasText("Queued follow-up") && scene.hasDescription("ACP message") }
            assertFalse(scene.hasText("Answer"))
            assertFalse(scene.hasDescription("ACP answer"))
            assertTrue(scene.text("Queued follow-up").boundsInRoot.top <
                scene.text("Answer the questionnaire above to resume. New prompts will queue.").boundsInRoot.top)
            val session = assertNotNull(acp.state.value.session)
            acp.state.value = acp.state.value.copy(session = session.copy(online = false, state = AcpSessionStateValue.Detached()))
            scene.settle { scene.hasText("Environment offline · you can still answer") }
            assertFalse(scene.hasText("Environment offline · read only"))
            assertFalse(scene.hasText("Answer the questionnaire above to resume. New prompts will queue."))
            assertTrue(scene.hasText("Submit to save your answers. The session resumes when the environment reconnects."))
            scene.click("Source")
            scene.settle { acp.askUser.pending().revision == 5L }
            scene.click("Tests")
            scene.settle { acp.askUser.pending().revision == 6L }
            assertEquals(setOf("Source", "Tests"), acp.askUser.pending().answers.getValue("topics").selectedOptions)
            scene.click("Other")
            scene.settle("custom answer takes focus after selecting Other") { scene.acpFieldFocused("Custom answer for topics") }
            scene.editAcpField("Custom answer for topics", "Docs")
            scene.settle { acp.askUser.pending().answers.getValue("topics").otherText == "Docs" }

            // The exact revision belongs to the questionnaire, never the text editor's draft.
            scene.scene.sendPointerEvent(
                PointerEventType.Scroll, scene.text("Other").boundsInWindow.center, scrollDelta = Offset(0f, 200f),
            )
            scene.settle { scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Answer for code") == true &&
                    it.boundsInWindow.height > 0
            } }
            scene.clickDescription("Answer for code")
            scene.settle("secret answer takes focus before editing") { scene.acpFieldFocused("Answer for code") }
            scene.editAcpField("Answer for code", "not displayed")
            scene.settle { acp.askUser.pending().answers.getValue("code").otherText == "not displayed" }
            val expected = acp.askUser.pending().revision
            scene.settle { scene.hasText("Submit answers") }
            val submit = scene.nodes().single { node -> node.config.getOrNull(SemanticsActions.OnClick) != null &&
                node.children.any { child -> child.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Submit answers" } == true } }
            assertTrue(assertNotNull(submit.config.getOrNull(SemanticsActions.OnClick)?.action)())
            scene.settle { acp.askUser.submissions.size == 1 }
            assertEquals(listOf(37 to expected), acp.askUser.submissions)
            assertEquals("Unsent prompt", acp.composer.state.value.text)
            assertEquals(5, acp.composer.state.value.cursorOffset)
            assertTrue(acp.composer.submissions.isEmpty())
        } finally { scene.close() }
    } }

    test("ACP secret Other field takes focus when selected") { offscreenTest {
        val acp = AcpTabProbe()
        val question = AcpAskUserQuestion("code", "", "Supply the confirmation code", isSecret = true,
            options = listOf(AcpAskUserQuestionOption("Use default", "")))
        acp.askUser.state.value = AcpAskUserState.Pending(38, listOf(question), emptyMap(), 1L,
            AcpAskUserSubmission.Editing, canSubmit = false)
        val scene = OffscreenScene.create {
            WithUiRenderer(AcpEditorProbe) {
                ComposeAcpSession(acp, remember { ComposeAcpSessionState() }, NewLineKey.Enter) {}
            }
        }
        try {
            scene.settle { scene.hasText("Other") }
            assertFalse(scene.hasDescription("Custom answer for code"))
            scene.click("Other")
            scene.settle("secret Other field takes focus") { scene.acpFieldFocused("Custom answer for code") }
        } finally { scene.close() }
    } }

    test("ACP history lazily expands a closed work group, its Reasoning and Tool rows independently") { offscreenTest {
        val acp = AcpTabProbe()
        val detail = "Workspace index"
        val action = AcpToolAction(
            4, "Read files", "completed", toolName = "read_file", kind = "read", inputSummary = "src/Main.kt", detailJson = detail,
        )
        val thought = AcpReasoningProbe(2, "Check the source")
        val blank = AcpReasoningProbe(3, " ")
        val group = AcpWorkGroupProbe(listOf(AcpToolItem(4, Instant.fromEpochSeconds(4), action), blank, thought))
        acp.history.window.value = AcpWebWindow(listOf(
            AcpHistoryItem.Assistant(6, Instant.fromEpochSeconds(6), "Done", 92.seconds),
            AcpHistoryItem.Plan(5, Instant.fromEpochSeconds(5), listOf(AcpPlanEntry("Read the source", "completed"))),
            group,
            AcpHistoryItem.User(0, Instant.fromEpochSeconds(0), "Inspect the project", 0),
        ))
        val scene = OffscreenScene.create {
            WithUiRenderer(AcpEditorProbe) {
                ComposeAcpSession(acp, remember { ComposeAcpSessionState() }, NewLineKey.Enter) {}
            }
        }
        try {
            val toolLabel = "✓ Read files · read · src/Main.kt"
            scene.settle { scene.hasText("Worked for 1m 32s") && scene.hasText("Take 3 actions") }
            assertTrue(scene.hasText("[✓] Read the source"))
            assertFalse(scene.hasText(toolLabel))
            assertEquals(0, group.expansions)
            scene.click("Take 3 actions")
            scene.settle { scene.hasText(toolLabel) }
            assertEquals(1, group.expansions)
            assertFalse(scene.hasText("Check the source"))
            assertFalse(scene.hasText(detail))
            scene.click("Think")
            scene.settle { scene.hasText("Check the source") }
            scene.click("Think", occurrence = 1)
            scene.settle { scene.hasText("Check the source") && !blank.expanded.value }
            scene.click(toolLabel)
            scene.settle { scene.hasText(detail) && scene.hasText("src/Main.kt") }
            scene.click(toolLabel)
            scene.settle { !scene.hasText(detail) }
            assertTrue(scene.hasText("Check the source"))
            scene.click("Take 3 actions")
            scene.settle { !scene.hasText("Check the source") && !scene.hasText(toolLabel) }
        } finally { scene.close() }
    } }

    test("ACP answered history renders choice descriptions without revealing secret answers") { offscreenTest {
        val now = Instant.fromEpochSeconds(0)
        val entry = AcpAskUserEntry(
            4, AcpAskUserArgs(listOf(
                AcpAskUserQuestion("path", "Target", "Where?", options = listOf(AcpAskUserQuestionOption("Docs", "Read the docs"))),
                AcpAskUserQuestion("code", "Access", "What was your access code?", isSecret = true),
            )),
            AcpAskUserAnswer(mapOf(
                "path" to AcpAskUserQuestionAnswer(listOf("Docs")),
                "code" to AcpAskUserQuestionAnswer(listOf("secret fixture")),
            )), AcpAskUserSource.KodexAsk, now,
        )
        val scene = OffscreenScene.create {
            AcpHistoryRow(AcpHistoryItem.AskUser(8, now, entry), remember { ComposeAcpSessionState() })
        }
        try {
            scene.settle { scene.hasText("Docs") && scene.hasText("Read the docs") && scene.hasText("[hidden]") }
            assertFalse(scene.hasText("secret fixture"))
            assertFalse(scene.hasText("Submit answer"))
        } finally { scene.close() }
    } }

    test("ACP page keys pause follow; prepend history and jump to latest without losing the first entry") { offscreenTest {
        val acp = AcpTabProbe()
        val all = (0..383).map { AcpHistoryItem.User(it, Instant.fromEpochSeconds(it.toLong()), "Prompt $it", 0) }.reversed()
        val requested = mutableSetOf<Int>()
        var jump: AcpHistoryScrollEffect? = null
        val latestWindow = AcpWebWindow(all.take(192), hasOlder = true) { requested += it.commitIndex }
        acp.history.window.value = latestWindow
        acp.history.onRequestLatest = {
            acp.history.window.value = latestWindow
            acp.history.followsLatest.value = true
            jump = AcpHistoryScrollEffect(AcpHistoryScrollTarget.Latest)
            acp.history.pendingScrollEffect.value = jump
        }
        val widget = ComposeAcpSessionState()
        val scene = OffscreenScene.create(width = 760, height = 500) {
            WithUiRenderer(AcpEditorProbe) { ComposeAcpSession(acp, widget, NewLineKey.Enter) {} }
        }
        try {
            scene.settle("newest page") { scene.hasText("Prompt 383") && acp.history.visible.isNotEmpty() }
            val focus = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("ACP session history") == true &&
                    it.config.getOrNull(SemanticsActions.RequestFocus)?.action != null
            }
            assertTrue(assertNotNull(focus.config.getOrNull(SemanticsActions.RequestFocus)?.action)())
            val before = widget.history.firstVisibleItemIndex
            scene.key(Key.PageUp)
            scene.settle("PageUp pauses follow") { widget.history.firstVisibleItemIndex > before && !acp.history.followsLatest.value }
            val pagedIndex = widget.history.firstVisibleItemIndex
            scene.key(Key.PageDown)
            scene.settle("PageDown moves toward the newest edge") { widget.history.firstVisibleItemIndex < pagedIndex }
            // Showing the jump action shrinks the viewport. The next half-page can stop
            // a few pixels from the bottom; only actual arrival should restore follow.
            if (!acp.history.followsLatest.value) scene.key(Key.PageDown)
            scene.settle("reaching the newest edge restores follow") {
                acp.history.followsLatest.value && widget.history.firstVisibleItemIndex == 0
            }

            val position = focus.boundsInWindow.center
            fun older() = scene.scene.sendPointerEvent(PointerEventType.Scroll, position, scrollDelta = Offset(0f, -50_000f))
            older()
            scene.settle("older edge requests a page") { 192 in requested && acp.history.visible.any { it.commitIndex == 192 } }
            assertFalse(acp.history.followsLatest.value)

            // The first page grows the window to 256; later pages replace 64 rows
            // on the opposite edge, matching the ACP viewport's bounded paging.
            for ((offset, oldest) in listOf(0 to 128, 64 to 64, 128 to 0)) {
                val visibleBefore = acp.history.visible.map { it.commitIndex }
                acp.history.window.value = AcpWebWindow(all.drop(offset).take(256), hasOlder = oldest > 0, hasNewer = offset > 0)
                scene.settle("prepending after $offset newer rows preserves the reading window") {
                    acp.history.visible.map { it.commitIndex } == visibleBefore && scene.hasDescription("Jump to latest")
                }
                older()
                scene.settle("older edge $oldest becomes visible") { acp.history.visible.any { it.commitIndex == oldest } }
            }
            assertTrue(scene.hasText("Prompt 0"))
            scene.clickDescription("Jump to latest")
            scene.settle("explicit jump is measured and acknowledged") {
                jump?.let { it in acp.history.acknowledged } == true && scene.hasText("Prompt 383")
            }
            assertFalse(scene.hasDescription("Jump to latest"))
        } finally {
            scene.close()
            assertTrue(acp.history.visible.isEmpty())
        }
    } }

    test("ACP disclosure keeps the history reading anchor when its contents grow") { offscreenTest {
        val model = AcpHistoryProbe()
        val widget = ComposeAcpSessionState()
        val reasoning = AcpReasoningProbe(10, (0..6).joinToString("\n") { "Reasoning line $it" })
        val after = (11..15).map { AcpHistoryItem.User(it, Instant.fromEpochSeconds(it.toLong()), "Later $it", 0) }.reversed()
        val before = (0..9).map { AcpHistoryItem.User(it, Instant.fromEpochSeconds(it.toLong()), "Earlier $it", 0) }.reversed()
        model.window.value = AcpWebWindow(after + reasoning + before)
        model.followsLatest.value = false
        val scene = OffscreenScene.create(width = 480, height = 500) {
            Box(Modifier.height(300.dp)) { ComposeAcpHistory(model, widget, null) }
        }
        try {
            scene.settle { model.visible.isNotEmpty() }
            widget.history.requestScrollToItem(after.size)
            scene.settle { widget.history.firstVisibleItemIndex == after.size && scene.hasText("Think") }
            val anchorY = scene.text("Think").positionInRoot.y
            scene.click("Think")
            scene.settle { reasoning.expanded.value }
            assertEquals(anchorY, scene.text("Think").positionInRoot.y, 1f)
            assertFalse(model.followsLatest.value)
        } finally { scene.close() }
    } }

    test("ACP Assistant Markdown uses a single raw/render toggle and consecutive heading") { offscreenTest {
        val acp = AcpTabProbe()
        acp.history.window.value = AcpWebWindow(listOf(
            AcpHistoryItem.Assistant(2, Instant.fromEpochSeconds(2), "**Second item**", null),
            AcpHistoryItem.Assistant(1, Instant.fromEpochSeconds(1), "**First item**", null),
        ))
        val scene = OffscreenScene.create {
            ComposeAcpHistory(acp.history, remember { ComposeAcpSessionState() }, null)
        }
        try {
            scene.settle { scene.hasText("Second item") && scene.hasText("First item") }
            assertEquals(1, scene.nodes().count { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Assistant" } == true })
            scene.contextText("Second item")
            scene.settle { scene.hasText("Show raw") }
            assertFalse(scene.hasText("Revert"))
            assertFalse(scene.hasText("Fork"))
            scene.click("Show raw")
            scene.settle { scene.hasText("**Second item**") && scene.hasText("First item") }
            scene.contextText("**Second item**")
            scene.settle { scene.hasText("Show rendered") }
            scene.click("Show rendered")
            scene.settle { scene.hasText("Second item") && !scene.hasText("**Second item**") }
        } finally { scene.close() }
    } }

    test("selected ACP tab mounts a rich right-side index and checks out an unloaded commit") { offscreenTest {
        val acp = AcpTabProbe()
        val app = object : NavigationApplication(emptyList()) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
        }
        app.navigation.value = ApplicationNavigationState(listOf(ApplicationTab.AcpSession(acp)), ApplicationTabSelection.SelectedTab(0))
        val sidebars = TestSidebarPreferences(SidebarSettings(rightWidth = 36, activeRight = ToolWindowId.HistoryIndex))
        val first = AcpHistoryItem.User(0, Instant.fromEpochSeconds(1), "First stored prompt", 0)
        val last = AcpHistoryItem.Assistant(350, Instant.fromEpochSeconds(351), "Newest result", null)
        acp.history.window.value = AcpWebWindow(listOf(last), hasOlder = true)
        acp.historyIndex.window.value = AcpHistoryIndexWindow(listOf(
            AcpHistoryIndexEntry(0, AcpCommitType.UserMessage, "First prompt summary", "Detailed prompt past the preview.", first.createdAt),
            AcpHistoryIndexEntry(349, AcpCommitType.Plan, "Plan summary", "More detailed plan.", Instant.fromEpochSeconds(350)),
            AcpHistoryIndexEntry(350, AcpCommitType.AssistantMessage, "Newest result summary", last.text, last.createdAt),
        ))
        acp.historyIndex.onCheckOut = acp.history::requestScrollToCommitIndex
        val effect = AcpHistoryScrollEffect(AcpHistoryScrollTarget.Item(first))
        acp.history.onRequestIndex = {
            assertEquals(0, it)
            acp.history.followsLatest.value = false
            acp.history.window.value = AcpWebWindow(listOf(first), hasNewer = true)
            acp.history.pendingScrollEffect.value = effect
        }
        val key = MutableStateFlow(NewLineKey.Enter)
        val scene = OffscreenScene.create(width = 1400, height = 700) {
            WithUiRenderer(AcpEditorProbe) { ComposeApplicationScreen(app, key, sidebars, { throw it }, { false }) }
        }
        try {
            scene.settle { scene.hasDescription("ACP History Index") && scene.hasText("First prompt summary") && 0 in acp.historyIndex.shown }
            assertTrue(scene.hasText("Plan · #349"))
            assertTrue(scene.hasText("Assistant · #350"))
            assertFalse(scene.hasText(first.text))
            scene.scene.sendPointerEvent(PointerEventType.Move, scene.text("First prompt summary").boundsInWindow.center)
            scene.settle { scene.hasText("Index: 0") && scene.hasText("Detailed prompt past the preview.") }
            scene.clickDescription("ACP history index 0")
            scene.settle { effect in acp.history.acknowledged && scene.hasText(first.text) }
            assertFalse(scene.hasText(last.text))
            sidebars.toggle(ToolWindowId.TerminalSessions)
            scene.settle { scene.hasText("ACP sessions do not have built-in terminal sessions.") && !scene.hasDescription("ACP History Index") }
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
            scene.settle { scene.hasText("Add an ACP client in Settings before starting a session.") }
            model.setWorkingDirectory("/ignored")
            model.setInitialPrompt("Cannot send without a client")
            assertFalse(model.state.value.canSend)
            scene.click("Send")
            assertNull(business.spawn)
            model.setInitialPrompt("")
            business.clients["desktop-acp"] = acpClient("desktop-acp", "desktop")
            model.refresh()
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
            assertEquals("desktop-acp", business.spawn?.clientId)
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
            scene.awaitAcp { scene.hasText("Add a new ACP client to use a different environment, command, or arguments.") }
            scene.clickDescription("Environment: offline · Offline")
            assertFalse(scene.hasDescription("Environment: online"))
            assertEquals("offline", assertIs<AcpClientDialog.Editing>(model.state.value.dialog).environmentId)
            scene.click("Cancel")
            scene.settle { scene.hasText("offline · example-agent") && scene.hasText("Offline") }

            business.clients[saved.id] = saved.copy(online = true)
            model.refresh()
            scene.settle { scene.hasText("offline · example-agent") && scene.hasText("Online") }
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
            assertEquals(
                saved.copy(defaults = mapOf("model" to "pro"), cachedConfigOptions = acpOptions, online = true),
                business.clients.getValue(saved.id),
            )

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
                clientName = "agy-macbook",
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
                clientName = "agy-macbook",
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
                clientName = "agy-ubuntu",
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
                                displayName = "agy-macbook",
                                clientConfigId = "cfg-agy",
                            ),
                            AcpEnvironmentGroup(
                                environmentName = "ubuntu",
                                online = false,
                                directories = listOf(
                                    AcpDirectoryGroup(offlineSession.cwd, listOf(offlineSession), title = "BuildKodex"),
                                ),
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

private fun OffscreenScene.acpFieldFocused(label: String): Boolean {
    fun isFocused(node: SemanticsNode): Boolean =
        node.config.getOrNull(SemanticsProperties.Focused) == true || node.children.any(::isFocused)
    return nodes().any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true && isFocused(it) }
}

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
    override fun streamCatalogNonce() = MutableStateFlow(0L)
    override fun followText(textKey: String): Nothing = unexpected()
    override suspend fun countCommitsIn(sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>): Nothing =
        unexpected()
    override suspend fun queryCommits(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>, direction: AcpCommitDirection, limit: Int,
    ): Nothing = unexpected()
    override suspend fun createAcpAskUser(sessionId: AcpSessionId, args: AcpAskUserArgs, waitForAnswer: Boolean): Nothing = unexpected()
    override suspend fun submitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int, answers: AcpAskUserAnswer): Nothing = unexpected()
    override suspend fun awaitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int): Nothing = unexpected()
    override suspend fun getSubmitReceipt(sessionId: AcpSessionId, commandId: String): Nothing = unexpected()
    override suspend fun getLatestHandoff(sessionId: AcpSessionId): Nothing = unexpected()
    override suspend fun keepSessionAlive(sessionId: AcpSessionId): Nothing = unexpected()

    data class Spawn(val clientId: String, val cwd: String, val overrides: Map<String, String>, val parts: List<AcpPromptPart>?)

    val clients = linkedMapOf<String, AcpClientConfig>()
    var probedOptions: suspend () -> List<AcpConfigOption> = { acpOptions }
    var spawn: Spawn? = null

    override suspend fun listEnvironments(): List<AcpEnvironmentSummary> = unexpected()
    override suspend fun listClientConfigs() = clients.values.toList()
    override suspend fun upsertClientConfig(
        id: String?, name: String, environmentId: String, command: String, args: List<String>, defaults: Map<String, String>,
    ): AcpClientConfig {
        val saved = id?.let(clients::getValue)
        check(saved == null || saved.environmentId == environmentId && saved.command == command && saved.args == args)
        val client = (saved ?: acpClient("new", name)).copy(
            name = name, environmentId = environmentId, environmentName = environmentId, command = command,
            args = args, defaults = defaults, online = saved?.online ?: (environmentId == "online"),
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
        clientConfigId: String, cwd: String, configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?,
    ): AcpSessionSummary {
        val client = clients.getValue(clientConfigId)
        spawn = Spawn(clientConfigId, cwd, configOverrides, initialParts)
        return AcpTabProbe().state.value.session!!
            .copy(clientConfigId = client.id, clientName = client.name, environmentName = client.environmentName, cwd = cwd)
    }

    private fun unexpected(): Nothing = error("Unexpected ACP request")
    override suspend fun listSessions(environmentName: String?, includeArchived: Boolean) = unexpected()
    override suspend fun getSession(sessionId: AcpSessionId) = unexpected()
    override suspend fun readEvents(sessionId: AcpSessionId, afterSeq: Int?, beforeSeq: Int?, limit: Int, view: AcpReadView) = unexpected()
    override fun streamSession(sessionId: AcpSessionId) = unexpected()
    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>, commandId: String): AcpSubmitReceipt =
        unexpected()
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
        sessionId, "cfg-daemon", "Daemon ACP", "daemon", "/project", "Example", online = true,
        state = AcpSessionStateValue.Idle, createdAt = Instant.fromEpochSeconds(0), updatedAt = Instant.fromEpochSeconds(0),
    )))
    override val history = AcpHistoryProbe()
    override val historyIndex = AcpIndexProbe()
    override val askUser = AcpAskProbe()
    override val composer = AcpComposerProbe()
    var stops = 0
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

internal class AcpWebWindow(
    private val items: List<AcpHistoryItem>,
    override val hasOlder: Boolean = false,
    override val hasNewer: Boolean = false,
    private val onAccess: (AcpHistoryItem) -> Unit = {},
) : AcpHistoryWindow {
    override val size get() = items.size
    override fun peek(index: Int) = items.getOrNull(index)
    override fun get(index: Int) = peek(index)?.also(onAccess)
}

internal class AcpHistoryProbe : AcpHistoryViewModel {
    override val window = MutableStateFlow<AcpHistoryWindow>(AcpWebWindow(emptyList()))
    override val loadState = MutableStateFlow<AcpHistoryLoadState>(AcpHistoryLoadState.Ready)
    override val followsLatest = MutableStateFlow(true)
    override val pendingScrollEffect = MutableStateFlow<AcpHistoryScrollEffect?>(null)
    override val activeToolCalls = MutableStateFlow<List<AcpActiveToolCall>>(emptyList())
    override val liveThoughtText = MutableStateFlow("")
    override val liveMessageText = MutableStateFlow("")
    override val activeTurnDuration = MutableStateFlow<Duration?>(null)
    var visible: List<AcpHistoryItem> = emptyList()
    var onRequestIndex: (Int) -> Unit = {}
    var onRequestLatest: () -> Unit = {}
    val acknowledged = mutableListOf<AcpHistoryScrollEffect>()
    override fun reportViewport(window: AcpHistoryWindow, visibleItems: List<AcpHistoryItem>) {
        assertSame(this.window.value, window)
        assertTrue(visibleItems.all { item -> (0 until window.size).any { window.peek(it) === item } })
        visible = visibleItems
    }
    override fun setFollowsLatest(window: AcpHistoryWindow, followsLatest: Boolean) {
        assertSame(this.window.value, window)
        this.followsLatest.value = followsLatest
    }
    override fun acknowledgeScrollEffect(effect: AcpHistoryScrollEffect) {
        assertTrue(pendingScrollEffect.compareAndSet(effect, null))
        acknowledged += effect
    }
    override fun requestScrollToLatest() = onRequestLatest()
    override fun requestScrollToCommitIndex(commitIndex: Int) = onRequestIndex(commitIndex)
}

internal class AcpIndexProbe : AcpHistoryIndexViewModel {
    override val window = MutableStateFlow(AcpHistoryIndexWindow())
    override val loadState = MutableStateFlow<AcpHistoryLoadState>(AcpHistoryLoadState.Ready)
    val shown = mutableSetOf<Int>()
    var onCheckOut: (Int) -> Unit = {}
    override fun onRowVisible(commitIndex: Int) { shown += commitIndex }
    override fun checkOut(commitIndex: Int) = onCheckOut(commitIndex)
}

internal class AcpComposerProbe : AcpComposerViewModel {
    override val state = MutableStateFlow(AcpComposerState())
    override val pendingInputs = MutableStateFlow<List<QueuedAcpPrompt>>(emptyList())
    val submissions = mutableListOf<Long>()
    override fun update(text: String, cursorOffset: Int) {
        state.value = state.value.copy(text = text, cursorOffset = cursorOffset, revision = state.value.revision + 1)
    }
    override fun setImages(images: List<AcpPromptPart.Image>) {
        state.value = state.value.copy(images = images, revision = state.value.revision + 1)
    }
    override fun submit(expectedRevision: Long) { submissions += expectedRevision }
}

internal class AcpAskProbe : AcpAskUserViewModel {
    override val state = MutableStateFlow<AcpAskUserState>(AcpAskUserState.Idle)
    val submissions = mutableListOf<Pair<Int, Long>>()
    fun pending() = state.value as AcpAskUserState.Pending
    private fun edit(askId: Int, questionId: String, transform: (AcpAskUserDraftAnswer) -> AcpAskUserDraftAnswer) {
        val current = pending()
        assertEquals(current.askId, askId)
        val answers = current.answers + (questionId to transform(current.answers[questionId] ?: AcpAskUserDraftAnswer()))
        state.value = current.copy(answers = answers, revision = current.revision + 1,
            canSubmit = current.questions.all {
                val answer = answers[it.id]
                answer?.selectedOptions.orEmpty().isNotEmpty() || !answer?.otherText.isNullOrBlank()
            })
    }
    override fun selectOption(askId: Int, questionId: String, label: String) = edit(askId, questionId) {
        it.copy(selectedOptions = if (label in it.selectedOptions) it.selectedOptions - label else it.selectedOptions + label)
    }
    override fun selectOther(askId: Int, questionId: String) = edit(askId, questionId) { it.copy(otherText = "") }
    override fun setOtherText(askId: Int, questionId: String, text: String) = edit(askId, questionId) { it.copy(otherText = text) }
    override fun submit(askId: Int, expectedRevision: Long) {
        assertEquals(pending().revision, expectedRevision)
        assertEquals(pending().askId, askId)
        submissions += askId to expectedRevision
        state.value = pending().copy(submission = AcpAskUserSubmission.Submitting)
    }
}

private class AcpReasoningProbe(override val commitIndex: Int, override val text: String) : AcpReasoningItem {
    override val createdAt = Instant.fromEpochSeconds(commitIndex.toLong())
    override val expanded = MutableStateFlow(false)
    override fun toggleExpanded() { if (text.isNotBlank()) expanded.value = !expanded.value }
}

private class AcpWorkGroupProbe(private val children: List<AcpWorkItem>) : AcpWorkGroupItem {
    override val commitIndex = children.last().commitIndex
    override val createdAt = children.last().createdAt
    override val lastCommitIndex = children.first().commitIndex
    override val itemCount = children.size
    override val state = MutableStateFlow<AcpWorkGroupState>(AcpWorkGroupState.Collapsed(2.seconds))
    var expansions = 0
    override fun toggleExpanded() {
        state.value = if (state.value is AcpWorkGroupState.Expanded) AcpWorkGroupState.Collapsed(2.seconds)
        else {
            expansions++
            AcpWorkGroupState.Expanded(2.seconds, children)
        }
    }
}
