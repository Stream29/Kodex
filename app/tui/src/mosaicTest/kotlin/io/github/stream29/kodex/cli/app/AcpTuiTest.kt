package io.github.stream29.kodex.cli.app

import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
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
import kotlin.test.*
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
                scope, business, resolveDefaultDirectory = { null }, onCreated = {},
                resolveClientDefaultDirectory = { "/workspace" },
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
                acp.setDraftText("Unsent ACP draft")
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

    test("session renders history, answers the displayed question, and exposes live Stop and config controls") {
        val question = AcpSessionStateValue.AwaitingAnswer(listOf(AcpQuestion("Choose a color", listOf("Blue", "Green"))))
        val model = RecordingAcpTab(acpSummary(question))
        model.state.value = model.state.value.copy(timeline = listOf(
            AcpTimelineItem.User(1, "Show a palette", 0),
            AcpTimelineItem.Thought(2, "Thinking about colors"),
            AcpTimelineItem.Assistant(3, "Here are the options"),
            AcpTimelineItem.ToolGroup(4, listOf(AcpToolAction(4, "Ask a question", "pending"))),
        ))
        runSettingsRootTest {
            state.size.value = Terminal.Size(100, 30)
            val history = LazyListState()
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers { MosaicAcpSession(model, history, 100, 30, NewLineKey.ShiftEnter) {} }
            }
            for (text in listOf("User", "Assistant", "• Think", "Take 1 action", "Ask a question", "Choose a color", "12/100 tokens")) {
                assertTrue(text in snapshot, snapshot)
            }
            clickText(awaitRootText("[Blue]"), "[Blue]")
            clickText(awaitRootText("> Blue"), "[Answer]")
            val (answer, revision, expectedQuestion) = model.submissions.single()
            assertEquals("Blue", answer)
            assertEquals(1L, revision)
            assertEquals(question, expectedQuestion)

            val running = AcpSessionStateValue.Running("turn", AcpRunningPhase.Streaming)
            model.state.value = model.state.value.copy(session = acpSummary(running))
            clickText(awaitRootText("[Stop]"), "[Stop]")
            assertEquals(1, model.stops)
            clickText(awaitRootText("[Model: Fast]"), "[Model: Fast]")
            awaitRootText("Careful")
            sendKeyEvent(KeyboardEvent(codepoint = KeyboardEvent.Down))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            awaitRootText("[Model: Careful]")
            assertEquals(listOf("model" to "careful"), model.configs)

            model.state.value = model.state.value.copy(session = acpSummary(AcpSessionStateValue.Detached(), online = false))
            val offline = awaitRootText("Environment offline").lines()
            val row = offline.indexOfFirst { "[Submit]" in it }
            val col = offline[row].indexOf("[Submit]") + 1
            sendMouseEvent(MouseEvent(col, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
            sendMouseEvent(MouseEvent(col, row, MouseEvent.Type.Release))
            draw()
            assertEquals(1, model.submissions.size)
        }
    }

    test("ACP history right-aligns elapsed labels and expands the latest tool group's action details") {
        val model = RecordingAcpTab(acpSummary())
        val action = AcpToolAction(
            3, "Read files", "completed", toolName = "read_file", kind = "read",
            inputSummary = "src/Main.kt", detailJson = """{"output":"Workspace index"}""", elapsedLabel = "+1.2s",
        )
        model.state.value = model.state.value.copy(timeline = listOf(
            AcpTimelineItem.User(0, "Inspect the project", 0, elapsedLabel = "+4h 13m 55s"),
            AcpTimelineItem.ToolGroup(1, listOf(AcpToolAction(1, "Old action", "failed"))),
            AcpTimelineItem.Thought(2, "Check the source", elapsedLabel = "+6.4s"),
            AcpTimelineItem.ToolGroup(3, listOf(action)),
            AcpTimelineItem.Plan(4, listOf(
                AcpPlanEntry("Read the source", "completed"),
                AcpPlanEntry("Review tests", "in_progress"),
                AcpPlanEntry("Run checks", "pending"),
            ), elapsedLabel = "+420ms"),
            AcpTimelineItem.Assistant(5, "Done", elapsedLabel = "+10.1s"),
            AcpTimelineItem.TurnDivider(6, "Worked for 1m 32s", "end_turn"),
        ))
        runSettingsRootTest {
            state.size.value = Terminal.Size(100, 30)
            val history = LazyListState()
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers { MosaicAcpSession(model, history, 100, 30, NewLineKey.ShiftEnter) {} }
            }
            val toolLabel = "✓ Read files · read · src/Main.kt"
            for ((title, elapsed) in listOf("User" to "+4h 13m 55s", "• Think" to "+6.4s",
                "Plan" to "+420ms", "Assistant" to "+10.1s", toolLabel to "+1.2s")) {
                val line = snapshot.lineSequence().first { title in it }
                assertTrue(line.endsWith(elapsed), snapshot)
                assertTrue(line.indexOf(elapsed) > line.indexOf(title) + title.length, snapshot)
            }
            for (text in listOf("Worked for 1m 32s", "────", "[✓] Read the source", "[→] Review tests", "[ ] Run checks")) {
                assertTrue(text in snapshot, snapshot)
            }
            assertFalse("Old action" in snapshot, snapshot)
            assertFalse("Check the source" in snapshot, snapshot)
            assertFalse("Workspace index" in snapshot, snapshot)
            clickText(snapshot, "• Think")
            val thoughtExpanded = awaitRootText("Check the source")
            clickText(thoughtExpanded, toolLabel)
            assertTrue("Check the source" in awaitRootText("""{"output":"Workspace index"}"""))
            sendKeyEvent(KeyboardEvent(codepoint = 13))
            assertFalse("Workspace index" in awaitRootText("▸ $toolLabel"))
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
            assertEquals(listOf("env:sandbox"), catalog.archiveToggles)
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
    AcpSessionId(1), AcpProvider.Agy, "sandbox", "/workspace", "ACP demo", online = online, state = sessionState,
    usage = AcpContextUsage(12, 100), createdAt = Instant.fromEpochMilliseconds(0), updatedAt = Instant.fromEpochMilliseconds(0),
    configOptions = listOf(AcpConfigOption(
        "model", "Model", currentValue = "fast", options = listOf(AcpConfigChoice("fast", "Fast"), AcpConfigChoice("careful", "Careful")),
    )),
)

private class RecordingAcpTab(summary: AcpSessionSummary) : AcpSessionTabViewModel {
    override val sessionId = summary.sessionId
    override val state = MutableStateFlow(AcpSessionTabState(summary))
    val submissions = mutableListOf<Triple<String, Long, AcpSessionStateValue.AwaitingAnswer?>>()
    val configs = mutableListOf<Pair<String, String>>()
    var stops = 0

    override fun setDraftText(text: String) {
        val draft = state.value.draft
        state.value = state.value.copy(draft = draft.copy(text = text, revision = draft.revision + 1))
    }
    override fun setDraftImages(images: List<AcpPromptPart.Image>) = error("Unexpected image")
    override fun submitPrompt(expectedRevision: Long, expectedQuestion: AcpSessionStateValue.AwaitingAnswer?) {
        submissions += Triple(state.value.draft.text, expectedRevision, expectedQuestion)
    }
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

private class RecordingAcpCatalog(
    summary: AcpSessionSummary,
    private val onOpen: () -> Unit = {},
    private val onNew: () -> Unit = {},
) : AcpCatalogViewModel {
    override val state = MutableStateFlow(AcpCatalogState(
        listOf(AcpEnvironmentGroup(summary.environmentName, true, listOf(AcpDirectoryGroup(summary.cwd, listOf(summary))))),
        loading = false,
    ))
    val deleted = mutableListOf<AcpSessionId>()
    val archiveToggles = mutableListOf<String>()
    override fun refresh() = Unit
    override fun toggleGroupArchived(groupId: String) { archiveToggles += groupId }
    override fun openSession(sessionId: AcpSessionId) = onOpen()
    override fun requestNewSession() = onNew()
    override fun requestNewSessionInDirectory(environmentName: String, cwd: String) = onNew()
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

private data class RecordedSpawn(val clientId: String?, val cwd: String, val overrides: Map<String, String>, val prompt: String)

private class RecordingAcpBusiness(profiles: List<AcpClientConfig>) : AcpBusiness {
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
        environmentName: String?, provider: AcpProvider, cwd: String, configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?, clientConfigId: String?,
    ): AcpSessionSummary {
        assertNull(environmentName)
        spawns += RecordedSpawn(clientConfigId, cwd, configOverrides, assertIs<AcpPromptPart.Text>(initialParts?.single()).text)
        return acpSummary()
    }
    override suspend fun listEnvironments() = emptyList<AcpEnvironmentSummary>() // Profiles can target daemons without agy on PATH.
    override suspend fun listConfigs() = error("Unexpected legacy config listing")
    override suspend fun upsertConfig(provider: AcpProvider, defaults: Map<String, String>) = error("Unexpected legacy config")
    override suspend fun listSessions(environmentName: String?, includeArchived: Boolean) = error("Unexpected session listing")
    override suspend fun spawnSession(
        environmentName: String?, provider: AcpProvider, cwd: String, configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?,
    ) = error("Unexpected legacy spawn")
    override suspend fun getSession(sessionId: AcpSessionId) = error("Unexpected session lookup")
    override suspend fun readEvents(sessionId: AcpSessionId, afterSeq: Int?, beforeSeq: Int?, limit: Int, view: AcpReadView) =
        error("Unexpected history lookup")
    override fun streamSession(sessionId: AcpSessionId, afterSeq: Int?) = error("Unexpected stream")
    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>) = error("Unexpected prompt")
    override suspend fun stopSession(sessionId: AcpSessionId) = error("Unexpected stop")
    override suspend fun setSessionConfig(sessionId: AcpSessionId, configId: String, value: String) = error("Unexpected config")
    override suspend fun renameSession(sessionId: AcpSessionId, title: String) = error("Unexpected rename")
    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean) = error("Unexpected archive")
    override suspend fun deleteSession(sessionId: AcpSessionId) = error("Unexpected deletion")
    override suspend fun queryAcpSql(sql: String) = error("Unexpected SQL")
    override suspend fun getAcpSqlSchema() = error("Unexpected SQL schema")
}
