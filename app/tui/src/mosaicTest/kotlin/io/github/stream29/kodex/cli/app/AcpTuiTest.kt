package io.github.stream29.kodex.cli.app

import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.*
import io.github.stream29.kodex.app.acp.*
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.cli.acp.MosaicAcpCatalog
import io.github.stream29.kodex.cli.acp.MosaicAcpSession
import io.github.stream29.kodex.cli.components.LazyListState
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.ToolWindowId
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
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val acpTuiTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("ACP catalog and launcher share navigation with the built-in tab; closing does not stop") {
        withSettingsApplication { app ->
            val builtIn = app.viewModel.submitRendererSession("Built-in")
            val builtInLabel = "[${builtIn.name.value}]"
            val acp = RecordingAcpTab(acpSummary())
            val profiles = listOf(
                acpClient("daily", "Daily"),
                acpClient("review", "Review").copy(environmentId = "remote", environmentName = "remote"),
                acpClient("offline", "Spare", online = false),
            )
            val business = RecordingAcpBusiness(profiles)
            val releaseProbe = CompletableDeferred<Unit>()
            business.beforeProbe = { if (it == "review") releaseProbe.await() }
            val scope = CoroutineScope(currentCoroutineContext())
            val launcher = createNewAcpSessionViewModel(
                scope, business, resolveDefaultDirectory = { "/workspace" }, onCreated = {},
            )
            val clients = createAcpConfigViewModel(scope, business)
            val tabCommands = mutableListOf<String>()
            val failures = mutableListOf<Throwable>()
            val rejectedRename = IllegalStateException("Rename unavailable")
            var rejectRename = true
            val root = object : ApplicationViewModel by app.viewModel {
                override val navigation = MutableStateFlow(app.viewModel.navigation.value)
                override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
                override val newAcpSession = launcher
                override val acpCatalog = RecordingAcpCatalog(
                    acp.state.value.session!!,
                    onOpen = {
                        val tabs = navigation.value.tabs
                        navigation.value = navigation.value.copy(
                            tabs = tabs + ApplicationTab.AcpSession(acp),
                            selection = ApplicationTabSelection.SelectedTab(tabs.size),
                        )
                    },
                    onNew = { navigation.value = navigation.value.copy(selection = ApplicationTabSelection.NewAcpSession) },
                )

                override suspend fun selectTab(target: AgentTabViewModel): Boolean {
                    assertSame(builtIn, target)
                    navigation.value = navigation.value.copy(selection = ApplicationTabSelection.SelectedTab(0))
                    return true
                }

                override suspend fun selectAcpTab(target: AcpSessionTabViewModel): Boolean {
                    assertSame(acp, target)
                    navigation.value = navigation.value.copy(selection = ApplicationTabSelection.SelectedTab(1))
                    return true
                }

                override suspend fun closeAcpTab(target: AcpSessionTabViewModel): Boolean {
                    assertSame(acp, target)
                    navigation.value = navigation.value.copy(
                        tabs = navigation.value.tabs.take(1), selection = ApplicationTabSelection.SelectedTab(0),
                    )
                    return true
                }

                override suspend fun closeAndArchiveAcpSession(target: AcpSessionTabViewModel): Boolean {
                    assertSame(acp, target)
                    tabCommands += "archive"
                    target.applySessionMetadata(fixtureTime, archived = true)
                    return closeAcpTab(target)
                }

                override suspend fun unarchiveAcpSession(target: AcpSessionTabViewModel): Boolean {
                    assertSame(acp, target)
                    tabCommands += "unarchive"
                    target.applySessionMetadata(fixtureTime, archived = false)
                    return true
                }

                override suspend fun openRenameAcpSessionPopup(target: AcpSessionTabViewModel): ApplicationPopupState.RenameSession {
                    assertSame(acp, target)
                    tabCommands += "open rename"
                    val child = createSessionRenameViewModel(checkNotNull(target.state.value.session).title) {
                        if (rejectRename) throw rejectedRename
                        tabCommands += "rename"
                        target.applySessionMetadata(fixtureTime, title = it)
                    }
                    return ApplicationPopupState.RenameSession(object : RenameSessionPopupViewModel, SessionRenameViewModel by child {
                        override val target: PersistedSessionViewModel? = null
                    }).also { popup.value = it }
                }

                override suspend fun openDeleteAcpSessionPopup(target: AcpSessionTabViewModel): ApplicationPopupState.DeleteAcpSession {
                    assertSame(acp, target)
                    assertIs<AcpSessionStateValue.Idle>(target.state.value.session?.state)
                    tabCommands += "open delete"
                    val child = object : AcpSessionDeleteViewModel {
                        override val sessionId = target.sessionId
                        override val name = target.state.value.session?.title
                        override var isActive = true
                            private set
                        override suspend fun delete(): Boolean {
                            tabCommands += "delete"
                            closeAcpTab(target)
                            close()
                            popup.value = ApplicationPopupState.Closed
                            return true
                        }
                        override fun close() { isActive = false }
                    }
                    return ApplicationPopupState.DeleteAcpSession(child).also { popup.value = it }
                }

                override suspend fun openNewAcpWorkingDirectoryPopup(): ApplicationPopupState.WorkingDirectory {
                    val state = launcher.state.value
                    val picker = createWorkspaceDirectoryViewModel(
                        state.selectedClient!!.id, state.cwd,
                        MutableStateFlow(profiles.map { client ->
                            acpEnvironment(client.id, if (client.online) EnvironmentStatus.Online else EnvironmentStatus.Offline)
                                .copy(displayName = "ACP Client: ${client.name}" + if (client.online) " · Online" else "")
                        }),
                        canChangeEnvironment = true,
                        createPicker = { path, id ->
                            acpTuiPicker(scope, path, profiles.first { it.id == id }.environmentId)
                        },
                    ) { id, dir ->
                        launcher.selectClient(profiles.first { it.id == id })
                        launcher.setWorkingDirectory(dir)
                    }
                    return ApplicationPopupState.WorkingDirectory(picker).also { popup.value = it }
                }

                override suspend fun openSettingsPopup(
                    target: PersistedSessionViewModel?, initialPage: SettingsPage,
                ): ApplicationPopupState.Settings {
                    assertNull(target)
                    assertEquals(SettingsPage.Acp, initialPage)
                    val settings = app.viewModel.openSettingsPopup(target, initialPage)
                    val model = object : SettingsViewModel by settings.viewModel {
                        override val acp = clients
                    }
                    return ApplicationPopupState.Settings(null, model).also { popup.value = it }
                }

                override fun dismissPopup(expected: ApplicationPopupState.Open): Boolean {
                    assertSame(expected, popup.value)
                    popup.value = ApplicationPopupState.Closed
                    return true
                }
            }

            try { runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                val newLineKey = MutableStateFlow(NewLineKey.ShiftEnter)
                setContentAndSnapshot { SessionTreeCliScreen(root, newLineKey, app.sidebarSettings, onOperationFailure = failures::add) }
                clickText(awaitRootText("[ACP Sessions]"), "[ACP Sessions]")
                clickText(awaitRootText("[+]"), "[+]")
                val launcherScreen = awaitRootText("Start a new ACP session")
                assertTrue("[New ACP Session]" in launcherScreen.lineSequence().first(), launcherScreen)
                assertEquals(ToolWindowId.AcpSessions, app.sidebarSettings.state.value.activeLeft)
                assertTrue("Describe a task to work on together." in launcherScreen)
                sendKeyEvent(KeyboardEvent(codepoint = 'X'.code))
                awaitRootText("X")
                sendKeyEvent(KeyboardEvent(codepoint = 13, modifiers = KeyboardEvent.ModifierShift))
                awaitSnapshot()
                sendKeyEvent(KeyboardEvent(codepoint = 'Y'.code))
                awaitRootText("Y")
                assertEquals("X\nY", launcher.state.value.initialPrompt)
                assertTrue(business.spawns.isEmpty())

                val workspace = awaitRootText("[Daily:/workspace]")
                assertFalse("[Client: Daily]" in workspace, workspace)
                clickText(workspace, "[Daily:/workspace]")
                val selector = "[ACP Client: Daily · Online ▾]"
                clickText(awaitRootText(selector), selector)
                val clientChoices = awaitRootText("ACP Client: Review · Online")
                assertTrue("ACP Client: Spare (offline)" in clientChoices, clientChoices)
                clickText(clientChoices, "ACP Client: Review · Online")
                clickText(awaitRootText("[picked/]"), "[picked/]")
                assertEquals("daily", launcher.state.value.selectedClient?.id)
                assertEquals("/workspace", launcher.state.value.cwd)
                clickText(awaitRootText("/remote/home/picked"), "[Select]")
                awaitRootText("Probing ACP options…")
                releaseProbe.complete(Unit)
                val paired = awaitRootText("[Fast Low]")
                assertFalse("Thinking Level:" in paired, paired)
                clickText(paired, "[Fast Low]")
                clickText(awaitRootText("Careful"), "Careful")
                assertTrue(launcher.state.value.configOverrides.isEmpty())
                clickText(awaitRootText("High"), "High")
                awaitRootText("[Careful High]")
                clickText(awaitRootText("[Plan]"), "[Plan]")
                clickText(awaitRootText("Execute"), "Execute")
                val configured = awaitRootText("[Careful High]")
                for (label in listOf("[Review:/remote/home/picked]", "[Execute]", "[Settings]", "[Send]")) {
                    assertTrue(label in configured, configured)
                }
                clickText(configured, "[Send]")
                awaitRootText("[Plan]")
                assertEquals(
                    listOf(RecordedSpawn("review", "/remote/home/picked",
                        mapOf("model" to "careful", "thought_level" to "high", "mode" to "execute"), "X\nY")),
                    business.spawns,
                )
                clickText(awaitRootText("[Settings]"), "[Settings]")
                val settings = awaitRootText("sandbox · agy")
                assertTrue("ACP clients" in settings && "Online" in settings, settings)
                clickText(awaitRootText("[Close]"), "[Close]")

                clickText(awaitRootText("[ACP demo"), "[ACP demo")
                val mixed = awaitRootText("[ACP: ACP demo]").lineSequence().first()
                assertTrue(mixed.indexOf(builtInLabel) in 0 until mixed.indexOf("[ACP: ACP demo]"), mixed)
                acp.composer.update("Unsent ACP draft")
                clickText(awaitRootText(builtInLabel), builtInLabel)
                assertSame(builtIn, root.navigation.value.selectedTab)
                clickText(awaitRootText("[ACP: ACP demo]"), "[ACP: ACP demo]")
                awaitRootText("Unsent ACP draft")
                clickText(awaitRootText("[Settings]"), "[Settings]")
                awaitRootText("ACP clients")
                clickText(awaitRootText("[Close]"), "[Close]")

                suspend fun openTabMenu(title: String): String {
                    val label = "ACP: $title]"
                    val row = awaitRootText(label).lineSequence().first()
                    val col = row.indexOf(label) + 1
                    assertTrue(col > 0, row)
                    sendMouseEvent(MouseEvent(col, 0, MouseEvent.Type.Press, MouseEvent.Button.Right))
                    sendMouseEvent(MouseEvent(col, 0, MouseEvent.Type.Release))
                    return awaitRootText("Close ACP tab")
                }
                val menu = openTabMenu("ACP demo")
                assertTrue(listOf("ACP Session #1", "Environment: sandbox", "Created at:", "Updated at:",
                    "Rename Session", "Archive Session and close tab", "Delete Session").all { it in menu }, menu)
                assertFalse("Stop Session" in menu)
                clickText(menu, "Close ACP tab")
                assertSame(builtIn, assertIs<ApplicationTab.BuiltInAgent>(root.navigation.value.tabs.single()).tab)
                assertEquals(0, acp.stops)

                root.acpCatalog.openSession(acp.sessionId)
                clickText(openTabMenu("ACP demo"), "Rename Session")
                awaitRootText("Rename session")
                val rename = assertIs<ApplicationPopupState.RenameSession>(root.popup.value)
                assertEquals("ACP demo", rename.viewModel.draftName.value)
                sendKeyEvent(KeyboardEvent(codepoint = '!'.code))
                awaitRootText("ACP demo!")
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitRootText("Rename session")
                assertSame(rename, root.popup.value)
                assertTrue(rename.viewModel.isActive)
                assertSame(rejectedRename, failures.single())
                rejectRename = false
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitRootText("[ACP: ACP demo!]")
                assertSame(ApplicationPopupState.Closed, root.popup.value)

                val idle = checkNotNull(acp.state.value.session)
                acp.state.value = acp.state.value.copy(session = idle.copy(
                    state = AcpSessionStateValue.Running("turn", AcpRunningPhase.Started),
                ))
                awaitRootText("Running…")
                val runningMenu = openTabMenu("ACP demo!")
                assertTrue("Delete Session" in runningMenu)
                assertSame(ApplicationPopupState.Closed, root.popup.value)
                sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Up)) // Wrap from Rename; skip disabled Delete.
                awaitSnapshot()
                sendKeyEvent(KeyboardEvent(codepoint = 13))
                awaitRootText(builtInLabel)
                assertEquals(listOf("open rename", "rename", "archive"), tabCommands)
                assertSame(builtIn, root.navigation.value.selectedTab)

                acp.state.value = acp.state.value.copy(session = idle.copy(archived = true))
                root.acpCatalog.openSession(acp.sessionId)
                clickText(openTabMenu("ACP demo!"), "Unarchive Session")
                assertFalse(checkNotNull(acp.state.value.session).archived)
                assertSame(acp, assertIs<ApplicationTab.AcpSession>(root.navigation.value.selectedApplicationTab).tab)

                clickText(openTabMenu("ACP demo!"), "Delete Session")
                val confirmation = awaitRootText("Delete ACP demo!?")
                assertTrue("Permanently deletes Kodex's session record" in confirmation, confirmation)
                sendKeyEvent(KeyboardEvent(codepoint = 13)) // Cancel has initial focus.
                awaitRootText("[ACP: ACP demo!]")
                assertSame(ApplicationPopupState.Closed, root.popup.value)
                assertEquals(listOf("open rename", "rename", "archive", "unarchive", "open delete"), tabCommands)
                clickText(openTabMenu("ACP demo!"), "Delete Session")
                clickText(awaitRootText("Delete ACP demo!?"), "[Delete]")
                assertSame(builtIn, root.navigation.value.selectedTab)
                assertEquals(listOf("open rename", "rename", "archive", "unarchive", "open delete", "open delete", "delete"), tabCommands)
                assertEquals(0, acp.stops)
            } } finally {
                (root.popup.value as? ApplicationPopupState.WorkingDirectory)?.viewModel?.close()
                launcher.close()
                clients.close()
            }
        }
    }

    test("Settings ACP clients can be added, probed, edited, and deleted after confirmation") {
        withSettingsApplication { app ->
            val offline = acpClient("offline", "Offline profile", online = false)
            val business = RecordingAcpBusiness(listOf(offline))
            createAcpConfigViewModel(CoroutineScope(currentCoroutineContext()), business).use { clients ->
                clients.observeEnvironments(MutableStateFlow(listOf(
                    acpEnvironment("sandbox", EnvironmentStatus.Online),
                    acpEnvironment("spare", EnvironmentStatus.Online),
                )))
                val settings = app.viewModel.openSettingsPopup(null, SettingsPage.General)
                val model = object : SettingsViewModel by settings.viewModel { override val acp = clients }
                val root = object : ApplicationViewModel by app.viewModel {
                    override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Settings(null, model))
                }
                runSettingsRootTest {
                    state.size.value = Terminal.Size(120, 40)
                    val newLineKey = MutableStateFlow(NewLineKey.ShiftEnter)
                    val settingsPage = setContentAndSnapshot {
                        SessionTreeCliScreen(root, newLineKey, app.sidebarSettings)
                    }
                    clickText(settingsPage, "[ACP]")
                    val page = awaitRootText("[Offline profile]")
                    assertTrue(page.lines().any { "[Offline profile]" in it && "Offline" in it.substringAfter("]") }, page)
                    clickText(page, "[Add]")
                    awaitRootText("Add ACP client")
                    for (char in "New profile") sendKeyEvent(KeyboardEvent(codepoint = char.code))
                    clickText(awaitRootText("New profile"), "[sandbox · Online]")
                    clickText(awaitRootText("spare · Online"), "spare · Online")
                    clickText(awaitRootText("[spare · Online]"), "[Save]")
                    clickText(awaitRootText("[New profile]"), "[New profile]")
                    clickText(awaitRootText("ACP client details"), "[Probe options]")
                    clickText(awaitRootText("Options: Model, Thinking Level, Mode"), "[Edit]")
                    val editor = awaitRootText("Edit ACP client")
                    for (label in listOf("Name", "Environment", "Command", "Args", "Defaults", "Thinking Level", "Mode")) {
                        assertTrue(label in editor, editor)
                    }
                    clickText(editor, "[Agent default]")
                    clickText(awaitRootText("Careful"), "Careful")
                    clickText(awaitRootText("[Careful]"), "[Save]")
                    val created = clients.state.value.clients.first { it.name == "New profile" }
                    assertEquals("spare", created.environmentId)
                    assertEquals(mapOf("model" to "careful"), created.defaults)
                    assertEquals(listOf(created.id), business.probes)

                    clickText(awaitRootText("[New profile]"), "[New profile]")
                    clickText(awaitRootText("ACP client details"), "[Delete]")
                    clickText(awaitRootText("Delete ACP client"), "[Cancel]")
                    assertTrue(business.deleted.isEmpty())
                    clickText(awaitRootText("[New profile]"), "[New profile]")
                    clickText(awaitRootText("ACP client details"), "[Delete]")
                    clickText(awaitRootText("Delete ACP client"), "[Delete]")
                    awaitRootText("[Offline profile]")
                    assertEquals(listOf(created.id), business.deleted)
                    assertEquals(listOf(offline), clients.state.value.clients)
                }
            }
        }
    }

    test("ACP footer fits narrow usage without hiding controls and omits missing usage") {
        val summary = acpSummary(AcpSessionStateValue.Running("turn", AcpRunningPhase.Started))
        val model = RecordingAcpTab(summary)
        runSettingsRootTest {
            val columns = 36
            state.size.value = Terminal.Size(columns, 18)
            val history = LazyListState()
            model.state.value = AcpSessionTabState(summary.copy(usage = AcpContextUsage(64_000, 256_000)))
            val withPercent = setContentAndSnapshot {
                WithMosaicComponentRenderers { MosaicAcpSession(model, history, columns, 18, NewLineKey.ShiftEnter) {} }
            }
            assertTrue("[Submit] [Stop] 25%" in withPercent && "[Settings]" in withPercent, withPercent)
            assertFalse("64k/256k" in withPercent, withPercent)

            model.state.value = AcpSessionTabState(summary.copy(usage = AcpContextUsage(64_000, 0)))
            val unknown = awaitRootText("64000t")
            assertTrue("[Stop] 64000t" in unknown, unknown)
            assertFalse("25%" in unknown, unknown)

            model.state.value = AcpSessionTabState(summary.copy(usage = null))
            val absent = awaitSnapshot()
            assertFalse("64000t" in absent || "— tokens" in absent, absent)
            assertTrue("[Stop]" in absent && "[Settings]" in absent, absent)
        }
    }

    test("offline structured Ask focuses Other, masks secrets, and submits independently of the composer") {
        val model = RecordingAcpTab(acpSummary(AcpSessionStateValue.Detached(), online = false))
        model.composer.update("Unsent composer draft")
        model.composer.pendingInputs.value = listOf(QueuedAcpPrompt("queued-1", listOf(AcpPromptPart.Text("Previously queued prompt")), 0))
        val questions = listOf(
            AcpAskUserQuestion("color", "", "Choose colors", isOther = false, isMultiSelect = true, options = listOf(
                AcpAskUserQuestionOption("Blue", ""), AcpAskUserQuestionOption("Green", ""),
            )),
            AcpAskUserQuestion("secret", "", "Enter a secret", isSecret = true),
        )
        model.askUser.state.value = AcpAskUserState.Pending(
            askId = 7, questions = questions, answers = emptyMap(), revision = 0,
            submission = AcpAskUserSubmission.Editing, canSubmit = false,
        )
        model.history.display(
            AcpHistoryItem.User(1, fixtureTime, "Show a palette", 0),
            AcpHistoryItem.Assistant(2, fixtureTime, "Here are the options", null),
        )
        runSettingsRootTest {
            state.size.value = Terminal.Size(100, 42)
            val history = LazyListState()
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers { MosaicAcpSession(model, history, 100, 42, NewLineKey.ShiftEnter) {} }
            }
            for (text in listOf("User", "Assistant", "Choose colors", "12t/100t(12%)", "Unsent composer draft",
                "Queued (1)", "Previously queued prompt", "[Submit answer]", "[Submit]",
                "Environment offline · you can still answer", "The session resumes when the environment reconnects.")) {
                assertTrue(text in snapshot, snapshot)
            }
            assertFalse("[Answer]" in snapshot, snapshot)
            assertFalse("read only" in snapshot, snapshot)
            clickText(snapshot, "[○ Blue]")
            clickText(awaitRootText("[○ Green]"), "[○ Green]")
            clickText(awaitRootText("[○ Other]"), "[○ Other]")
            awaitRootText("[● Other]")
            repeat(2) { withTimeoutOrNull(50) { awaitSnapshot() } }
            for (char in "Teal") sendKeyEvent(KeyboardEvent(codepoint = char.code))
            val withOther = awaitRootText("Teal")
            val secretRow = withOther.lines().indexOfFirst { "Enter a secret" in it } + 1
            sendMouseEvent(MouseEvent(2, secretRow, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(2, secretRow, MouseEvent.Type.Release))
            for (char in "private") sendKeyEvent(KeyboardEvent(codepoint = char.code))
            val masked = awaitRootText("*******")
            assertFalse("private" in masked, masked)
            val rendered = assertIs<AcpAskUserState.Pending>(model.askUser.state.value)
            clickText(masked, "[Submit answer]")
            assertEquals(listOf(7 to rendered.revision), model.askUser.submissions)
            assertEquals(AcpAskUserDraftAnswer(setOf("Blue", "Green"), "Teal"), rendered.answers["color"])
            assertEquals("private", rendered.answers["secret"]?.otherText)
            val failed = awaitRootText("Try again")
            assertTrue("Teal" in failed && "*******" in failed && "Unsent composer draft" in failed, failed)
            assertTrue(model.composer.submissions.isEmpty())

            val running = AcpSessionStateValue.Running("turn", AcpRunningPhase.Streaming)
            model.state.value = model.state.value.copy(session = acpSummary(running))
            model.composer.update("Unsent composer draft")
            model.history.activeTurnDuration.value = 11.seconds
            awaitRootText("Worked for 11s")
            clickText(awaitRootText("[Stop]"), "[Stop]")
            assertEquals(1, model.stops)
            clickText(awaitRootText("[Submit]"), "[Submit]")
            assertEquals(listOf("Unsent composer draft"), model.composer.submissions)
            clickText(awaitRootText("[Model: Fast]"), "[Model: Fast]")
            awaitRootText("Careful")
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitRootText("[Model: Careful]")
            assertEquals(listOf("model" to "careful"), model.configs)

            model.askUser.state.value = AcpAskUserState.Idle
            model.state.value = model.state.value.copy(session = acpSummary(AcpSessionStateValue.Detached(), online = false))
            val offline = awaitRootText("Environment offline · read only").lines()
            val row = offline.indexOfFirst { "[Submit]" in it }
            val col = offline[row].indexOf("[Submit]") + 1
            sendMouseEvent(MouseEvent(col, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(col, row, MouseEvent.Type.Release))
            draw()
            assertEquals(1, model.composer.submissions.size)
        }
    }

    test("ACP Work Group stays lazy and expands reasoning and tool details independently") {
        val model = RecordingAcpTab(acpSummary())
        val action = AcpToolAction(
            3, "Read files", "completed", toolName = "read_file", kind = "read",
            inputSummary = "src/Main.kt", detailJson = """{"output":"Workspace index"}""", elapsedLabel = "+1.2s",
        )
        val group = RecordingAcpWorkGroup(2, listOf(
            AcpToolItem(3, fixtureTime, action), RecordingAcpReasoning(2, "Check the source"),
        ))
        val answered = AcpAskUserEntry(2, AcpAskUserArgs(listOf(
            AcpAskUserQuestion("credential", "", "Credentials", isSecret = true),
        )), AcpAskUserAnswer(mapOf("credential" to AcpAskUserQuestionAnswer(listOf("hidden credential")))),
            AcpAskUserSource.KodexAsk, fixtureTime)
        model.history.display(
            AcpHistoryItem.User(0, fixtureTime, "Inspect the project", 0),
            RecordingAcpReasoning(1, ""),
            group,
            AcpHistoryItem.Plan(4, fixtureTime, listOf(
                AcpPlanEntry("Read the source", "completed"),
                AcpPlanEntry("Review tests", "in_progress"),
                AcpPlanEntry("Run checks", "pending"),
            )),
            AcpHistoryItem.AskUser(5, fixtureTime, answered),
            AcpHistoryItem.Assistant(6, fixtureTime, "Done", 92.seconds),
            AcpHistoryItem.Assistant(7, fixtureTime, "Follow-up message", null),
            AcpHistoryItem.TurnDivider(8, fixtureTime, "cancelled", null),
        )
        runSettingsRootTest {
            state.size.value = Terminal.Size(100, 30)
            val history = LazyListState()
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers { MosaicAcpSession(model, history, 100, 30, NewLineKey.ShiftEnter) {} }
            }
            val toolLabel = "✓ Read files · read · src/Main.kt"
            for (text in listOf("Worked for 1m 32s", "Cancelled", "[✓] Read the source", "[→] Review tests",
                "[ ] Run checks", "Credentials", "▸ Take 2 actions")) {
                assertTrue(text in snapshot, snapshot)
            }
            assertTrue(snapshot.lines().count { it.trim() == "Assistant" } == 1, snapshot)
            assertTrue(snapshot.lines().any { it.trim() == "Think" }, snapshot)
            assertFalse("hidden credential" in snapshot, snapshot)
            assertFalse("Check the source" in snapshot, snapshot)
            assertFalse(toolLabel in snapshot, snapshot)
            assertEquals(0, group.loads)
            clickText(snapshot, "▸ Take 2 actions")
            assertEquals(1, group.loads)
            val expanded = awaitRootText(toolLabel)
            val line = expanded.lineSequence().first { toolLabel in it }
            assertTrue(line.endsWith("+1.2s") && line.indexOf("+1.2s") > line.indexOf(toolLabel) + toolLabel.length, expanded)
            assertFalse("Workspace index" in expanded, expanded)
            clickText(expanded, "▸ Think")
            val thoughtExpanded = awaitRootText("Check the source")
            clickText(thoughtExpanded, toolLabel)
            assertTrue("Check the source" in awaitRootText("""{"output":"Workspace index"}"""))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            assertFalse("Workspace index" in awaitRootText("▸ $toolLabel"))
            clickText(awaitRootText("▾ Take 2 actions"), "▾ Take 2 actions")
            assertIs<AcpWorkGroupState.Collapsed>(group.state.value)
            assertFalse("Check the source" in awaitRootText("▸ Take 2 actions"))
        }
    }

    test("history reports viewport and only real scroll suspends follow; latest effect commits after layout") {
        val model = RecordingAcpTab(acpSummary(AcpSessionStateValue.Running("turn", AcpRunningPhase.Streaming)))
        val newestFirst = (319 downTo 0).map { i -> AcpHistoryItem.User(i, fixtureTime, "MESSAGE_$i", 0) }
        val accessed = mutableSetOf<Int>()
        val tail = newestFirst.take(192)
        model.history.window.value = TestAcpHistoryWindow(tail, hasOlder = true, onAccess = { accessed += it })
        runSettingsRootTest {
            state.size.value = Terminal.Size(90, 26)
            val list = LazyListState()
            setContentAndSnapshot {
                WithMosaicComponentRenderers { MosaicAcpSession(model, list, 90, 26, NewLineKey.ShiftEnter) {} }
            }
            val latest = awaitRootText("MESSAGE_319")
            assertTrue(model.history.followsLatest.value)
            assertTrue(accessed.isNotEmpty() && accessed.size < 192)
            clickText(latest, "MESSAGE_315")
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.PageUp))
            awaitRootText("[Jump to latest]")
            assertFalse(model.history.followsLatest.value)
            assertTrue(list.canScrollForward)
            withTimeoutOrNull(50) { awaitSnapshot() } // The paged-in row takes focus after its measure.
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.PageDown))
            repeat(3) { if (!model.history.followsLatest.value) withTimeoutOrNull(50) { awaitSnapshot() } }
            if (!model.history.followsLatest.value) {
                sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.PageDown))
            }
            awaitRootText("MESSAGE_319")
            assertTrue(model.history.followsLatest.value, "A real return to the latest row restores follow.")

            repeat(3) { sendMouseEvent(MouseEvent(2, 2, MouseEvent.Type.Press, MouseEvent.Button.WheelUp)) }
            val browsing = awaitRootText("[Jump to latest]")
            val topLine = browsing.lines().first { "MESSAGE_" in it }.trim()
            val readingRow = browsing.lines().indexOfFirst { topLine in it }
            assertTrue(model.history.visible.any { it.commitIndex in 128..319 })
            assertTrue(model.history.visible.size < 192)

            model.history.window.value = TestAcpHistoryWindow(newestFirst.take(256), hasOlder = true, hasNewer = true)
            withTimeout(5_000) {
                while (list.layoutInfo.totalItemsCount != 256) withTimeoutOrNull(50) { awaitSnapshot() }
            }
            val afterAppend = draw().render(AnsiLevel.NONE, supportsKittyUnderlines = false)
            assertEquals(readingRow, afterAppend.lines().indexOfFirst { topLine in it }, afterAppend)
            assertFalse(model.history.followsLatest.value)

            val appended = AcpHistoryItem.Assistant(320, fixtureTime, "NEWEST_MESSAGE", null)
            model.history.onLatest = {
                model.history.window.value = TestAcpHistoryWindow(listOf(appended) + tail.dropLast(1), hasOlder = true)
            }
            clickText(afterAppend, "[Jump to latest]")
            val returned = awaitRootText("NEWEST_MESSAGE")
            withTimeout(5_000) {
                while (model.history.acknowledged.isEmpty()) withTimeoutOrNull(50) { awaitSnapshot() }
            }
            assertFalse("[Jump to latest]" in returned, returned)
            assertSame(AcpHistoryScrollTarget.Latest, model.history.acknowledged.single().target)
            assertNull(model.history.pendingScrollEffect.value)
        }
    }

    test("selected ACP History Index previews and clicks an unloaded early anchor without exposing built-in terminals") {
        withSettingsApplication { app ->
            val tab = RecordingAcpTab(acpSummary())
            val newest = (319 downTo 128).map { AcpHistoryItem.User(it, fixtureTime, "LATEST_$it", 0) }
            tab.history.window.value = TestAcpHistoryWindow(newest, hasOlder = true)
            val first = AcpHistoryItem.User(0, fixtureTime, "First committed prompt", 0)
            tab.historyIndex.window.value = AcpHistoryIndexWindow(listOf(
                AcpHistoryIndexEntry(0, AcpCommitType.UserMessage, "Early anchor", "Full early prompt preview", fixtureTime),
                AcpHistoryIndexEntry(319, AcpCommitType.UserMessage, "Recent anchor", "Full recent prompt preview", fixtureTime),
            ))
            val navigated = mutableListOf<Int>()
            tab.history.onNavigate = { index ->
                navigated += index
                assertEquals(0, index)
                val older = (127 downTo 1).map { AcpHistoryItem.User(it, fixtureTime, "OLDER_$it", 0) }
                tab.history.window.value = TestAcpHistoryWindow(older + first, hasNewer = true)
                tab.history.followsLatest.value = false
                tab.history.pendingScrollEffect.value = AcpHistoryScrollEffect(AcpHistoryScrollTarget.Item(first))
            }
            tab.historyIndex.onCheckout = tab.history::requestScrollToCommitIndex
            val root = object : ApplicationViewModel by app.viewModel {
                override val navigation = MutableStateFlow(app.viewModel.navigation.value.copy(
                    tabs = listOf(ApplicationTab.AcpSession(tab)),
                    selection = ApplicationTabSelection.SelectedTab(0),
                ))
            }
            runSettingsRootTest {
                state.size.value = Terminal.Size(120, 40)
                val rendered = setContentAndSnapshot {
                    SessionTreeCliScreen(root, MutableStateFlow(NewLineKey.ShiftEnter), app.sidebarSettings)
                }
                assertFalse(first.text in rendered, rendered)
                clickText(rendered, "[History]")
                val index = awaitRootText("User: Early anchor")
                val row = index.lines().indexOfFirst { "User: Early anchor" in it }
                val column = index.lines()[row].indexOf("User: Early anchor") + 1
                sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Motion))
                val preview = awaitRootText("Full early prompt preview")
                assertTrue("Index: 0" in preview && "History Index" in preview, preview)
                assertTrue(0 in tab.historyIndex.visible)
                clickText(preview, "User: Early anchor")
                val checkedOut = awaitRootText(first.text)
                assertTrue("[Jump to latest]" in checkedOut, checkedOut)
                withTimeout(5_000) {
                    while (tab.history.acknowledged.isEmpty()) withTimeoutOrNull(50) { awaitSnapshot() }
                }
                assertEquals(listOf(0), navigated)
                assertSame(first, assertIs<AcpHistoryScrollTarget.Item>(tab.history.acknowledged.single().target).item)
                assertTrue(tab.history.visible.any { it === first })
                clickText(checkedOut, "[Terminal]")
                awaitRootText("No built-in ACP terminals")
            }
        }
    }

    test("catalog delete calls the captured ID only after confirming") {
        val summary = acpSummary()
        val catalog = RecordingAcpCatalog(summary)
        runSettingsRootTest {
            state.size.value = Terminal.Size(80, 22)
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Box(Modifier.width(40).height(20)) { MosaicAcpCatalog(catalog, null, 40) }
                }
            }
            val rowLabel = "[ACP demo"
            for (text in listOf("▾ ● sandbox", " ▾ workspace", rowLabel)) assertTrue(text in snapshot, snapshot)
            val groupLine = snapshot.lines().indexOfFirst { "▾ ● sandbox" in it }
            val options = snapshot.lines()[groupLine].indexOf("[…]")
            assertTrue(options >= 0, snapshot)
            sendMouseEvent(MouseEvent(options + 1, groupLine, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(options + 1, groupLine, MouseEvent.Type.Release))
            clickText(awaitRootText("[ ] Show archived"), "[ ] Show archived")
            assertEquals(listOf("client:${summary.clientConfigId}"), catalog.archiveToggles)
            suspend fun openEntryMenu(snapshot: String) {
                val lines = snapshot.lines()
                val row = lines.indexOfFirst { rowLabel in it }
                assertTrue(row >= 0, snapshot)
                val column = lines[row].indexOf(rowLabel) + 1
                sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Press, MouseEvent.Button.Right))
                sendMouseEvent(MouseEvent(column, row, MouseEvent.Type.Release))
            }
            openEntryMenu(snapshot)
            clickText(awaitRootText("Delete"), "Delete")
            clickText(awaitRootText("Delete ACP session"), "[Cancel]")
            assertTrue(catalog.deleted.isEmpty())
            openEntryMenu(awaitRootText(rowLabel))
            clickText(awaitRootText("Delete"), "Delete")
            clickText(awaitRootText("Delete ACP session"), "[Delete]")
            assertEquals(listOf(summary.sessionId), catalog.deleted)
        }
    }
}

private fun acpSummary(
    sessionState: AcpSessionStateValue = AcpSessionStateValue.Idle, online: Boolean = true,
) = AcpSessionSummary(
    AcpSessionId(1), "cfg-sandbox", "sandbox", "sandbox", "/workspace", "ACP demo", online = online, state = sessionState,
    usage = AcpContextUsage(12, 100), createdAt = Instant.fromEpochMilliseconds(0), updatedAt = Instant.fromEpochMilliseconds(0),
    configOptions = listOf(AcpConfigOption(
        "model", "Model", currentValue = "fast", options = listOf(AcpConfigChoice("fast", "Fast"), AcpConfigChoice("careful", "Careful")),
    )),
)

private class RecordingAcpTab(summary: AcpSessionSummary) : AcpSessionTabViewModel {
    override val sessionId = summary.sessionId
    override val state = MutableStateFlow(AcpSessionTabState(summary))
    override val history = RecordingAcpHistory()
    override val historyIndex = RecordingAcpIndex()
    override val askUser = RecordingAcpAsk()
    override val composer = RecordingAcpComposer { state.value.session?.online == true }
    val configs = mutableListOf<Pair<String, String>>()
    var stops = 0

    override fun stopSession() { stops++ }
    override fun setSessionConfig(configId: String, value: String) {
        configs += configId to value
        val session = requireNotNull(state.value.session)
        state.value = state.value.copy(session = session.copy(configOptions =
            session.configOptions.map { if (it.id == configId) it.copy(currentValue = value) else it },
        ))
    }
    override fun renameSession(title: String) = error("Unexpected rename")
    override fun setArchived(archived: Boolean) = error("Unexpected archive")
    override fun applySessionMetadata(updatedAt: Instant, title: String?, archived: Boolean?) {
        val session = checkNotNull(state.value.session)
        state.value = state.value.copy(session = session.copy(
            title = title ?: session.title, archived = archived ?: session.archived, updatedAt = updatedAt,
        ))
    }
    override fun close() = Unit
}

private class RecordingAcpComposer(private val online: () -> Boolean) : AcpComposerViewModel {
    override val state = MutableStateFlow(AcpComposerState())
    override val pendingInputs = MutableStateFlow<List<QueuedAcpPrompt>>(emptyList())
    val submissions = mutableListOf<String>()

    override fun update(text: String, cursorOffset: Int) {
        state.value = state.value.copy(
            text = text, cursorOffset = cursorOffset, revision = state.value.revision + 1,
            canSubmit = text.isNotBlank() && online(),
        )
    }
    override fun setImages(images: List<AcpPromptPart.Image>) = error("Unexpected image")
    override fun submit(expectedRevision: Long) {
        assertTrue(online())
        val draft = state.value
        assertEquals(draft.revision, expectedRevision)
        assertTrue(draft.canSubmit)
        submissions += draft.text
        update("", 0)
    }
}

private class RecordingAcpAsk : AcpAskUserViewModel {
    override val state = MutableStateFlow<AcpAskUserState>(AcpAskUserState.Idle)
    val submissions = mutableListOf<Pair<Int, Long>>()

    override fun selectOption(askId: Int, questionId: String, label: String) = update(askId, questionId) { answer ->
        answer.copy(selectedOptions = if (label in answer.selectedOptions) answer.selectedOptions - label else answer.selectedOptions + label)
    }
    override fun selectOther(askId: Int, questionId: String) = update(askId, questionId) {
        it.copy(otherText = if (it.otherText == null) "" else null)
    }
    override fun setOtherText(askId: Int, questionId: String, text: String) = update(askId, questionId) { it.copy(otherText = text) }

    override fun submit(askId: Int, expectedRevision: Long) {
        val pending = assertIs<AcpAskUserState.Pending>(state.value)
        assertEquals(pending.askId, askId)
        assertEquals(pending.revision, expectedRevision)
        assertTrue(pending.canSubmit)
        submissions += askId to expectedRevision
        state.value = pending.copy(submission = AcpAskUserSubmission.Failed("Try again"))
    }

    private fun update(askId: Int, questionId: String, transform: (AcpAskUserDraftAnswer) -> AcpAskUserDraftAnswer) {
        val pending = assertIs<AcpAskUserState.Pending>(state.value)
        assertEquals(pending.askId, askId)
        val answers = pending.answers + (questionId to transform(pending.answers[questionId] ?: AcpAskUserDraftAnswer()))
        state.value = pending.copy(
            answers = answers, revision = pending.revision + 1, submission = AcpAskUserSubmission.Editing,
            canSubmit = pending.questions.all { question ->
                answers[question.id]?.let { !it.otherText.isNullOrBlank() || it.selectedOptions.isNotEmpty() } == true
            },
        )
    }
}

private class RecordingAcpHistory : AcpHistoryViewModel {
    override val window = MutableStateFlow<AcpHistoryWindow>(TestAcpHistoryWindow(emptyList()))
    override val loadState = MutableStateFlow<AcpHistoryLoadState>(AcpHistoryLoadState.Ready)
    override val followsLatest = MutableStateFlow(true)
    override val pendingScrollEffect = MutableStateFlow<AcpHistoryScrollEffect?>(null)
    override val activeToolCalls = MutableStateFlow<List<AcpActiveToolCall>>(emptyList())
    override val liveThoughtText = MutableStateFlow("")
    override val liveMessageText = MutableStateFlow("")
    override val activeTurnDuration = MutableStateFlow<kotlin.time.Duration?>(null)
    var onNavigate: (Int) -> Unit = { error("Unexpected checkout of $it") }
    var onLatest: () -> Unit = {}
    var visible = emptyList<AcpHistoryItem>()
    val acknowledged = mutableListOf<AcpHistoryScrollEffect>()

    fun display(vararg items: AcpHistoryItem) { window.value = TestAcpHistoryWindow(items.asList().asReversed()) }

    override fun reportViewport(window: AcpHistoryWindow, visibleItems: List<AcpHistoryItem>) {
        if (window !== this.window.value) return
        visibleItems.forEach { item -> assertTrue((0 until window.size).any { window.peek(it) === item }) }
        visible = visibleItems
    }
    override fun setFollowsLatest(window: AcpHistoryWindow, followsLatest: Boolean) {
        if (window === this.window.value) this.followsLatest.value = followsLatest
    }
    override fun acknowledgeScrollEffect(effect: AcpHistoryScrollEffect) {
        assertSame(pendingScrollEffect.value, effect)
        acknowledged += effect
        pendingScrollEffect.value = null
    }
    override fun requestScrollToLatest() {
        onLatest()
        followsLatest.value = true
        pendingScrollEffect.value = AcpHistoryScrollEffect(AcpHistoryScrollTarget.Latest)
    }
    override fun requestScrollToCommitIndex(commitIndex: Int) { onNavigate(commitIndex) }
}

private class TestAcpHistoryWindow(
    private val items: List<AcpHistoryItem>,
    override val hasOlder: Boolean = false,
    override val hasNewer: Boolean = false,
    private val onAccess: (Int) -> Unit = {},
) : AcpHistoryWindow {
    override val size get() = items.size
    override fun peek(index: Int) = items.getOrNull(index)
    override fun get(index: Int): AcpHistoryItem? { onAccess(index); return peek(index) }
}

private class RecordingAcpIndex : AcpHistoryIndexViewModel {
    override val window = MutableStateFlow(AcpHistoryIndexWindow())
    override val loadState = MutableStateFlow<AcpHistoryLoadState>(AcpHistoryLoadState.Ready)
    val visible = mutableSetOf<Int>()
    var onCheckout: (Int) -> Unit = {}
    override fun onRowVisible(commitIndex: Int) { visible += commitIndex }
    override fun checkOut(commitIndex: Int) { onCheckout(commitIndex) }
}

private class RecordingAcpReasoning(override val commitIndex: Int, override val text: String) : AcpReasoningItem {
    override val createdAt = fixtureTime
    override val expanded = MutableStateFlow(false)
    override fun toggleExpanded() { if (text.isNotBlank()) expanded.value = !expanded.value }
}

private class RecordingAcpWorkGroup(override val commitIndex: Int, private val children: List<AcpWorkItem>) : AcpWorkGroupItem {
    override val lastCommitIndex = children.first().commitIndex
    override val createdAt = fixtureTime
    override val itemCount = children.size
    override val state = MutableStateFlow<AcpWorkGroupState>(AcpWorkGroupState.Collapsed(2.seconds))
    var loads = 0

    override fun toggleExpanded() {
        state.value = if (state.value is AcpWorkGroupState.Collapsed) {
            loads++
            AcpWorkGroupState.Expanded(2.seconds, children)
        } else AcpWorkGroupState.Collapsed(2.seconds)
    }
}

private class RecordingAcpCatalog(
    summary: AcpSessionSummary,
    private val onOpen: () -> Unit = {},
    private val onNew: () -> Unit = {},
) : AcpCatalogViewModel {
    override val state = MutableStateFlow(AcpCatalogState(
        listOf(AcpEnvironmentGroup(
            summary.clientConfigId, summary.environmentName, summary.online,
            listOf(AcpDirectoryGroup(summary.cwd, listOf(summary))), displayName = summary.clientName,
        )),
        loading = false,
    ))
    val deleted = mutableListOf<AcpSessionId>()
    val archiveToggles = mutableListOf<String>()
    override fun refresh() = Unit
    override fun toggleGroupArchived(groupId: String) { archiveToggles += groupId }
    override fun openSession(sessionId: AcpSessionId) = onOpen()
    override fun requestNewSession() = onNew()
    override fun requestNewSessionForClient(clientConfigId: String, cwd: String?) = onNew()
    override fun stopSession(sessionId: AcpSessionId) = error("Unexpected stop")
    override fun renameSession(sessionId: AcpSessionId, title: String) = error("Unexpected rename")
    override fun setArchived(sessionId: AcpSessionId, archived: Boolean) = error("Unexpected archive")
    override fun deleteSession(sessionId: AcpSessionId) { deleted += sessionId }
    override fun close() = Unit
}

private val fixtureTime = Instant.fromEpochMilliseconds(0)

private fun acpEnvironment(id: String, status: EnvironmentStatus) =
    EnvironmentDescriptor(EnvironmentId(id), id, OsPlatform.Linux, id, EnvironmentCapabilities(), status)

private fun acpTuiPicker(scope: CoroutineScope, path: String, host: String) =
    createDirectoryPickerViewModel(path, object : DirectoryPickerDependencies {
        override val browser = object : DirectoryPickerBrowser {
            override suspend fun load(directory: String): DirectoryPickerLoadResult {
                val resolved = if (directory == "~") "/$host/home" else directory
                val children = if (resolved == "/remote/home") mapOf("$resolved/picked" to "picked") else emptyMap()
                return DirectoryPickerLoadResult.Success(DirectoryPickerListing(resolved, children.keys.toList(), null, children))
            }
            override suspend fun validate(directory: String) = DirectoryPickerValidationResult.Success(directory)
        }
    }, scope, environmentId = host)

private fun acpClient(id: String, name: String, online: Boolean = true) = AcpClientConfig(
    id, name, "sandbox", "sandbox", "agy", online = online, updatedAt = fixtureTime,
)

private data class RecordedSpawn(val clientId: String, val cwd: String, val overrides: Map<String, String>, val prompt: String)

private class RecordingAcpBusiness(profiles: List<AcpClientConfig>) : AcpBusiness {
    override fun streamCatalogNonce() = MutableStateFlow(0L)
    override fun followText(textKey: String): Nothing = error("Unexpected live text")
    override suspend fun countCommitsIn(sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>): Nothing =
        error("Unexpected commit count")
    override suspend fun queryCommits(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>, direction: AcpCommitDirection, limit: Int,
    ): Nothing = error("Unexpected commit query")
    override suspend fun createAcpAskUser(sessionId: AcpSessionId, args: AcpAskUserArgs, waitForAnswer: Boolean): Nothing =
        error("Unexpected ask creation")
    override suspend fun submitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int, answers: AcpAskUserAnswer): Nothing =
        error("Unexpected answer")
    override suspend fun awaitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int): Nothing = error("Unexpected ask wait")
    override suspend fun getSubmitReceipt(sessionId: AcpSessionId, commandId: String): Nothing = error("Unexpected submit receipt lookup")
    override suspend fun getLatestHandoff(sessionId: AcpSessionId): Nothing = error("Unexpected handoff lookup")
    override suspend fun keepSessionAlive(sessionId: AcpSessionId): Nothing = error("Unexpected keep-alive")

    private val clients = profiles.associateBy { it.id }.toMutableMap()
    val probes = mutableListOf<String>()
    val deleted = mutableListOf<String>()
    val spawns = mutableListOf<RecordedSpawn>()
    var beforeProbe: suspend (String) -> Unit = {}

    override suspend fun listClientConfigs() = clients.values.toList()
    override suspend fun upsertClientConfig(
        id: String?, name: String, environmentId: String, command: String, args: List<String>, defaults: Map<String, String>,
    ): AcpClientConfig {
        val saved = id?.let(clients::getValue)
        return AcpClientConfig(
            id ?: "added", name, environmentId, environmentId, command, args, defaults,
            cachedConfigOptions = saved?.cachedConfigOptions.orEmpty(), online = true, updatedAt = fixtureTime,
        ).also { clients[it.id] = it }
    }
    override suspend fun probeClientConfigOptions(id: String, cwd: String?): AcpClientConfig {
        probes += id
        beforeProbe(id)
        val options = acpSummary().configOptions + listOf(
            AcpConfigOption("thought_level", "Thinking Level", currentValue = "low",
                options = listOf(AcpConfigChoice("low", "Low"), AcpConfigChoice("high", "High"))),
            AcpConfigOption("mode", "Mode", currentValue = "plan",
                options = listOf(AcpConfigChoice("plan", "Plan"), AcpConfigChoice("execute", "Execute"))),
        )
        return clients.getValue(id).copy(cachedConfigOptions = options).also { clients[id] = it }
    }
    override suspend fun deleteClientConfig(id: String): Boolean {
        deleted += id
        return clients.remove(id) != null
    }
    override suspend fun spawnSession(
        clientConfigId: String, cwd: String, configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?,
    ): AcpSessionSummary {
        val client = clients.getValue(clientConfigId)
        spawns += RecordedSpawn(clientConfigId, cwd, configOverrides, assertIs<AcpPromptPart.Text>(initialParts?.single()).text)
        return acpSummary().copy(clientConfigId = client.id, clientName = client.name, environmentName = client.environmentName, cwd = cwd)
    }
    override suspend fun listEnvironments(): List<AcpEnvironmentSummary> = error("Unexpected environment listing")
    override suspend fun listSessions(environmentName: String?, includeArchived: Boolean) = error("Unexpected session listing")
    override suspend fun getSession(sessionId: AcpSessionId) = error("Unexpected session lookup")
    override suspend fun readEvents(sessionId: AcpSessionId, afterSeq: Int?, beforeSeq: Int?, limit: Int, view: AcpReadView) =
        error("Unexpected history lookup")
    override fun streamSession(sessionId: AcpSessionId) = error("Unexpected stream")
    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>, commandId: String): AcpSubmitReceipt =
        error("Unexpected prompt")
    override suspend fun stopSession(sessionId: AcpSessionId) = error("Unexpected stop")
    override suspend fun setSessionConfig(sessionId: AcpSessionId, configId: String, value: String) = error("Unexpected config")
    override suspend fun renameSession(sessionId: AcpSessionId, title: String) = error("Unexpected rename")
    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean) = error("Unexpected archive")
    override suspend fun deleteSession(sessionId: AcpSessionId) = error("Unexpected deletion")
    override suspend fun queryAcpSql(sql: String) = error("Unexpected SQL")
    override suspend fun getAcpSqlSchema() = error("Unexpected SQL schema")
}
