package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.*
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.test.withRpcFrontend
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlin.test.*
import kotlin.time.Instant

val applicationAcpNavigationTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("ACP archive commits before closing; failures and superseded tab handles cannot close or mutate the replacement") {
        withAcpTabCommands { vm, acp ->
            val tab = assertNotNull(vm.openAcpSession(acp.existingId))
            tab.state.first { it.session != null }
            val catalog = assertNotNull(vm.acpCatalog)
            catalog.state.first { !it.loading }
            acp.beforeWrite = {
                assertSame(tab, assertIs<ApplicationTab.AcpSession>(vm.navigation.value.tabs.single()).tab)
                error("archive failed")
            }
            assertEquals("archive failed", assertFailsWith<IllegalStateException> { vm.closeAndArchiveAcpSession(tab) }.message)
            assertSame(tab, assertIs<ApplicationTab.AcpSession>(vm.navigation.value.tabs.single()).tab)
            assertFalse(tab.state.value.session!!.archived)
            acp.beforeWrite = {
                assertSame(tab, assertIs<ApplicationTab.AcpSession>(vm.navigation.value.tabs.single()).tab)
            }
            val readsBeforeArchive = acp.catalogReads.value
            assertTrue(vm.closeAndArchiveAcpSession(tab))
            assertTrue(vm.navigation.value.tabs.isEmpty())
            acp.streamCancelled.await()
            acp.catalogReads.first { it > readsBeforeArchive }
            catalog.state.first { it.groups.flatMap { g -> g.directories }.flatMap { d -> d.sessions }.isEmpty() }
            val replacement = assertNotNull(vm.openAcpSession(acp.existingId))
            replacement.state.first { it.session?.archived == true }
            assertFalse(vm.closeAndArchiveAcpSession(tab))
            assertFalse(vm.unarchiveAcpSession(tab))
            assertNull(vm.openRenameAcpSessionPopup(tab))
            assertNull(vm.openDeleteAcpSessionPopup(tab))
            assertEquals(listOf("archive:true"), acp.writes)
            acp.beforeWrite = {}
            assertTrue(vm.unarchiveAcpSession(replacement))
            assertFalse(replacement.state.value.session!!.archived)
            assertSame(replacement, assertIs<ApplicationTab.AcpSession>(vm.navigation.value.selectedApplicationTab).tab)
            catalog.state.first { state ->
                state.groups.flatMap { it.directories }.flatMap { it.sessions }.any { !it.archived }
            }
            assertEquals(listOf("archive:true", "archive:false"), acp.writes)
            assertEquals(0, acp.stopCalls)
        }
    }

    test("ACP Rename surfaces failures, updates tab and catalog synchronously with the command, and expires on tab closure") {
        withAcpTabCommands { vm, acp ->
            val catalog = assertNotNull(vm.acpCatalog)
            catalog.state.first { !it.loading }
            val tab = assertNotNull(vm.openAcpSession(acp.existingId))
            tab.state.first { it.session != null }
            val popup = assertNotNull(vm.openRenameAcpSessionPopup(tab))
            assertNull(popup.viewModel.target)
            popup.viewModel.updateDraftName("  Renamed ACP  ")
            acp.beforeWrite = { error("rename failed") }
            assertEquals("rename failed", assertFailsWith<IllegalStateException> { popup.viewModel.rename() }.message)
            assertSame(popup, vm.popup.value)
            assertTrue(popup.viewModel.isActive)
            assertEquals("ACP", tab.state.value.session!!.title)

            acp.beforeWrite = {}
            popup.viewModel.rename()
            assertEquals("Renamed ACP", tab.state.value.session!!.title)
            catalog.state.first { it.groups.flatMap { g -> g.directories }.flatMap { d -> d.sessions }.any { it.title == "Renamed ACP" } }
            assertTrue(vm.dismissPopup(popup))
            val replacement = assertNotNull(vm.openRenameAcpSessionPopup(tab))
            assertTrue(vm.closeAcpTab(tab))
            assertSame(ApplicationPopupState.Closed, vm.popup.value)
            assertFalse(replacement.viewModel.isActive)
            assertFailsWith<IllegalStateException> { replacement.viewModel.rename() }
            assertEquals(listOf("rename:Renamed ACP"), acp.writes)
        }
    }

    test("ACP Delete checks Running on open and confirm, closes only its owner, and refreshes the catalog after success") {
        withAcpTabCommands { vm, acp ->
            val catalog = assertNotNull(vm.acpCatalog)
            catalog.state.first { !it.loading }
            val tab = assertNotNull(vm.openAcpSession(acp.existingId))
            tab.state.first { it.session != null }
            val retired = assertNotNull(vm.openDeleteAcpSessionPopup(tab))
            assertTrue(vm.closeAcpTab(tab))
            assertFalse(retired.viewModel.isActive)
            assertSame(ApplicationPopupState.Closed, vm.popup.value)

            val reopened = assertNotNull(vm.openAcpSession(acp.existingId))
            acp.runtime.value = AcpSessionStateValue.Running("turn", AcpRunningPhase.Started)
            reopened.state.first { it.session?.state is AcpSessionStateValue.Running }
            assertNull(vm.openDeleteAcpSessionPopup(reopened))
            assertFailsWith<IllegalStateException> { retired.viewModel.delete() }
            acp.runtime.value = AcpSessionStateValue.Idle
            reopened.state.first { it.session?.state == AcpSessionStateValue.Idle }
            val popup = assertNotNull(vm.openDeleteAcpSessionPopup(reopened))
            assertEquals(acp.existingId, popup.viewModel.sessionId)
            acp.runtime.value = AcpSessionStateValue.Running("turn2", AcpRunningPhase.Started)
            reopened.state.first { it.session?.state is AcpSessionStateValue.Running }
            assertFalse(popup.viewModel.delete())
            assertSame(popup, vm.popup.value)
            assertTrue(acp.writes.isEmpty())
            acp.runtime.value = AcpSessionStateValue.Idle
            reopened.state.first { it.session?.state == AcpSessionStateValue.Idle }
            assertTrue(popup.viewModel.delete())
            assertFalse(popup.viewModel.isActive)
            assertSame(ApplicationPopupState.Closed, vm.popup.value)
            assertTrue(vm.navigation.value.tabs.isEmpty())
            catalog.state.first { it.groups.all { group -> group.directories.all { dir -> dir.sessions.isEmpty() } } }
            assertEquals(listOf("delete"), acp.writes)
        }
    }

    test("mixed tabs share order but not IDs, and close only their exact local child") {
        withRpcFrontend {
            create("Earlier built-in session") // Built-in IDs start at zero; ACP IDs start at one.
            val rootAgentId = create("Built-in").rootAgentId
            val acpId = AcpSessionId(rootAgentId.value)
            val acp = NavigationAcpBusiness(acpId)
            val vm = createApplicationViewModel(
                sessions, drafts, { error("Unused Settings") }, { error("Unused Login") },
                { _, _ -> error("Unused picker") }, NewSessionViewModelArguments(root.toString()), this,
                acpBusiness = acp,
            )
            try {
                val builtInTab = vm.openSession(rootAgentId)
                val acpTab = assertNotNull(vm.openAcpSession(acpId))
                acp.streamStarted.await()
                val mixed = vm.navigation.value
                assertSame(builtInTab, assertIs<ApplicationTab.BuiltInAgent>(mixed.tabs[0]).tab)
                assertSame(acpTab, assertIs<ApplicationTab.AcpSession>(mixed.tabs[1]).tab)
                assertSame(mixed.tabs[1], mixed.selectedApplicationTab)
                assertNull(mixed.selectedSession)
                assertFailsWith<IllegalArgumentException> {
                    mixed.copy(tabs = mixed.tabs + ApplicationTab.AcpSession(acpTab))
                }

                acpTab.composer.update("unsent")
                assertTrue(vm.selectTab(builtInTab))
                assertSame(builtInTab, vm.navigation.value.selectedSession)
                assertSame(acpTab, vm.openAcpSession(acpId))
                assertEquals("unsent", acpTab.composer.state.value.text)
                assertEquals(2, vm.navigation.value.tabs.size)
                assertTrue(vm.closeTab(builtInTab))
                assertSame(mixed.tabs[1], vm.navigation.value.selectedApplicationTab)
                assertEquals(ApplicationTabSelection.SelectedTab(0), vm.navigation.value.selection)

                assertTrue(vm.closeAcpTab(acpId))
                acp.streamCancelled.await()
                assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
                assertEquals(0, acp.stopCalls)
                acpTab.composer.update("ignored after close")
                assertEquals("unsent", acpTab.composer.state.value.text)
                val reopened = assertNotNull(vm.openAcpSession(acpId))
                assertNotSame(acpTab, reopened)
                assertFalse(vm.selectAcpTab(acpTab))
                assertFalse(vm.closeAcpTab(acpTab))
                assertTrue(vm.selectAcpTab(reopened))
                assertSame(reopened, assertIs<ApplicationTab.AcpSession>(vm.navigation.value.selectedApplicationTab).tab)
            } finally {
                vm.shutdown()
            }
        }
    }

    test("schedule navigation selects the correct tab kind and tracks current-session filtering") {
        withRpcFrontend {
            create("Earlier built-in session")
            val rootId = create("Built-in").rootAgentId
            val acpId = AcpSessionId(rootId.value)
            val now = Instant.fromEpochSeconds(0)
            val builtIn = ManagedScheduleEntry(
                ScheduleRecord(1, ScheduleTarget.BuiltInAgent(rootId), now, description = "Built-in", createdAt = now),
                rootAgentId = rootId,
            )
            val acp = ManagedScheduleEntry(
                ScheduleRecord(2, ScheduleTarget.AcpSession(acpId), now, description = "ACP", createdAt = now),
            )
            val schedules = object : SchedulesCatalogPort {
                private val entries = MutableStateFlow(listOf(builtIn, acp))
                override suspend fun listAllSchedules() = entries.value
                override fun getSchedulesFlow() = entries
                override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) =
                    error("Unexpected schedule update")
                override suspend fun deleteSchedule(scheduleId: Long) = error("Unexpected schedule deletion")
            }
            val vm = createApplicationViewModel(
                sessions, drafts, { error("Unused Settings") }, { error("Unused Login") },
                { _, _ -> error("Unused picker") }, NewSessionViewModelArguments(root.toString()), this,
                acpBusiness = NavigationAcpBusiness(acpId), schedules = schedules,
            )
            try {
                val builtInTab = vm.openSession(rootId)
                val catalog = assertNotNull(vm.schedulesCatalog)
                catalog.setFilterCurrentSessionOnly(true)
                val builtInState = catalog.state.first { !it.loading }
                assertEquals(listOf(builtIn), builtInState.groups.single().items)
                assertEquals(builtIn.record.target, builtInState.focus?.target)

                catalog.setFilterCurrentSessionOnly(false)
                catalog.openTarget(acp)
                val acpNavigation = vm.navigation.first { it.selectedApplicationTab is ApplicationTab.AcpSession }
                assertEquals(acpId, assertIs<ApplicationTab.AcpSession>(acpNavigation.selectedApplicationTab).tab.sessionId)
                catalog.setFilterCurrentSessionOnly(true)
                val acpState = catalog.state.first { it.focus?.target == acp.record.target }
                assertEquals(listOf(acp), acpState.groups.single().items)

                assertTrue(vm.selectTab(builtInTab))
                val back = catalog.state.first { it.focus?.target == builtIn.record.target }
                assertEquals(listOf(builtIn), back.groups.single().items)

                vm.openNewAcpSession()
                assertTrue(catalog.state.first { it.focus == null }.groups.isEmpty())
            } finally {
                vm.shutdown()
            }
        }
    }

    test("the catalog opens the reusable ACP draft, whose successful spawn opens the real tab") {
        withRpcFrontend {
            val acp = NavigationAcpBusiness(AcpSessionId(1))
            val vm = createApplicationViewModel(
                sessions, drafts, { error("Unused Settings") }, { error("Unused Login") },
                { _, _ -> error("Unused picker") }, NewSessionViewModelArguments(root.toString()), this,
                acpBusiness = acp,
            )
            try {
                val catalog = assertNotNull(vm.acpCatalog)
                catalog.state.first { !it.loading }
                catalog.requestNewSession()
                vm.navigation.first { it.selection == ApplicationTabSelection.NewAcpSession }
                val draft = assertNotNull(vm.newAcpSession)
                draft.state.first { !it.loading && it.selectedClient?.id == acp.defaultClientId }
                draft.setWorkingDirectory("/workspace")
                draft.setInitialPrompt("pending prompt")

                catalog.openSession(acp.existingId)
                vm.navigation.first { (it.selectedApplicationTab as? ApplicationTab.AcpSession)?.tab?.sessionId == acp.existingId }
                vm.openNewAcpSession()
                assertSame(draft, vm.newAcpSession)
                assertSame(catalog, vm.acpCatalog)
                assertEquals("pending prompt", draft.state.value.initialPrompt)
                assertEquals(0, acp.spawnCalls)
                assertTrue(vm.closeAcpTab(acp.existingId))
                assertEquals(ApplicationTabSelection.NewAcpSession, vm.navigation.value.selection)

                draft.state.first { it.canSend }
                draft.submit(draft.state.value.revision)
                val nav = vm.navigation.first { it.selectedApplicationTab is ApplicationTab.AcpSession }
                val tab = assertIs<ApplicationTab.AcpSession>(nav.tabs.single()).tab
                assertEquals(acp.spawnedId, tab.sessionId)
                assertEquals(1, acp.spawnCalls)
                catalog.state.first { state ->
                    state.groups.any { group ->
                        group.directories.any { directory -> directory.sessions.any { it.sessionId == acp.spawnedId } }
                    }
                }
            } finally {
                vm.shutdown()
            }
        }
    }

    test("the ACP launcher resolves home on its daemon and the shared picker changes only the ACP draft") {
        withRpcFrontend(additionalDaemons = listOf("remote-linux")) {
            val acp = NavigationAcpBusiness(
                AcpSessionId(1), environmentName = "Fixture daemon remote-linux", environmentId = "remote-linux",
            )
            val picked = mutableListOf<Pair<String, String>>()
            val daemonBrowser = object : DirectoryPickerBrowser {
                override suspend fun validate(directory: String) = DirectoryPickerValidationResult.Success(directory)
                override suspend fun load(directory: String): DirectoryPickerLoadResult =
                    DirectoryPickerLoadResult.Success(DirectoryPickerListing(
                        if (directory == "~") "/remote/home" else directory,
                        emptyList(), parentDirectory = null, childNames = emptyMap(),
                    ))
            }
            val vm = createApplicationViewModel(
                sessions, drafts, { error("Unused Settings") }, { error("Unused Login") },
                { directory, id ->
                    picked += directory to id
                    createDirectoryPickerViewModel(directory, object : DirectoryPickerDependencies {
                        override val browser = daemonBrowser
                    }, this, environmentId = id)
                },
                NewSessionViewModelArguments(root.toString()), this, acpBusiness = acp,
            )
            try {
                val builtInCwd = vm.newSession.settings.value.cwd
                vm.openNewAcpSession()
                val draft = assertNotNull(vm.newAcpSession)
                draft.state.first { !it.loading && it.cwd == "/remote/home" }
                val catalog = assertNotNull(vm.acpCatalog)
                catalog.state.first { !it.loading }
                catalog.requestNewSessionForClient(acp.defaultClientId, "/workspace")
                draft.state.first { it.cwd == "/workspace" }
                val popup = assertNotNull(vm.openNewAcpWorkingDirectoryPopup())
                assertEquals("/workspace" to "remote-linux", picked.last())
                assertTrue(("~" to "remote-linux") in picked)
                assertTrue(picked.all { (_, daemon) -> daemon == "remote-linux" })
                popup.viewModel.select("/picked")
                assertEquals("/picked", draft.state.value.cwd)
                assertEquals(builtInCwd, vm.newSession.settings.value.cwd)

                val stale = assertNotNull(vm.openNewAcpWorkingDirectoryPopup())
                vm.selectNewSession()
                stale.viewModel.select("/stale")
                assertEquals("/picked", draft.state.value.cwd)
            } finally {
                vm.shutdown()
            }
        }
    }

    test("configured ACP workspace picker switches daemon browsers and commits only on confirm") {
        withRpcFrontend {
            fun profile(id: String, daemon: String, online: Boolean = true) = AcpClientConfig(
                id, id, daemon, daemon, "agy", online = online, updatedAt = Instant.fromEpochMilliseconds(0),
            )
            val daily = profile("daily", "local")
            val review = profile("review", "remote")
            val sameDaemon = profile("alternate", "remote")
            val offline = profile("offline", "offline", online = false)
            val acp = NavigationAcpBusiness(AcpSessionId(1), clients = listOf(daily, review, sameDaemon, offline))
            val browsed = mutableListOf<Pair<String, String>>()
            val vm = createApplicationViewModel(
                sessions, drafts, { error("Unused Settings") }, { error("Unused Login") },
                { path, id ->
                    browsed += path to id
                    createDirectoryPickerViewModel(path, object : DirectoryPickerDependencies {
                        override val browser = object : DirectoryPickerBrowser {
                            override suspend fun validate(directory: String) = DirectoryPickerValidationResult.Success(directory)
                            override suspend fun load(directory: String) = DirectoryPickerLoadResult.Success(
                                DirectoryPickerListing(if (directory == "~") "/$id/home" else directory, emptyList(), null, emptyMap()),
                            )
                        }
                    }, this, environmentId = id)
                },
                NewSessionViewModelArguments(root.toString()), this, acpBusiness = acp,
            )
            try {
                vm.openNewAcpSession()
                val draft = assertNotNull(vm.newAcpSession)
                draft.state.first { !it.loading && it.selectedClient == daily && it.cwd.isNotBlank() }
                draft.setWorkingDirectory("/original")
                val cancelled = assertNotNull(vm.openNewAcpWorkingDirectoryPopup())
                val browse = assertIs<WorkspaceDirectoryViewModel>(cancelled.viewModel)
                val original = browse.picker
                assertEquals("/original" to "local", browsed.last())
                browse.chooseEnvironment(offline.id)
                assertSame(original, browse.picker)
                browse.chooseEnvironment(review.id)
                assertEquals("~" to "remote", browsed.last())
                assertFalse(browse.select(original, "/stale"))
                assertTrue(vm.dismissPopup(cancelled))
                assertEquals(daily, draft.state.value.selectedClient)
                assertEquals("/original", draft.state.value.cwd)

                val confirm = assertNotNull(vm.openNewAcpWorkingDirectoryPopup())
                val picker = assertIs<WorkspaceDirectoryViewModel>(confirm.viewModel)
                picker.chooseEnvironment(review.id)
                picker.chooseEnvironment(sameDaemon.id)
                assertEquals(sameDaemon.id, picker.draft.value.environmentId)
                assertEquals("remote", picker.picker.environmentId)
                assertEquals(daily, draft.state.value.selectedClient)
                assertTrue(picker.select(picker.picker, "/remote/home/project"))
                assertEquals(sameDaemon.id, draft.state.value.selectedClient?.id)
                assertEquals("/remote/home/project", draft.state.value.cwd)
            } finally {
                vm.shutdown()
            }
        }
    }
}

private suspend fun withAcpTabCommands(block: suspend (ApplicationViewModel, NavigationAcpBusiness) -> Unit) {
    withRpcFrontend {
        val acp = NavigationAcpBusiness(AcpSessionId(1))
        val vm = createApplicationViewModel(
            sessions, drafts, { error("Unused Settings") }, { error("Unused Login") },
            { _, _ -> error("Unused picker") }, NewSessionViewModelArguments(root.toString()), this, acpBusiness = acp,
        )
        try { block(vm, acp) } finally { vm.shutdown() }
    }
}

private class NavigationAcpBusiness(
    val existingId: AcpSessionId,
    environmentName: String = "desktop",
    environmentId: String = "local",
    private val clients: List<AcpClientConfig> = listOf(AcpClientConfig(
        "desktop-acp", "Desktop ACP", environmentId, environmentName, "agy",
        online = true, updatedAt = Instant.fromEpochMilliseconds(0),
    )),
) : AcpBusiness {
    override fun streamCatalogNonce(): Flow<Long> = MutableStateFlow(0L)
    override fun followText(textKey: String): Nothing = error("Unexpected live text")
    override suspend fun upsertClientConfig(
        id: String?, name: String, environmentId: String, command: String, args: List<String>, defaults: Map<String, String>,
    ): Nothing = error("Unexpected client update")
    override suspend fun deleteClientConfig(id: String): Nothing = error("Unexpected client deletion")
    override suspend fun probeClientConfigOptions(id: String, cwd: String?): Nothing = error("Unexpected client probe")
    override suspend fun createAcpAskUser(sessionId: AcpSessionId, args: AcpAskUserArgs, waitForAnswer: Boolean): Nothing =
        error("Unexpected ask creation")
    override suspend fun submitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int, answers: AcpAskUserAnswer): Nothing =
        error("Unexpected answer")
    override suspend fun awaitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int): Nothing = error("Unexpected ask wait")
    override suspend fun getSubmitReceipt(sessionId: AcpSessionId, commandId: String): AcpSubmitReceipt? = null
    override suspend fun getLatestHandoff(sessionId: AcpSessionId): AcpSubmitReceipt? = null
    override suspend fun keepSessionAlive(sessionId: AcpSessionId) = Unit

    val defaultClientId = clients.first().id
    val spawnedId = AcpSessionId(existingId.value + 1)
    val streamStarted = CompletableDeferred<Unit>()
    val streamCancelled = CompletableDeferred<Unit>()
    var spawnCalls = 0
        private set
    var stopCalls = 0
        private set
    private val environment = AcpEnvironmentSummary(environmentName, online = true)
    private var spawnedClient: AcpClientConfig? = null
    private var title = "ACP"
    private var archived = false
    private var deleted = false
    val runtime = MutableStateFlow<AcpSessionStateValue>(AcpSessionStateValue.Idle)
    val catalogReads = MutableStateFlow(0)
    val writes = mutableListOf<String>()
    var beforeWrite: suspend () -> Unit = {}

    override suspend fun listEnvironments() = listOf(environment)
    override suspend fun listClientConfigs() = clients
    override suspend fun listSessions(environmentName: String?, includeArchived: Boolean) = buildList {
        catalogReads.value++
        if (!deleted) add(getSession(existingId))
        if (spawnCalls != 0) add(getSession(spawnedId))
    }

    override suspend fun getSession(sessionId: AcpSessionId): AcpSessionSummary {
        val client = if (sessionId == spawnedId) checkNotNull(spawnedClient) else clients.first()
        return AcpSessionSummary(
            sessionId, client.id, client.name, client.environmentName, "/workspace", title, archived,
            online = client.online, state = runtime.value,
            createdAt = Instant.fromEpochMilliseconds(0), updatedAt = Instant.fromEpochMilliseconds(0),
        )
    }

    override suspend fun spawnSession(
        clientConfigId: String, cwd: String,
        configOverrides: Map<String, String>, initialParts: List<AcpPromptPart>?,
    ): AcpSessionSummary {
        spawnedClient = clients.single { it.id == clientConfigId }
        spawnCalls++
        return getSession(spawnedId)
    }

    override suspend fun readEvents(sessionId: AcpSessionId, afterSeq: Int?, beforeSeq: Int?, limit: Int, view: AcpReadView) =
        AcpReadPage(sessionId, emptyList(), -1, hasMore = false)

    override suspend fun countCommitsIn(sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>) = 0

    override suspend fun queryCommits(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
        direction: AcpCommitDirection, limit: Int,
    ) = AcpCommitPage(emptyList())

    override fun streamSession(sessionId: AcpSessionId): Flow<AcpSessionStreamEvent> = flow {
        streamStarted.complete(Unit)
        try {
            emit(AcpSessionStreamEvent.Snapshot(getSession(sessionId)))
            runtime.collect { emit(AcpSessionStreamEvent.StateChanged(it, online = true, latestSeq = -1, pendingInputCount = 0)) }
        } finally { streamCancelled.complete(Unit) }
    }

    override suspend fun stopSession(sessionId: AcpSessionId) { stopCalls++ }
    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>, commandId: String): AcpSubmitReceipt =
        error("Unexpected ACP prompt")
    override suspend fun setSessionConfig(sessionId: AcpSessionId, configId: String, value: String) = error("Unexpected ACP write")
    override suspend fun renameSession(sessionId: AcpSessionId, title: String): AcpSessionSummary {
        beforeWrite()
        writes += "rename:$title"
        this.title = title
        return getSession(sessionId)
    }
    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean): AcpSessionSummary {
        beforeWrite()
        writes += "archive:$archived"
        this.archived = archived
        return getSession(sessionId)
    }
    override suspend fun deleteSession(sessionId: AcpSessionId): Boolean {
        beforeWrite()
        writes += "delete"
        deleted = true
        return true
    }
    override suspend fun queryAcpSql(sql: String) = error("Unexpected ACP SQL")
    override suspend fun getAcpSqlSchema() = error("Unexpected ACP SQL")
}
