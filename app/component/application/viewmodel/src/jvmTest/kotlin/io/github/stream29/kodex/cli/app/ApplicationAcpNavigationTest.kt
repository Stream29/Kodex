package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.*
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.test.withRpcFrontend
import io.github.stream29.kodex.app.workingdirectory.contract.TargetDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.*
import kotlin.time.Instant

val applicationAcpNavigationTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("ACP archive commits before closing; failures and superseded tab handles cannot close or mutate the replacement") {
        withAcpTabCommands { vm, acp ->
            val tab = assertNotNull(vm.openAcpSession(acp.existingId))
            tab.state.first { it.session != null }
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
            assertTrue(vm.closeAndArchiveAcpSession(tab))
            assertTrue(vm.navigation.value.tabs.isEmpty())
            acp.streamCancelled.await()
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
            assertEquals(listOf("archive:true", "archive:false"), acp.writes)
            assertEquals(0, acp.stopCalls)
        }
    }

    test("ACP Rename surfaces failures, updates its tab and expires on tab closure") {
        withAcpTabCommands { vm, acp ->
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
            assertTrue(vm.dismissPopup(popup))
            val replacement = assertNotNull(vm.openRenameAcpSessionPopup(tab))
            assertTrue(vm.closeAcpTab(tab))
            assertSame(ApplicationPopupState.Closed, vm.popup.value)
            assertFalse(replacement.viewModel.isActive)
            assertFailsWith<IllegalStateException> { replacement.viewModel.rename() }
            assertEquals(listOf("rename:Renamed ACP"), acp.writes)
        }
    }

    test("ACP Delete checks Running on open and confirm and closes only its owner") {
        withAcpTabCommands { vm, acp ->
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
            assertEquals(SessionRef.Acp(acp.existingId), popup.viewModel.ref)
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

    test("unified Sessions and Tasks dispatch same-number rename, archive and delete to the captured kind") {
        withRpcFrontend {
            create("Earlier session")
            val builtIn = create("Built-in")
            val id = builtIn.rootAgentId
            val acp = NavigationAcpBusiness(AcpSessionId(id.value))
            val builtinRef = SessionRef.BuiltIn(id)
            val acpRef = SessionRef.Acp(acp.existingId)
            val environmentId = builtIn.environmentId.value
            val cwd = builtIn.settings.value.cwd
            val nonce = MutableStateFlow(0L)
            fun row(ref: SessionRef, name: String) = UnifiedSessionEntry(ref, name, cwd, environmentId,
                false, false, false, false, false, TaskSessionStatus.Idle, true, null, null)
            val rows = listOf(row(builtinRef, "Built-in"), row(acpRef, "ACP"))
            val reads = object : ApplicationSessionCatalog {
                override val environments = global.environments
                override fun unifiedSessionCatalogNonce() = nonce
                override suspend fun listSessionGroups() =
                    listOf(UnifiedSessionGroupSummary(environmentId, cwd, null, false, true, false, false, false))
                override suspend fun listSessionsInGroup(query: UnifiedSessionGroupQuery) =
                    UnifiedSessionGroupPage(environmentId, rows, 0)
                override suspend fun listTaskSessions(query: UnifiedTasksQuery) = UnifiedTasksSnapshot(rows)
                override suspend fun isCurrentRoot(id: AgentId) =
                    services.global.isRootAgent(id)
                override suspend fun open(id: AgentId, name: String?, environmentId: String) =
                    sessions.open(id)
                override suspend fun rename(id: AgentId, name: String) {
                    assertEquals(builtIn.rootAgentId, id)
                    builtIn.rename(name)
                }
            }
            val vm = createApplicationViewModel(
                sessions, drafts, { error("Unused Settings") }, { error("Unused Login") },
                { _, _ -> error("Unused picker") }, NewSessionViewModelArguments(root.toString()), this,
                sessionGroups = reads, acpBusiness = acp,
            )
            val catalog = assertNotNull(vm.sessionCatalog)
            val tasks = assertNotNull(vm.tasksCatalog)
            val sessionsJob = launch { catalog.observeGroups(flowOf(null)) { throw it } }
            val tasksJob = launch { tasks.observeTasks { throw it } }
            try {
                catalog.state.first { it.visibleEntries(SessionGroupKey(environmentId, cwd)).size == 2 }
                tasks.state.first { it.groups != null }
                catalog.open(builtinRef)
                tasks.open(acpRef)
                assertEquals(acpRef, vm.navigation.value.selectedSessionRef)
                tasks.rename(acpRef)
                val renameAcp = assertIs<ApplicationPopupState.RenameSession>(vm.popup.value)
                renameAcp.viewModel.updateDraftName("ACP renamed")
                renameAcp.viewModel.rename()
                assertEquals("Built-in", builtIn.name.value)
                catalog.rename(builtinRef)
                val renameBuiltIn = assertIs<ApplicationPopupState.RenameSession>(vm.popup.value)
                renameBuiltIn.viewModel.updateDraftName("Built-in renamed")
                renameBuiltIn.viewModel.rename()
                builtIn.name.first { it == "Built-in renamed" }
                tasks.setArchived(acpRef, true)
                assertFalse(services.global.getSessionCatalog(true).single { it.rootAgentId == id }.archived)
                catalog.setArchived(builtinRef, true)
                assertTrue(services.global.getSessionCatalog(true).single { it.rootAgentId == id }.archived)
                catalog.requestDelete(builtinRef)
                val replaced = assertIs<ApplicationPopupState.DeleteSession>(vm.popup.value)
                tasks.requestDelete(acpRef)
                val delete = assertIs<ApplicationPopupState.DeleteSession>(vm.popup.value)
                assertEquals(builtinRef, replaced.viewModel.ref)
                assertEquals(acpRef, delete.viewModel.ref)
                assertFailsWith<IllegalStateException> { replaced.viewModel.delete() }
                assertTrue(delete.viewModel.delete())
                assertTrue(services.global.isRootAgent(id))
                catalog.requestDelete(builtinRef)
                assertTrue(assertIs<ApplicationPopupState.DeleteSession>(vm.popup.value).viewModel.delete())
                assertFalse(services.global.isRootAgent(id))
                assertEquals(listOf("rename:ACP renamed", "archive:true", "delete"), acp.writes)
            } finally {
                sessionsJob.cancelAndJoin()
                tasksJob.cancelAndJoin()
                vm.shutdown()
            }
        }
    }

    test("schedule navigation selects the correct tab kind even when session IDs collide") {
        withRpcFrontend {
            create("Earlier built-in session")
            val rootId = create("Built-in").rootAgentId
            val acpId = AcpSessionId(rootId.value)
            val now = Instant.fromEpochSeconds(0)
            val builtIn = ManagedScheduleEntry(
                ScheduleRecord(1, ScheduleTarget.BuiltInAgent(rootId), now, description = "Built-in", createdAt = now),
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
                val builtInState = catalog.state.first { !it.loading }
                assertEquals(listOf(builtIn.sessionRef, acp.sessionRef),
                    builtInState.groups.single().directories.single().sessions.map { it.ref })

                catalog.open(acp.sessionRef)
                val acpNavigation = vm.navigation.first { it.selectedApplicationTab is ApplicationTab.AcpSession }
                assertEquals(acpId, assertIs<ApplicationTab.AcpSession>(acpNavigation.selectedApplicationTab).tab.sessionId)
                catalog.open(builtIn.sessionRef)
                assertSame(builtInTab, vm.navigation.value.selectedSession)
            } finally {
                vm.shutdown()
            }
        }
    }

    test("the singleton draft submits exactly once to ACP and preserves text after failure") {
        withRpcFrontend(additionalDaemons = listOf("remote-linux")) {
            val acp = NavigationAcpBusiness(AcpSessionId(1), environmentId = "remote-linux")
            val vm = createApplicationViewModel(
                sessions, DefaultNewSessionViewModelFactory(views, sessions, global, this, acp),
                { error("Unused Settings") }, { error("Unused Login") },
                { _, _ -> error("Unused picker") }, NewSessionViewModelArguments(root.toString()), this,
                acpBusiness = acp,
            )
            try {
                val draft = vm.newSession
                val target = WorkspaceTarget.AcpClient(acp.defaultClientId, "remote-linux")
                draft.workspaceTargets.first { options -> options.any { it.target == target && it.online } }
                draft.selectWorkspace(target, "/workspace")
                draft.acpConfiguration.first { it?.online == true }
                draft.setAcpConfigOverride(target, "model", "review")
                val stale = draft.composer.update("stale")
                val current = draft.composer.update(" pending prompt ")
                assertNull(vm.submitNewSession(stale))
                acp.spawnFailure = IllegalStateException("spawn rejected")
                assertEquals("spawn rejected", assertFailsWith<IllegalStateException> { vm.submitNewSession(current) }.message)
                assertEquals(" pending prompt ", draft.composer.state.value.text)
                assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
                acp.spawnFailure = null
                val accepted = assertIs<ApplicationTab.AcpSession>(vm.submitNewSession(current))
                assertSame(accepted, vm.navigation.value.selectedApplicationTab)
                assertEquals(acp.spawnedId, accepted.tab.sessionId)
                assertEquals(listOf(AcpPromptPart.Text(" pending prompt ")), acp.spawnParts)
                assertEquals(mapOf("model" to "review"), acp.spawnOverrides)
                assertEquals("/workspace", acp.spawnedCwd)
                assertEquals("", draft.composer.state.value.text)
                assertNull(vm.submitNewSession(current))
                assertEquals(1, acp.spawnCalls)
            } finally {
                vm.shutdown()
            }
        }
    }

    test("configured ACP workspace picker switches daemon browsers and commits only on confirm") {
        withRpcFrontend(additionalDaemons = listOf("primary", "remote")) {
            fun profile(id: String, daemon: String, online: Boolean = true) = AcpClientConfig(
                id, id, daemon, daemon, "agy", online = online, updatedAt = Instant.fromEpochMilliseconds(0),
            )
            val daily = profile("daily", "primary")
            val review = profile("review", "remote")
            val sameDaemon = profile("alternate", "remote")
            val offline = profile("offline", "primary", online = false)
            val profiles = mutableListOf(daily, review, sameDaemon, offline)
            val acp = NavigationAcpBusiness(AcpSessionId(1), clients = profiles)
            val browsed = mutableListOf<Pair<String, String>>()
            val vm = createApplicationViewModel(
                sessions, DefaultNewSessionViewModelFactory(views, sessions, global, this, acp),
                { error("Unused Settings") }, { error("Unused Login") },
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
                vm.openNewSession("primary", "/original")
                val draft = vm.newSession
                val revision = draft.composer.update("preserved")
                val originalWorkspace = draft.workspace!!.value
                val dailyTarget = WorkspaceTarget.AcpClient(daily.id, "primary")
                val remoteTarget = WorkspaceTarget.AcpClient(review.id, "remote")
                val alternateTarget = WorkspaceTarget.AcpClient(sameDaemon.id, "remote")
                draft.workspaceTargets.first { choices -> choices.any { it.target == dailyTarget && it.online } }
                val cancelled = vm.openWorkingDirectoryPopup(draft)
                val browse = assertIs<TargetDirectoryViewModel>(cancelled.viewModel)
                val original = browse.draft.value
                assertEquals("/original" to "primary", browsed.last())
                browse.chooseTarget(WorkspaceTarget.AcpClient(offline.id, "primary"))
                assertSame(original, browse.draft.value)
                browse.chooseTarget(dailyTarget)
                assertEquals("/original" to "primary", browsed.last())
                browse.chooseTarget(remoteTarget)
                assertEquals("~" to "remote", browsed.last())
                assertFalse(browse.select(original, "/stale"))
                assertTrue(vm.dismissPopup(cancelled))
                assertEquals(originalWorkspace, draft.workspace!!.value)

                val confirm = vm.openWorkingDirectoryPopup(draft)
                val picker = assertIs<TargetDirectoryViewModel>(confirm.viewModel)
                picker.chooseTarget(remoteTarget)
                picker.picker.state.first { it.loadState is DirectoryPickerLoadState.Ready }
                picker.chooseTarget(alternateTarget)
                assertEquals("/remote/home" to "remote", browsed.last())
                assertEquals(originalWorkspace, draft.workspace!!.value)
                val selection = picker.draft.value
                selection.picker.navigateTo("/remote/home/project")
                val validated = kotlinx.coroutines.coroutineScope {
                    val effect = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        assertIs<DirectoryPickerEffect.DirectorySelected>(selection.picker.effects.first()).directory
                    }
                    selection.picker.confirm()
                    effect.await()
                }
                assertTrue(picker.select(selection, validated))
                vm.dismissPopup(confirm)
                assertEquals(alternateTarget, draft.workspace!!.value.selectedTarget)
                assertEquals("/remote/home/project", draft.workspace!!.value.directory)
                assertEquals("preserved", draft.composer.state.value.text)
                profiles[2] = profiles[2].copy(online = false)
                draft.refreshWorkspaceTargets()
                draft.acpConfiguration.first { it?.target == alternateTarget && !it.online }
                assertNull(vm.submitNewSession(revision))
                assertEquals(0, acp.spawnCalls)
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
    var spawnFailure: Exception? = null
    var spawnParts: List<AcpPromptPart>? = null
    var spawnOverrides = emptyMap<String, String>()
    var spawnedCwd: String? = null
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
    override suspend fun listClientConfigs() = clients.toList()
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
        spawnFailure?.let { throw it }
        spawnParts = initialParts
        spawnOverrides = configOverrides
        spawnedCwd = cwd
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
