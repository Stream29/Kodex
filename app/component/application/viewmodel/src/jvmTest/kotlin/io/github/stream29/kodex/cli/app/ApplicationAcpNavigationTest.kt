package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.*
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.test.withRpcFrontend
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlin.test.*
import kotlin.time.Instant

val applicationAcpNavigationTest by testSuite(compartment = { TestCompartment.RealTime }) {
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

                acpTab.setDraftText("unsent")
                assertTrue(vm.selectTab(builtInTab))
                assertSame(builtInTab, vm.navigation.value.selectedSession)
                assertSame(acpTab, vm.openAcpSession(acpId))
                assertEquals("unsent", acpTab.state.value.draft.text)
                assertEquals(2, vm.navigation.value.tabs.size)
                assertTrue(vm.closeTab(builtInTab))
                assertSame(mixed.tabs[1], vm.navigation.value.selectedApplicationTab)
                assertEquals(ApplicationTabSelection.SelectedTab(0), vm.navigation.value.selection)

                assertTrue(vm.closeAcpTab(acpId))
                acp.streamCancelled.await()
                assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
                assertEquals(0, acp.stopCalls)
                acpTab.setDraftText("ignored after close")
                assertEquals("unsent", acpTab.state.value.draft.text)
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
                val environment = draft.state.first { !it.loading }.environments.single()
                draft.selectEnvironment(environment, "/workspace")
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
            val acp = NavigationAcpBusiness(AcpSessionId(1), "Fixture daemon remote-linux")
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
                draft.state.first { it.cwd == "/remote/home" }
                val catalog = assertNotNull(vm.acpCatalog)
                catalog.state.first { !it.loading }
                catalog.requestNewSessionInDirectory("Fixture daemon remote-linux", "/workspace")
                draft.state.first { it.cwd == "/workspace" }
                val popup = assertNotNull(vm.openNewAcpWorkingDirectoryPopup())
                assertEquals(listOf("~" to "remote-linux", "/workspace" to "remote-linux"), picked)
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
                draft.state.first { it.selectedClient == daily && it.cwd.isNotBlank() }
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

private class NavigationAcpBusiness(
    val existingId: AcpSessionId,
    environmentName: String = "desktop",
    private val clients: List<AcpClientConfig> = emptyList(),
) : AcpBusiness {
    val spawnedId = AcpSessionId(existingId.value + 1)
    val streamStarted = CompletableDeferred<Unit>()
    val streamCancelled = CompletableDeferred<Unit>()
    var spawnCalls = 0
        private set
    var stopCalls = 0
        private set
    private val environment = AcpEnvironmentSummary(environmentName, AcpProvider.Agy, online = true)

    override suspend fun listEnvironments() = listOf(environment)
    override suspend fun listConfigs() = emptyList<AcpSourceConfig>()
    override suspend fun listClientConfigs() = clients
    override suspend fun listSessions(environmentName: String?, includeArchived: Boolean) =
        if (spawnCalls == 0) listOf(getSession(existingId)) else listOf(getSession(existingId), getSession(spawnedId))

    override suspend fun getSession(sessionId: AcpSessionId) = AcpSessionSummary(
        sessionId, environment.provider, environment.environmentName, "/workspace", "ACP",
        online = true, state = AcpSessionStateValue.Idle,
        createdAt = Instant.fromEpochMilliseconds(0), updatedAt = Instant.fromEpochMilliseconds(0),
    )

    override suspend fun spawnSession(
        environmentName: String?, provider: AcpProvider, cwd: String,
        configOverrides: Map<String, String>, initialParts: List<AcpPromptPart>?,
    ): AcpSessionSummary {
        spawnCalls++
        return getSession(spawnedId)
    }

    override suspend fun readEvents(sessionId: AcpSessionId, afterSeq: Int?, beforeSeq: Int?, limit: Int, view: AcpReadView) =
        AcpEventPage(sessionId, emptyList(), -1, hasMore = false)

    override fun streamSession(sessionId: AcpSessionId, afterSeq: Int?): Flow<AcpSessionStreamEvent> = flow {
        streamStarted.complete(Unit)
        try { awaitCancellation() } finally { streamCancelled.complete(Unit) }
    }

    override suspend fun stopSession(sessionId: AcpSessionId) { stopCalls++ }
    override suspend fun upsertConfig(provider: AcpProvider, defaults: Map<String, String>) = error("Unexpected ACP write")
    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>) = error("Unexpected ACP write")
    override suspend fun setSessionConfig(sessionId: AcpSessionId, configId: String, value: String) = error("Unexpected ACP write")
    override suspend fun renameSession(sessionId: AcpSessionId, title: String) = error("Unexpected ACP write")
    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean) = error("Unexpected ACP write")
    override suspend fun deleteSession(sessionId: AcpSessionId) = error("Unexpected ACP write")
    override suspend fun queryAcpSql(sql: String) = error("Unexpected ACP SQL")
    override suspend fun getAcpSqlSchema() = error("Unexpected ACP SQL")
}
