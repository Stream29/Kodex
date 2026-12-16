@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.application.contract.FakeWorkspaceFilesPort
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogEvent
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogPort
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarState
import io.github.stream29.kodex.app.application.contract.WorkspaceDirectoryState
import io.github.stream29.kodex.app.application.contract.WorkspaceFileTarget
import io.github.stream29.kodex.app.application.contract.WorkspaceFilesLocation
import io.github.stream29.kodex.app.application.contract.WorkspaceOpenLocalResult
import io.github.stream29.kodex.app.application.contract.WorkspaceOpenLocalState
import io.github.stream29.kodex.app.application.contract.WorkspacePreviewState
import io.github.stream29.kodex.app.application.contract.WorkspaceReviewPatch
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPartition
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryItemWindow
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryScrollEffect
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationResult
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuSelection
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.newsession.NewSessionAcpClientsPort
import io.github.stream29.kodex.cli.newsession.NewSessionDraftPort
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Instant

class UnifiedApplicationViewModelTest {
    @Test
    fun filesPickerAndPreviewStayApplicationOwnedThroughTabSwitchAndClose() = runTest {
        val first = AgentId(1)
        val second = AgentId(2)
        val root = FakePersistedSession(first, subagentSettings())
        val other = FakePersistedSession(second, subagentSettings().copy(cwd = AgentCwd("env-2", "/other-session")))
        val registry = FakeSessionRegistry(mapOf(first to root, second to other))
        val inventory = testEnvironment().apply {
            value += value.single().copy(environmentId = EnvironmentId("env-2"), displayName = "Remote")
        }
        val opens = mutableListOf<Triple<String, String, String?>>()
        val vm = createApplicationViewModel(
            sessions = registry,
            newSessionFactory = DefaultNewSessionViewModelFactory(
                { _, _ -> FakeDraftPort(inventory) }, MutableStateFlow(emptyList()), registry, backgroundScope,
            ),
            settingsFactory = SettingsViewModelFactory { error("Unused") },
            loginFactory = OpenAiLoginViewModelFactory { error("Unused") },
            createDirectoryPicker = { path, envId -> FakeDirectoryPicker(path, envId) },
            newSessionArguments = NewSessionViewModelArguments(),
            ownerScope = backgroundScope,
            workspaceFilesPort = FakeWorkspaceFilesPort(open = { envId, path, workingDirectory ->
                opens += Triple(envId, path, workingDirectory)
                WorkspaceOpenLocalResult(true, "Launcher accepted")
            }),
        )
        try {
            val tree = assertNotNull(vm.workspaceFiles)
            val preview = assertNotNull(vm.workspacePreview)
            vm.initializeWorkspaceFiles()
            assertNull(tree.state.value.location)
            vm.openSession(first)
            vm.initializeWorkspaceFiles()
            preview.openFile("env-1", "Local", "/repo", "/repo/page.html")
            runCurrent()
            assertEquals(WorkspaceFilesLocation("env-1", "Local", "/repo"), tree.state.value.location)
            assertIs<WorkspaceDirectoryState.Loaded>(tree.state.value.directories["/repo"])
            preview.setMode(DocumentPreviewMode.Raw)

            val popup = assertNotNull(vm.openWorkspaceFilesDirectoryPopup())
            val picker = assertIs<WorkspaceDirectoryViewModel>(popup.viewModel)
            assertEquals("env-1", picker.draft.value.environmentId)
            val firstBrowser = picker.picker
            picker.chooseEnvironment("env-2")
            assertFalse(picker.select(firstBrowser, "/stale"))
            vm.openSession(second)
            vm.closeTab(root)
            assertSame(other, vm.navigation.value.selectedTab)
            assertSame(popup, vm.popup.value)
            assertTrue(picker.select(picker.picker, "/repo"))
            assertTrue(vm.dismissPopup(popup))
            vm.initializeWorkspaceFiles()
            assertEquals(WorkspaceFilesLocation("env-2", "Remote", "/repo"), tree.state.value.location)
            assertEquals(AgentCwd("env-2", "/other-session"), assertNotNull(other.agent.value).settings.value.cwd)

            preview.openHtmlLocally()
            runCurrent()
            val pinned = assertIs<WorkspacePreviewState.File>(preview.state.value)
            assertEquals(WorkspaceFileTarget("env-1", "Local", "/repo", "/repo/page.html"), pinned.target)
            assertEquals(DocumentPreviewMode.Raw, pinned.documentMode)
            assertTrue(assertIs<WorkspaceOpenLocalState.Finished>(pinned.openLocalState).result.started)
            assertEquals(listOf(Triple<String, String, String?>("env-1", "/repo/page.html", null)), opens)

            preview.openReview(second, "Second session", "Remote", "Turn 4", listOf(WorkspaceReviewPatch("file", emptyList())))
            val review = assertIs<WorkspacePreviewState.Review>(preview.state.value)
            vm.closeTab(other)
            assertSame(tree, vm.workspaceFiles)
            assertSame(review, preview.state.value)
            assertEquals(WorkspaceFilesLocation("env-2", "Remote", "/repo"), tree.state.value.location)
        } finally {
            vm.shutdown()
        }
    }

    @Test
    fun firstTurnRejectionIsObservedBeforeNavigationAndUntilTabCloses() = runTest {
        val tab = FakePersistedSession(AgentId(42), subagentSettings())
        val registry = FakeSessionRegistry(mapOf(tab.agentId to tab))
        val errors = MutableSharedFlow<TurnError>()
        val draft = FakeDraftPort(testEnvironment(), afterOpen = {
            assertEquals(1, errors.subscriptionCount.value)
            errors.emit(TurnError("first", "resume", "REJECTED", "First turn rejected\nrequestId=raw"))
        })
        draft.selectProvider(draft.settings.value.cwd, subagentSettings().runner.providerConfig)
        val vm = createApplicationViewModel(
            sessions = registry,
            newSessionFactory = DefaultNewSessionViewModelFactory(
                { _, _ -> draft }, MutableStateFlow(emptyList()), registry, backgroundScope,
            ),
            settingsFactory = SettingsViewModelFactory { error("Unused") },
            loginFactory = OpenAiLoginViewModelFactory { error("Unused") },
            createDirectoryPicker = { _: String -> error("Unused") },
            newSessionArguments = NewSessionViewModelArguments(),
            ownerScope = backgroundScope,
            turnErrors = { target -> assertSame(tab, target); errors },
        )
        try {
            val revision = vm.newSession.composer.update("Start", 5)
            assertSame(tab, assertIs<ApplicationTab.BuiltInAgent>(vm.submitNewSession(revision)).tab)
            runCurrent()
            val host = assertNotNull(vm.toastHost)
            val initial = host.toasts.value.single()
            assertEquals(FrontendToastSeverity.Error, initial.severity)
            assertEquals("Agent #42: resume (REJECTED), command first\nFirst turn rejected\nrequestId=raw", initial.message)
            assertEquals("", vm.newSession.composer.state.value.text)

            vm.openNewSession()
            errors.emit(TurnError("second", "compact", "REJECTED", "Compaction rejected"))
            runCurrent()
            assertEquals("Agent #42: compact (REJECTED), command second\nCompaction rejected", host.toasts.value.last().message)
            assertTrue(vm.closeTab(tab))
            runCurrent()
            assertEquals(0, errors.subscriptionCount.value)
        } finally {
            vm.shutdown()
        }
    }

    @Test
    fun subagentsGroupAndNavigateWithoutOpeningUnselectedRows() = runTest {
        val root = AgentId(1)
        val child = AgentId(3)
        val settings = subagentSettings()
        val rootTab = FakePersistedSession(root, settings)
        val childTab = FakeAgentTab(child, settings)
        val registry = FakeSessionRegistry(mapOf(root to rootTab), mapOf(root to rootTab, child to childTab))
        val port = TestSubagentsPort { id, _ ->
            when (id) {
                root -> SubagentsSnapshot(
                    listOf(
                        subagent(8, name = "Work", completed = true),
                        subagent(6, name = "Work", status = TaskSessionStatus.Running)
                            .copy(online = false, createdAt = Instant.parse("2026-12-01T00:00:00Z")),
                        subagent(4, status = TaskSessionStatus.AwaitingEvent),
                        subagent(5, status = TaskSessionStatus.Error, hasError = true),
                        subagent(2, name = " ", status = TaskSessionStatus.AwaitingReply, hasError = true),
                        subagent(7, status = TaskSessionStatus.Idle),
                        subagent(3, name = "Work", status = TaskSessionStatus.Running, completed = true)
                            .copy(updatedAt = Instant.parse("2026-12-10T00:00:00Z")),
                        subagent(10, parent = 3),
                    ), null,
                    selectedSessionLifecycle = SessionLifecycle.Scheduled,
                )
                else -> SubagentsSnapshot(listOf(subagent(10, parent = 3)), subagent(1, parent = null, name = "Main"))
            }
        }
        val vm = sidebarApplication(registry, port, backgroundScope)
        try {
            val sidebar = assertNotNull(vm.subagentsSidebar)
            sidebar.setVisible(true)
            runCurrent()
            assertEquals(SubagentsSidebarState.Draft, sidebar.state.value)
            assertTrue(port.reads.isEmpty())
            vm.openSession(root)
            runCurrent()
            val ready = assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            assertEquals(TaskSessionStatus.entries, ready.groups.map { it.status })
            assertEquals(SessionLifecycle.Scheduled, ready.selectedSessionLifecycle)
            assertNull(ready.parent)
            assertEquals("Agent #2", ready.groups[0].rows.single().title)
            assertTrue(ready.groups[0].rows.single().hasPendingAsk)
            assertTrue(ready.groups[0].rows.single().hasError)
            assertNull(ready.groups[0].rows.single().lifecycle)
            assertFalse(ready.groups[0].rows.single().archived)
            assertEquals(listOf("Work #3", "Work #6"), ready.groups[1].rows.map { it.title })
            assertEquals(AgentCompletionOutcome.Success, ready.groups[1].rows.first().completionStatus)
            assertNull(ready.groups[1].rows.first().lifecycle)
            assertFalse(ready.groups[1].rows.first().archived)
            assertTrue(ready.groups[1].rows.last().offline)
            assertEquals(Instant.parse("2026-12-01T00:00:00Z"), ready.groups[1].rows.last().createdAt)
            assertTrue(ready.groups[2].rows.single().awaitingEvent)
            assertEquals(TaskSessionStatus.Error, ready.groups[3].status)
            assertTrue(ready.groups[3].rows.single().hasError)
            assertEquals(listOf("Work #8", "Agent #7"), ready.groups.last().rows.map { it.title })
            assertEquals(listOf(rootTab), vm.navigation.value.builtInTabs)
            assertFalse(sidebar.activate(ready, AgentId(10)))
            assertTrue(sidebar.activate(ready, child))
            runCurrent()
            assertSame(childTab, vm.navigation.value.selectedTab)
            assertEquals(root, vm.navigation.value.parentAgentIds[child])
            val next = assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            assertEquals("Main", next.parent?.title)
            assertNull(next.parent?.lifecycle)
            assertEquals(AgentId(10), next.groups.last().rows.single().rootAgentId)
            assertTrue(sidebar.activate(next, root))
            assertSame(rootTab, vm.navigation.value.selectedTab)
            assertEquals(2, vm.navigation.value.builtInTabs.size)
        } finally {
            vm.shutdown()
        }
    }

    @Test
    fun subagentsTreatCompletionAndActivityAsIndependentAndRefreshWithoutClearingRows() = runTest {
        val root = AgentId(1)
        val registry = FakeSessionRegistry(mapOf(root to FakePersistedSession(root, subagentSettings())))
        val waiting = listOf(
            subagent(2, status = TaskSessionStatus.AwaitingReply),
            subagent(3, status = TaskSessionStatus.AwaitingEvent),
        )
        var children = waiting
        var pending: CompletableDeferred<Unit>? = null
        val port = TestSubagentsPort { _, query ->
            val snapshot = SubagentsSnapshot(
                children.filter { query.includeCompleted || !it.completed }, null,
                hiddenIdleCount = 17,
            )
            pending?.await()
            snapshot
        }
        val vm = sidebarApplication(registry, port, backgroundScope)
        try {
            val sidebar = assertNotNull(vm.subagentsSidebar)
            vm.openSession(root)
            sidebar.setVisible(true)
            runCurrent()
            val before = assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            assertEquals(TaskSessionStatus.entries, before.groups.map { it.status })
            assertTrue(before.includeCompleted)
            assertEquals(20, port.queries.single().idleLimit)
            assertEquals(17, before.hiddenIdleCount)
            val collapsed = TaskEnvironmentKey(TaskSessionStatus.AwaitingReply, "env-1")
            sidebar.toggleEnvironment(collapsed)
            runCurrent()
            assertEquals(1, port.queries.size)
            assertEquals(setOf(collapsed), assertIs<SubagentsSidebarState.Ready>(sidebar.state.value).collapsedEnvironments)

            children = waiting.map {
                it.copy(completionStatus = AgentCompletionOutcome.Success)
            }
            port.frames.emit(SubagentsCatalogEvent.Refresh)
            runCurrent()
            advanceTimeBy(250)
            runCurrent()
            val completion = assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            assertEquals(waiting.map { it.agentId }, completion.groups.flatMap { it.rows }.map { it.rootAgentId })
            assertTrue(completion.groups.flatMap { it.rows }.all { !it.running && it.completionStatus == AgentCompletionOutcome.Success })

            val latch = CompletableDeferred<Unit>()
            pending = latch
            sidebar.showMoreIdle()
            runCurrent()
            assertEquals(45, port.queries.last().idleLimit)
            sidebar.showMoreIdle()
            runCurrent()
            assertEquals(70, port.queries.last().idleLimit)
            sidebar.showLessIdle()
            sidebar.setIncludeCompleted(false)
            runCurrent()
            assertEquals(SubagentsQuery(includeCompleted = false, idleLimit = 20), port.queries.last())
            assertEquals(completion.groups, assertIs<SubagentsSidebarState.Ready>(sidebar.state.value).groups)
            latch.complete(Unit)
            runCurrent()
            assertTrue(assertIs<SubagentsSidebarState.Ready>(sidebar.state.value).groups.all { it.rows.isEmpty() })
        } finally {
            vm.shutdown()
        }
    }

    @Test
    fun subagentsDiscardLateReadsOnSwitchCloseAndReconnectAndAllowRetry() = runTest {
        val first = AgentId(1)
        val second = AgentId(2)
        val one = FakePersistedSession(first, subagentSettings())
        val two = FakePersistedSession(second, subagentSettings())
        val registry = FakeSessionRegistry(mapOf(first to one, second to two))
        val blocked = CompletableDeferred<SubagentsSnapshot>()
        val refreshing = CompletableDeferred<SubagentsSnapshot>()
        var firstAttempt = true
        var fail = true
        var reconnecting = false
        val port = TestSubagentsPort { id, _ ->
            when {
                id == first && firstAttempt -> {
                    firstAttempt = false
                    withContext(NonCancellable) { blocked.await() }
                }
                fail -> error("Read failed")
                reconnecting -> withContext(NonCancellable) { refreshing.await() }
                else -> SubagentsSnapshot(emptyList(), null)
            }
        }
        val vm = sidebarApplication(registry, port, backgroundScope)
        try {
            val sidebar = assertNotNull(vm.subagentsSidebar)
            vm.openSession(first)
            runCurrent()
            assertTrue(port.reads.isEmpty())
            sidebar.setVisible(true)
            runCurrent()
            assertEquals(SubagentsSidebarState.Loading, sidebar.state.value)
            vm.openSession(second)
            runCurrent()
            val failed = sidebar.state.value as SubagentsSidebarState.Failed
            assertTrue("Read failed" in failed.message)
            blocked.complete(SubagentsSnapshot(listOf(subagent(9)), null))
            runCurrent()
            assertEquals(failed, sidebar.state.value)
            fail = false
            sidebar.retry()
            runCurrent()
            val empty = assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            assertEquals(second, empty.agentId)
            assertTrue(empty.groups.all { it.rows.isEmpty() })
            reconnecting = true
            port.frames.emit(SubagentsCatalogEvent.Refresh)
            advanceTimeBy(250)
            runCurrent()
            val interrupted = IllegalStateException("subscription down", IllegalArgumentException("catalog nonce unavailable"))
            port.frames.emit(SubagentsCatalogEvent.Interrupted(interrupted))
            runCurrent()
            val disconnected = assertNotNull(assertIs<SubagentsSidebarState.Ready>(sidebar.state.value).failure)
            assertEquals(interrupted, disconnected.cause)
            assertTrue("catalog nonce unavailable" in disconnected.message)
            reconnecting = false
            port.frames.emit(SubagentsCatalogEvent.Refresh)
            runCurrent()
            assertEquals(empty, sidebar.state.value)
            refreshing.complete(SubagentsSnapshot(listOf(subagent(9, parent = 2)), null))
            runCurrent()
            assertEquals(empty, sidebar.state.value)
            sidebar.setVisible(false)
            runCurrent()
            assertEquals(SubagentsSidebarState.Closed, sidebar.state.value)
            assertEquals(0, port.frames.subscriptionCount.value)
        } finally {
            blocked.cancel()
            refreshing.cancel()
            vm.shutdown()
        }
    }

    @Test
    fun subagentsReleaseAnUnadoptedTabWhenPanelClosesDuringActivation() = runTest {
        val root = AgentId(1)
        val child = AgentId(3)
        val rootTab = FakePersistedSession(root, subagentSettings())
        val childTab = FakeAgentTab(child, subagentSettings())
        val opening = CompletableDeferred<AgentTabViewModel>()
        val released = mutableListOf<AgentTabViewModel>()
        val registry = object : PersistedSessionViewModelRegistry by FakeSessionRegistry(mapOf(root to rootTab)) {
            override suspend fun openAgent(agentId: AgentId): AgentTabViewModel = opening.await()
            override suspend fun releaseAgent(target: AgentTabViewModel) { released += target }
        }
        val vm = sidebarApplication(registry, TestSubagentsPort { _, _ -> SubagentsSnapshot(listOf(subagent(3)), null) }, backgroundScope)
        try {
            vm.openSession(root)
            val sidebar = assertNotNull(vm.subagentsSidebar)
            sidebar.setVisible(true)
            runCurrent()
            val ready = assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            val result = async { sidebar.activate(ready, child) }
            runCurrent()
            sidebar.setVisible(false)
            opening.complete(childTab)
            assertFalse(result.await())
            assertSame(childTab, released.single())
            assertSame(rootTab, vm.navigation.value.selectedTab)
        } finally {
            opening.cancel()
            vm.shutdown()
        }
    }

    @Test
    fun newSessionPropagatesProviderCatalogModelConfigAndUnifiedAcpSubmission() = runTest {
        val env = EnvironmentDescriptor(
            environmentId = EnvironmentId("env-1"),
            displayName = "Local",
            osPlatform = OsPlatform.Macos,
            hostname = "local",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        )
        val client = AcpClientConfig(
            id = "acp-1",
            name = "Claude",
            environmentId = "env-1",
            environmentName = "Local",
            command = "claude",
            online = true,
            updatedAt = Instant.fromEpochMilliseconds(0),
        )
        val probedOption = AcpConfigOption(
            id = "mode",
            name = "Mode",
            currentValue = "plan",
            options = listOf(AcpConfigChoice("plan", "Plan"), AcpConfigChoice("code", "Code")),
        )
        var clients = listOf(client, client.copy(id = "offline", name = "Offline client", online = false),
            client.copy(id = "other-host", environmentId = "env-2"))
        val probes = mutableListOf<Pair<String, String>>()
        val acpPort = object : NewSessionAcpClientsPort {
            override fun reportFailure(failure: Throwable) = throw failure
            override suspend fun listClientConfigs() = clients
            override suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String) =
                client.copy(cachedConfigOptions = listOf(probedOption)).also { probes += clientConfigId to cwd }
        }
        val model = OpenAiModelId("gpt-6.2-astra")
        val providerEntry = ProviderCatalogEntry(
            provider = ProviderSummary(
                id = "prov-1",
                label = "Relay",
                protocol = ProviderProtocol.CodexApi,
                capabilities = setOf(ProviderCapability.Llm),
                compactionStrategy = ProviderCompactionStrategy.Disabled,
                updatedAt = Instant.fromEpochMilliseconds(0),
            ),
            baseModels = listOf(BuiltInModelCatalog.single { it.slug == model }),
            catalogStatus = ModelCatalogStatus(ModelCatalogSource.Remote, 1),
        )
        val draft = FakeDraftPort(
            environments = MutableStateFlow(listOf(env)),
            providerCatalog = MutableStateFlow(listOf(providerEntry)),
        )
        val openedSession = FakePersistedSession(
            agentId = AgentId(42),
            initialSettings = KodexAgentSettings(
                cwd = AgentCwd("env-1", "/repo"),
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp-1", mapOf("mode" to "code"))),
            ),
        )
        val registry = FakeSessionRegistry(mapOf(AgentId(42) to openedSession))
        val factory = DefaultNewSessionViewModelFactory(
            createDraft = { _, _ -> draft },
            models = MutableStateFlow(emptyList()),
            sessions = registry,
            scope = backgroundScope,
            acpClients = acpPort,
        )
        val newSession = factory.create(NewSessionViewModelArguments(initialWorkingDirectory = "/repo", initialEnvironmentId = "env-1"))
        try {
            runCurrent()
            assertEquals(listOf(providerEntry), newSession.providerCatalog.value)

            val runtime = newSession.runtimeConfiguration
            runtime.updateModelConfiguration("prov-1", model, ReasoningEffort.High, ServiceTier.Fast)
            assertEquals(AgentProviderSelection.Responses("prov-1", model, ReasoningEffort.High, ServiceTier.Fast),
                newSession.settings.value.providerConfig)
            assertNull((draft.defaults.providerConfig as AgentProviderSelection.Responses).providerId)
            newSession.updateWorkingDirectory("/repo")
            assertTrue(probes.isEmpty())
            runtime.select(RuntimeMenuSelection.AcpConfiguration("acp-1", emptyMap()))
            runCurrent()
            assertEquals(listOf("acp-1" to "/repo"), probes)
            assertEquals(listOf(probedOption), assertIs<RuntimeRunnerConfiguration.Acp>(runtime.state.value.runner).configOptions)
            runtime.select(RuntimeMenuSelection.AcpConfiguration("acp-1", mapOf("mode" to "code")))

            val revision = newSession.composer.update("hello acp")
            clients = clients.map { it.copy(online = false) }
            newSession.refreshAcpClients()
            runCurrent()
            assertContains(assertNotNull(newSession.submissionBlock.value), SelectProviderToSend)
            assertNull(newSession.submit(revision))
            assertEquals("hello acp", newSession.composer.state.value.text)
            clients = clients.map { if (it.id == "acp-1") it.copy(online = true) else it }
            newSession.refreshAcpClients()
            runCurrent()
            val created = newSession.submit(revision)
            assertSame(openedSession, created)
            assertEquals(AgentProviderConfig.Acp("acp-1", mapOf("mode" to "code")), draft.lastProvider)
        } finally {
            newSession.close()
        }
    }

    @Test
    fun openAgentWorkingDirectoryPopupStagesAnIncompatibleAcpMoveAndReopensAtTheStagedWorkspace() = runTest {
        val env = EnvironmentDescriptor(
            environmentId = EnvironmentId("env-1"),
            displayName = "Local",
            osPlatform = OsPlatform.Macos,
            hostname = "local",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
        )
        val acpClient = AcpClientConfig(
            id = "acp-1",
            name = "Claude",
            environmentId = "env-1",
            environmentName = "Local",
            command = "claude",
            online = true,
            updatedAt = Instant.fromEpochMilliseconds(0),
        )
        var listCalls = 0
        val acpPort = object : NewSessionAcpClientsPort {
            override fun reportFailure(failure: Throwable) = throw failure
            override suspend fun listClientConfigs(): List<AcpClientConfig> {
                listCalls++
                return listOf(acpClient)
            }
            override suspend fun probeClientConfigOptions(clientConfigId: String, cwd: String) = acpClient
        }
        val draft = FakeDraftPort(
            environments = MutableStateFlow(listOf(env, env.copy(environmentId = EnvironmentId("env-2"), displayName = "Remote"))),
            initialDefaults = KodexNewSessionSettings(
                providerConfig = AgentProviderSelection.Responses(
                    providerId = "prov-default",
                    model = OpenAiModelId("gpt-5.4"),
                    reasoningEffort = ReasoningEffort.High,
                    serviceTier = ServiceTier.Fast,
                ),
            ),
        )
        val rootSession = FakePersistedSession(
            agentId = AgentId(1),
            initialSettings = KodexAgentSettings(
                cwd = AgentCwd("env-1", "/workspace"),
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp-1", mapOf("mode" to "code"))),
            ),
        )
        val childTab = FakeAgentTab(
            agentId = AgentId(2),
            initialSettings = KodexAgentSettings(
                cwd = AgentCwd("env-1", "/workspace"),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("gpt-5.4"))),
            ),
        )
        val registry = FakeSessionRegistry(
            sessions = mapOf(AgentId(1) to rootSession),
            agents = mapOf(AgentId(1) to rootSession, AgentId(2) to childTab),
        )
        val vm = createApplicationViewModel(
            sessions = registry,
            newSessionFactory = DefaultNewSessionViewModelFactory(
                createDraft = { _, _ -> draft },
                models = MutableStateFlow(emptyList()),
                sessions = registry,
                scope = backgroundScope,
                acpClients = acpPort,
            ),
            settingsFactory = SettingsViewModelFactory { error("Unused") },
            loginFactory = OpenAiLoginViewModelFactory { error("Unused") },
            createDirectoryPicker = { path, envId -> FakeDirectoryPicker(path, envId) },
            newSessionArguments = NewSessionViewModelArguments(initialWorkingDirectory = "/workspace", initialEnvironmentId = "env-1"),
            ownerScope = backgroundScope,
        )
        try {
            runCurrent()
            val opened = vm.openSession(AgentId(1))
            val agent = assertNotNull(opened.rootAgent.value) as FakeAgent
            val target = AgentPageActionTarget(opened, agent) { true }
            val beforeCalls = listCalls

            val popup = assertNotNull(vm.openAgentWorkingDirectoryPopup(target))
            runCurrent()
            assertEquals(beforeCalls, listCalls, "Browsing does not refresh the ACP catalog.")
            val picker = assertIs<WorkspaceDirectoryViewModel>(popup.viewModel)
            assertEquals("env-1", picker.draft.value.environmentId)
            assertEquals(listOf("env-1", "env-2"), picker.environments.value.map { it.environmentId.value })
            picker.chooseEnvironment("env-2")
            assertEquals("env-2", picker.draft.value.environmentId)
            assertTrue(picker.select(picker.picker, "/incompatible"))
            assertEquals(AgentCwd("env-2", "/incompatible"), agent.pendingWorkspace.value)
            assertEquals(AgentCwd("env-1", "/workspace"), agent.settings.value.cwd)
            val reopened = assertNotNull(vm.openAgentWorkingDirectoryPopup(target))
            val returnPicker = assertIs<WorkspaceDirectoryViewModel>(reopened.viewModel)
            assertEquals("env-2", returnPicker.draft.value.environmentId)
            returnPicker.chooseEnvironment("env-1")
            assertTrue(returnPicker.select(returnPicker.picker, "/acp-cwd"))
            assertNull(agent.pendingWorkspace.value)
            assertEquals("env-1", agent.reconfiguredEnvironmentId)
            assertEquals("/acp-cwd", agent.reconfiguredCwd)
            assertEquals(AgentProviderConfig.Acp("acp-1", mapOf("mode" to "code")), agent.reconfiguredRunner)

            // The child can select its own host without changing the root's configuration.
            val openedChild = vm.openAgent(AgentId(2))
            val childAgent = assertNotNull(openedChild.agent.value)
            val childPopup = assertNotNull(vm.openAgentWorkingDirectoryPopup(AgentPageActionTarget(openedChild, childAgent) { true }))
            val childPicker = assertIs<WorkspaceDirectoryViewModel>(childPopup.viewModel)
            childPicker.chooseEnvironment("env-2")
            assertTrue(childPicker.select(childPicker.picker, "/remote-child"))
            assertEquals(AgentCwd("env-2", "/remote-child"), childAgent.settings.value.cwd)
            assertEquals("test-provider", assertIs<AgentProviderConfig.Responses>(childAgent.settings.value.runner.providerConfig).providerId)
            assertEquals(AgentCwd("env-1", "/acp-cwd"), agent.settings.value.cwd)
        } finally {
            vm.shutdown()
        }
    }

    @Test
    fun enterChildFromHistoryAuthorizesDirectlyWithoutHistoryIndexAndRejectsStaleGeneration() = runTest {
        val parentId = AgentId(1)
        val childId = AgentId(2)
        val otherChildId = AgentId(3)
        val createdKey = HistoryRowKey(commitIndex = 4, ordinal = 1)
        val completedKey = HistoryRowKey(commitIndex = 9, ordinal = 0)
        val history = FakeMainHistory(
            generation = 5L,
            items = listOf(
                FakeHistoryMessage(createdKey, StableSubagentCreatedEvent(childId, "Worker", "inspect")),
                FakeHistoryMessage(completedKey, StableSubagentCompletedEvent(childId)),
            ),
        )
        val parent = FakePersistedSession(parentId, subagentSettings(), historyOverride = history)
        val child = FakeAgentTab(childId, subagentSettings())
        val openGate = CompletableDeferred<Unit>()
        var openChildGate: CompletableDeferred<Unit>? = null
        val released = mutableListOf<AgentId>()
        val registry = object : PersistedSessionViewModelRegistry {
            override suspend fun open(rootAgentId: AgentId) = parent
            override suspend fun openAgent(agentId: AgentId): AgentTabViewModel {
                check(agentId == childId) { "Unexpected openAgent($agentId)" }
                openChildGate?.let { gate ->
                    openGate.complete(Unit)
                    gate.await()
                }
                return child
            }
            override suspend fun releaseAgent(target: AgentTabViewModel) { released += target.agentId }
            override suspend fun release(rootAgentId: AgentId) = Unit
            override suspend fun archiveSession(rootAgentId: AgentId) = Unit
            override suspend fun unarchiveSession(rootAgentId: AgentId) = Unit
            override suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome) = Unit
            override suspend fun reopenAgent(agentId: AgentId) = Unit
            override suspend fun delete(rootAgentId: AgentId) = true
            override suspend fun shutdown() = Unit
        }
        val vm = createApplicationViewModel(
            sessions = registry,
            newSessionFactory = DefaultNewSessionViewModelFactory(
                { _, _ -> FakeDraftPort(testEnvironment()) }, MutableStateFlow(emptyList()), registry, backgroundScope,
            ),
            settingsFactory = SettingsViewModelFactory { error("Unused") },
            loginFactory = OpenAiLoginViewModelFactory { error("Unused") },
            createDirectoryPicker = { path, envId -> FakeDirectoryPicker(path, envId) },
            newSessionArguments = NewSessionViewModelArguments(),
            ownerScope = backgroundScope,
        )
        try {
            val openedParent = vm.openSession(parentId)
            val parentAgent = assertNotNull(openedParent.rootAgent.value)
            fun source() = AgentPageActionTarget(openedParent, parentAgent) { vm.navigation.value.selectedTab === openedParent }

            // Wrong child ID, wrong rowKey, or wrong generation are rejected without touching HistoryIndex.
            vm.enterChildFromHistory(source(), 5L, createdKey, otherChildId)
            vm.enterChildFromHistory(source(), 5L, HistoryRowKey(4, 0), childId)
            vm.enterChildFromHistory(source(), 4L, createdKey, childId)
            assertSame(openedParent, vm.navigation.value.selectedTab)

            // Valid creation row opens child without touching HistoryIndex (FakeAgent.historyIndex throws if accessed).
            vm.enterChildFromHistory(source(), 5L, createdKey, childId)
            assertSame(child, vm.navigation.value.selectedTab)
            assertEquals(parentId, vm.navigation.value.parentAgentIds[childId])

            // Valid completion row also authorizes directly from main history.
            assertTrue(vm.closeTab(child))
            assertSame(openedParent, vm.navigation.value.selectedTab)
            vm.enterChildFromHistory(source(), 5L, completedKey, childId)
            assertSame(child, vm.navigation.value.selectedTab)

            // Generation replacement during openAgent discards and releases the late child.
            assertTrue(vm.closeTab(child))
            released.clear()
            val proceed = CompletableDeferred<Unit>()
            openChildGate = proceed
            val opening = async { vm.enterChildFromHistory(source(), 5L, createdKey, childId) }
            runCurrent()
            openGate.await()
            history.replaceGeneration(6L)
            proceed.complete(Unit)
            opening.await()
            assertSame(openedParent, vm.navigation.value.selectedTab)
            assertEquals(listOf(childId), released)
        } finally {
            vm.shutdown()
        }
    }

    @Test
    fun catalogRenameArchiveUnarchiveAndDeleteIssueZeroIsCurrentRootProbes() = runTest {
        val rootId = AgentId(1)
        val root = FakePersistedSession(rootId, subagentSettings().copy(name = "Alpha"))
        var isCurrentRootCalls = 0
        val renamed = mutableListOf<Pair<AgentId, String>>()
        val archived = mutableListOf<AgentId>()
        val unarchived = mutableListOf<AgentId>()
        val deleted = mutableListOf<AgentId>()
        val registry = object : PersistedSessionViewModelRegistry {
            override suspend fun open(rootAgentId: AgentId) = root
            override suspend fun openAgent(agentId: AgentId) = root
            override suspend fun releaseAgent(target: AgentTabViewModel) = Unit
            override suspend fun release(rootAgentId: AgentId) = Unit
            override suspend fun archiveSession(rootAgentId: AgentId) { archived += rootAgentId }
            override suspend fun unarchiveSession(rootAgentId: AgentId) { unarchived += rootAgentId }
            override suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome) = Unit
            override suspend fun reopenAgent(agentId: AgentId) = Unit
            override suspend fun delete(rootAgentId: AgentId): Boolean {
                deleted += rootAgentId
                return true
            }
            override suspend fun shutdown() = Unit
        }
        val catalogNonce = MutableStateFlow(1L)
        var lifecycle: SessionLifecycle = SessionLifecycle.Active
        val catalogPort = object : ApplicationSessionCatalog {
            override val environments = testEnvironment()
            override fun unifiedSessionCatalogNonce(): Flow<Long> = catalogNonce
            override suspend fun listSessionGroups(): List<UnifiedSessionGroupSummary> = listOf(
                UnifiedSessionGroupSummary(
                    environmentId = "env-1",
                    cwd = "/repo",
                    partitions = mapOf(
                        lifecycle.kind to UnifiedSessionGroupPartition(hasRunning = false, hasError = false, latestUpdatedAt = null),
                    ),
                ),
            )
            override suspend fun listSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage =
                UnifiedSessionGroupPage(
                    environmentId = query.environmentId,
                    entries = listOf(
                        UnifiedSessionEntry(
                            rootAgentId = rootId,
                            name = "Alpha",
                            cwd = "/repo",
                            environmentId = "env-1",
                            lifecycle = lifecycle,
                            running = false,
                            hasPendingAsk = false,
                            awaitingEvent = false,
                            hasError = false,
                            environmentOnline = true,
                            createdAt = null,
                            updatedAt = null,
                        ),
                    ),
                    hiddenCount = 0,
                )
            override suspend fun listTaskSessions(query: UnifiedTasksQuery) = UnifiedTasksSnapshot(emptyList())
            override suspend fun isCurrentRoot(id: AgentId): Boolean {
                isCurrentRootCalls++
                return true
            }
            override suspend fun open(id: AgentId, name: String?, environmentId: String) = root
            override suspend fun rename(id: AgentId, name: String) {
                renamed += id to name
            }
        }
        val vm = createApplicationViewModel(
            sessions = registry,
            newSessionFactory = DefaultNewSessionViewModelFactory(
                { _, _ -> FakeDraftPort(testEnvironment()) }, MutableStateFlow(emptyList()), registry, backgroundScope,
            ),
            settingsFactory = SettingsViewModelFactory { error("Unused") },
            loginFactory = OpenAiLoginViewModelFactory { error("Unused") },
            createDirectoryPicker = { path, envId -> FakeDirectoryPicker(path, envId) },
            newSessionArguments = NewSessionViewModelArguments(),
            ownerScope = backgroundScope,
            sessionGroups = catalogPort,
        )
        try {
            val catalog = assertNotNull(vm.sessionCatalog)
            val observer = backgroundScope.launch { catalog.observeGroups(flowOf(null)) { throw it } }
            try {
                runCurrent()
                catalog.rename(rootId)
                val renamePopup = assertIs<ApplicationPopupState.RenameSession>(vm.popup.value)
                renamePopup.viewModel.updateDraftName("Renamed")
                renamePopup.viewModel.rename()
                assertEquals(listOf(rootId to "Renamed"), renamed)
                assertEquals(0, isCurrentRootCalls, "Rename popup open and save must not probe G43 isCurrentRoot")

                catalog.setArchived(rootId, true)
                assertEquals(listOf(rootId), archived)
                lifecycle = SessionLifecycle.Archived(Instant.DISTANT_PAST)
                catalog.setShowArchived(true)
                catalogNonce.value++
                runCurrent()
                catalog.setArchived(rootId, false)
                assertEquals(listOf(rootId), unarchived)
                assertEquals(0, isCurrentRootCalls, "Archive and unarchive must not probe G43 isCurrentRoot")

                catalog.requestDelete(rootId)
                val deletePopup = assertIs<ApplicationPopupState.DeleteSession>(vm.popup.value)
                assertTrue(deletePopup.viewModel.delete())
                assertEquals(listOf(rootId), deleted)
                assertEquals(0, isCurrentRootCalls, "Delete popup and confirmation must not probe G43 isCurrentRoot")
            } finally {
                observer.cancel()
            }
        } finally {
            vm.shutdown()
        }
    }
}

private fun subagentSettings() = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))),
)

private fun subagent(
    id: Int, parent: Int? = 1, name: String? = null, status: TaskSessionStatus = TaskSessionStatus.Idle,
    completed: Boolean = false, hasError: Boolean = false,
    hasPendingAsk: Boolean = status == TaskSessionStatus.AwaitingReply,
    awaitingEvent: Boolean = status == TaskSessionStatus.AwaitingEvent,
) = SubagentSummary(
    agentId = AgentId(id),
    parentAgentId = parent?.let(::AgentId),
    rootAgentId = AgentId(1),
    name = name,
    cwd = subagentSettings().cwd,
    providerConfig = subagentSettings().runner.providerConfig,
    running = status == TaskSessionStatus.Running,
    hasPendingAsk = hasPendingAsk,
    awaitingEvent = awaitingEvent,
    completionStatus = AgentCompletionOutcome.Success.takeIf { completed && parent != null },
    updatedAt = null,
    online = true,
    hasError = hasError || status == TaskSessionStatus.Error,
)

private class TestSubagentsPort(private val load: suspend (AgentId, SubagentsQuery) -> SubagentsSnapshot) : SubagentsCatalogPort {
    val frames = MutableSharedFlow<SubagentsCatalogEvent>()
    val reads = mutableListOf<AgentId>()
    val queries = mutableListOf<SubagentsQuery>()
    override fun changes() = frames.onSubscription { emit(SubagentsCatalogEvent.Refresh) }
    override suspend fun listSubagents(agentId: AgentId, query: SubagentsQuery): SubagentsSnapshot {
        reads += agentId
        queries += query
        return load(agentId, query)
    }
}

private fun testEnvironment() = MutableStateFlow(listOf(EnvironmentDescriptor(
    environmentId = EnvironmentId("env-1"),
    displayName = "Local",
    osPlatform = OsPlatform.Macos,
    hostname = "local",
    capabilities = EnvironmentCapabilities(),
    status = EnvironmentStatus.Online,
)))

private fun sidebarApplication(
    registry: PersistedSessionViewModelRegistry,
    port: SubagentsCatalogPort,
    scope: kotlinx.coroutines.CoroutineScope,
) = createApplicationViewModel(
    sessions = registry,
    newSessionFactory = DefaultNewSessionViewModelFactory(
        createDraft = { _, _ -> FakeDraftPort(testEnvironment()) },
        models = MutableStateFlow(emptyList()),
        sessions = registry,
        scope = scope,
    ),
    settingsFactory = SettingsViewModelFactory { error("Unused") },
    loginFactory = OpenAiLoginViewModelFactory { error("Unused") },
    createDirectoryPicker = { path, envId -> FakeDirectoryPicker(path, envId) },
    newSessionArguments = NewSessionViewModelArguments(initialWorkingDirectory = "/repo", initialEnvironmentId = "env-1"),
    ownerScope = scope,
    subagents = port,
)

private class FakeDirectoryPicker(
    initialPath: String,
    override val environmentId: String,
) : DirectoryPickerViewModel {
    override val state = MutableStateFlow(
        DirectoryPickerState(
            loadState = DirectoryPickerLoadState.Ready(
                requestId = 1L,
                requestedDirectory = initialPath,
                directory = initialPath,
                children = emptyList(),
                parentDirectory = null,
                childNames = emptyMap(),
            ),
        ),
    )
    override val effects: Flow<DirectoryPickerEffect> = emptyFlow()
    override fun navigateTo(directory: String) = Unit
    override fun navigateUp() = Unit
    override fun updateFilter(query: String) = Unit
    override fun clearFilter() = Unit
    override fun retry() = Unit
    override fun confirm() = Unit
    override fun close() = Unit
}

private class FakeRuntimeConfiguration : RuntimeConfigurationViewModel {
    override val state = MutableStateFlow(
        RuntimeConfigurationState(
            runner = RuntimeRunnerConfiguration.Responses(
                model = OpenAiModelId("gpt-5.4"),
                reasoning = ReasoningEffort.Medium,
                tier = ServiceTier.Default,
                requestUserInputMode = RequestUserInputMode.AskUser,
            ),
            closed = false,
        ),
    )
    override val controls = MutableStateFlow<List<RuntimeMenuControl>>(emptyList())
    override suspend fun select(selection: RuntimeMenuSelection) = RuntimeConfigurationResult.Applied
    override fun submit(selection: RuntimeMenuSelection) = Unit
    override suspend fun updateModelConfiguration(providerId: String?, model: OpenAiModelId, effort: ReasoningEffort, tier: ServiceTier) =
        RuntimeConfigurationResult.Applied
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = Unit
    override suspend fun updateAcpConfigOption(configId: String, value: String) = Unit
    override fun close() = Unit
}

private class FakeComposer : ComposerViewModel {
    private val mutable = MutableStateFlow(ComposerState(ownerId = ComposerOwnerId("fake")))
    override val state = mutable.asStateFlow()
    override fun update(text: String, cursorOffset: Int): Long {
        val next = mutable.value.revision + 1
        mutable.value = mutable.value.copy(text = text, cursorOffset = cursorOffset, revision = next)
        return next
    }
    override fun clear(expectedRevision: Long): Boolean {
        if (mutable.value.revision != expectedRevision) return false
        mutable.value = mutable.value.copy(text = "", cursorOffset = 0, revision = expectedRevision + 1)
        return true
    }
    override suspend fun submit(expectedRevision: Long) = Unit
    override fun close() { mutable.value = mutable.value.copy(lifecycle = ComposerLifecycle.Closed) }
}

private class FakeDraftPort(
    override val environments: MutableStateFlow<List<EnvironmentDescriptor>>,
    override val providerCatalog: MutableStateFlow<List<ProviderCatalogEntry>> = MutableStateFlow(emptyList()),
    initialDefaults: KodexNewSessionSettings = KodexNewSessionSettings(),
    private val afterOpen: suspend () -> Unit = {},
) : NewSessionDraftPort {
    var defaults = initialDefaults
    override val composer = FakeComposer()
    override val environmentId = MutableStateFlow(environments.value.firstOrNull()?.environmentId?.value.orEmpty())
    private var cwd = AgentCwd(environmentId.value, "/workspace")
    private var provider: AgentProviderSelection? = null
    private val mutableSettings = MutableStateFlow(project())
    override val settings = mutableSettings.asStateFlow()
    var lastProvider: AgentProviderSelection? = null

    private fun project() = io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings(
        cwd = cwd,
        providerSelection = provider?.let { DraftProviderSelection.Selected(it) } ?: DraftProviderSelection.Unselected,
        requestUserInputMode = defaults.requestUserInputMode,
    )

    override suspend fun <F> editDefaults(
        select: (KodexNewSessionSettings) -> F,
        replace: (KodexNewSessionSettings) -> KodexNewSessionSettings,
    ) {
        defaults = replace(defaults)
        mutableSettings.value = project()
    }

    override fun updateWorkingDirectory(path: String) {
        cwd = cwd.copy(path = path)
        mutableSettings.value = project()
    }


    override fun selectProvider(expectedCwd: AgentCwd?, configuration: AgentProviderConfig) {
        check(expectedCwd == cwd)
        provider = when (configuration) {
            is AgentProviderConfig.Acp -> configuration
            is AgentProviderConfig.Responses -> configuration.toSelection()
        }
        mutableSettings.value = project()
    }

    override suspend fun <T> submit(
        expectedRevision: Long,
        canUseAcp: (AgentCwd, AgentProviderConfig.Acp) -> Boolean,
        open: suspend (AgentId) -> T,
    ): T? {
        val selected = provider ?: return null
        if (selected is AgentProviderConfig.Acp && !canUseAcp(cwd, selected)) return null
        lastProvider = selected
        val tab = open(AgentId(42))
        afterOpen()
        composer.clear(expectedRevision)
        return tab
    }

    override fun close() = composer.close()
}

private class FakeAgent(
    initialSettings: KodexAgentSettings,
    private val historyOverride: AgentHistoryViewModel? = null,
) : AgentViewModel {
    private val mutableSettings = MutableStateFlow(initialSettings)
    override val settings = mutableSettings.asStateFlow()
    override val pendingWorkspace = MutableStateFlow<AgentCwd?>(null)
    override val models = MutableStateFlow<List<ModelInfo>>(emptyList())
    override val composer = FakeComposer()
    override val history: AgentHistoryViewModel get() = historyOverride ?: error("Unused")
    override val historyIndex: HistoryIndexViewModel get() = error("Unused")
    override val runtimeConfiguration = FakeRuntimeConfiguration()
    override val requestUserInput: RequestUserInputViewModel get() = error("Unused")
    override val terminals: AgentTerminalRegistry get() = error("Unused")
    override val state = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.AssistantFinal)
    override val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
    override val head = MutableStateFlow(TimelineHead(RevertClock(0), 0))
    override val tokenCount = MutableStateFlow<Long?>(null)
    override val pendingSteer = MutableStateFlow<List<AgentCommit.Steerable>>(emptyList())
    override val historyAction = MutableStateFlow<AgentHistoryActionState>(AgentHistoryActionState.None)
    override val lifecycle = MutableStateFlow(AgentLifecycleState.Open)
    override val environmentId = MutableStateFlow(initialSettings.cwd.environmentId)
    override val coreSync = MutableStateFlow(AgentCoreSyncState.Ready)
    override fun cancelPendingWorkspace() { pendingWorkspace.value = null }

    var reconfiguredEnvironmentId: String? = null
    var reconfiguredCwd: String? = null
    var reconfiguredRunner: AgentProviderConfig? = null

    override suspend fun reconfigureExecution(
        targetCwd: AgentCwd,
        targetProviderConfig: AgentProviderConfig,
    ): KodexAgentSettings {
        reconfiguredEnvironmentId = targetCwd.environmentId
        reconfiguredCwd = targetCwd.path
        reconfiguredRunner = targetProviderConfig
        val updated = mutableSettings.value.copy(cwd = targetCwd, runner = AgentRunnerSettings.fresh(targetProviderConfig))
        mutableSettings.value = updated
        environmentId.value = targetCwd.environmentId
        return updated
    }

    override suspend fun updateWorkspace(
        expectedEnvironmentId: String,
        expectedWorkingDirectory: String,
        targetEnvironmentId: String,
        targetWorkingDirectory: String,
    ): AgentCwd {
        val current = settings.value
        check((pendingWorkspace.value ?: current.cwd) == AgentCwd(expectedEnvironmentId, expectedWorkingDirectory))
        val target = AgentCwd(targetEnvironmentId, targetWorkingDirectory)
        if (current.runner is AgentRunnerSettings.Acp && targetEnvironmentId != current.cwd.environmentId) {
            pendingWorkspace.value = target
            return target
        }
        pendingWorkspace.value = null
        return reconfigureExecution(target, current.runner.providerConfig).cwd
    }

    override suspend fun updateModel(model: OpenAiModelId) = Unit
    override suspend fun updateWorkingDirectory(workingDirectory: String) = Unit
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = Unit
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = Unit
    override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier) = Unit
    override fun resume() = Unit
    override fun cancel() = Unit
    override fun clearPending() = Unit
    override fun forceCompact() = Unit
    override fun requestHistoryRevert(untilExclusive: Int, expectedGeneration: Long) = 0L
    override suspend fun forkHistory(untilExclusive: Int, expectedGeneration: Long) = AgentId(0)
    override suspend fun revertHistory(untilExclusive: Int, expectedGeneration: Long) = Unit
    override fun dismissHistoryRevert(requestId: Long) = Unit
    override fun confirmHistoryRevert(requestId: Long) = Unit
    override fun close() = Unit
}

private class FakeAgentTab(
    override val agentId: AgentId,
    initialSettings: KodexAgentSettings,
) : AgentTabViewModel {
    private val backing = FakeAgent(initialSettings)
    override val name = MutableStateFlow(initialSettings.name.ifBlank { "Agent $agentId" })
    override val agent = MutableStateFlow<AgentViewModel?>(backing)
    override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
    override val environmentId = backing.environmentId
    override fun close() = Unit
}

private class FakePersistedSession(
    override val agentId: AgentId,
    initialSettings: KodexAgentSettings,
    historyOverride: AgentHistoryViewModel? = null,
) : PersistedSessionViewModel {
    private val backing = FakeAgent(initialSettings, historyOverride)
    override val name = MutableStateFlow(initialSettings.name.ifBlank { "Session $agentId" })
    override val settings = backing.settings
    override val models = backing.models
    override val rootAgent = MutableStateFlow<AgentViewModel?>(backing)
    override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(PersistedSessionLifecycleState.Open)
    override val environmentId = backing.environmentId
    override suspend fun updateModel(model: OpenAiModelId) = backing.updateModel(model)
    override suspend fun updateWorkingDirectory(workingDirectory: String) = backing.updateWorkingDirectory(workingDirectory)
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = backing.updateReasoningEffort(reasoningEffort)
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = backing.updateServiceTier(serviceTier)
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = backing.updateRequestUserInputMode(mode)
    override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier) =
        backing.updateModelConfiguration(model, reasoningEffort, serviceTier)
    override suspend fun rename(name: String) { this.name.value = name }
    override suspend fun readCreatedAt(): Instant? = null
    override suspend fun readUpdatedAt(): Instant? = null
    override suspend fun shutdown() = Unit
    override fun close() = Unit
}

private class FakeSessionRegistry(
    private val sessions: Map<AgentId, PersistedSessionViewModel>,
    private val agents: Map<AgentId, AgentTabViewModel> = sessions,
) : PersistedSessionViewModelRegistry {
    override suspend fun open(rootAgentId: AgentId) = sessions.getValue(rootAgentId)
    override suspend fun openAgent(agentId: AgentId) = agents.getValue(agentId)
    override suspend fun releaseAgent(target: AgentTabViewModel) = Unit
    override suspend fun release(rootAgentId: AgentId) = Unit
    override suspend fun archiveSession(rootAgentId: AgentId) = Unit
    override suspend fun unarchiveSession(rootAgentId: AgentId) = Unit
    override suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome) = Unit
    override suspend fun reopenAgent(agentId: AgentId) = Unit
    override suspend fun delete(rootAgentId: AgentId) = true
    override suspend fun shutdown() = Unit
}

private class FakeHistoryMessage(
    override val rowKey: HistoryRowKey,
    event: AgentCommit.ConversationMessage,
) : MessageHistoryItemViewModel {
    override val index: Int = rowKey.commitIndex
    override val state = MutableStateFlow<MessageHistoryItemState>(MessageHistoryItemState.Ready(event, Duration.ZERO))
    override suspend fun readTimestamp(): Instant? = null
}

private class FakeMainHistory(
    generation: Long,
    private val items: List<HistoryItemViewModel>,
) : AgentHistoryViewModel {
    private fun windowFor(gen: Long) = object : HistoryItemWindow {
        override val generation = gen
        override val size = items.size
        override val hasOlder = false
        override val hasNewer = false
        override fun peek(index: Int) = items[index]
        override fun get(index: Int) = items[index]
    }
    override val historyItems = MutableStateFlow<HistoryItemWindow>(windowFor(generation))
    override val loadState = MutableStateFlow<AgentHistoryLoadState>(AgentHistoryLoadState.Ready)
    override val pendingTools = MutableStateFlow<List<PendingRecord>>(emptyList())
    override val streamingItem = MutableStateFlow<HistoryStreamingItem?>(null)
    override val activeTurnDuration = MutableStateFlow<Duration?>(null)
    override val followsLatest = MutableStateFlow(true)
    override val pendingScrollEffect = MutableStateFlow<HistoryScrollEffect?>(null)
    fun replaceGeneration(next: Long) { historyItems.value = windowFor(next) }
    override fun reportViewport(window: HistoryItemWindow, visibleItems: List<HistoryItemViewModel>) = Unit
    override fun setFollowsLatest(window: HistoryItemWindow, followsLatest: Boolean) = Unit
    override fun acknowledgeScrollEffect(effect: HistoryScrollEffect) = Unit
    override fun contains(generation: Long, storageIndex: Int) = historyItems.value.generation == generation
    override fun requestScrollToLatest() = Unit
    override fun requestScrollToStorageIndex(storageIndex: Int) = Unit
    override fun close() = Unit
}
