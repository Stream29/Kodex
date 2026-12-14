@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogEvent
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogPort
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerEffect
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerLoadState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.DraftProviderSelection
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.newsession.NewSessionDraftPort
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class SubagentsSidebarAndTabActivationCoalescingTest {
    @Test
    fun sidebarDoesNotReadWithoutFrameStartsImmediatelyOnFirstFrameAndCoalescesSameConditionRefreshesAt250ms() = runTest {
        val rootTab = TrackingPersistedSession(AgentId(1))
        val frames = MutableSharedFlow<SubagentsCatalogEvent>()
        var inFlight = 0
        var maxConcurrency = 0
        var cancellations = 0
        val requests = mutableListOf<Pair<AgentId, SubagentsQuery>>()
        val gates = ArrayDeque<CompletableDeferred<SubagentsSnapshot>>()
        val port = object : SubagentsCatalogPort {
            override fun changes(): Flow<SubagentsCatalogEvent> = frames
            override suspend fun listSubagents(agentId: AgentId, query: SubagentsQuery): SubagentsSnapshot {
                requests += agentId to query
                inFlight++
                if (inFlight > maxConcurrency) maxConcurrency = inFlight
                val gate = CompletableDeferred<SubagentsSnapshot>()
                gates.addLast(gate)
                return try {
                    gate.await()
                } catch (cancelled: CancellationException) {
                    cancellations++
                    throw cancelled
                } finally {
                    inFlight--
                }
            }
        }
        val vm = buildApp(TrackingRegistry(mapOf(rootTab.agentId to rootTab)), port, backgroundScope)
        try {
            val sidebar = assertNotNull(vm.subagentsSidebar)
            vm.openSession(rootTab.agentId)
            sidebar.setVisible(true)
            runCurrent()

            // No catalog frame yet -> must stay Loading with zero reads.
            assertEquals(SubagentsSidebarState.Loading, sidebar.state.value)
            assertTrue(requests.isEmpty())

            // First frame triggers immediate read.
            frames.emit(SubagentsCatalogEvent.Refresh)
            runCurrent()
            assertEquals(1, requests.size)
            assertEquals(1, inFlight)

            // Same-condition Refreshes during in-flight read do NOT cancel or overlap.
            repeat(5) { frames.emit(SubagentsCatalogEvent.Refresh) }
            runCurrent()
            assertEquals(1, requests.size)
            assertEquals(1, maxConcurrency)
            assertEquals(0, cancellations)

            // Complete first read: 249ms later no trailing read yet; at 250ms exactly one trailing read starts.
            gates.removeFirst().complete(SubagentsSnapshot(listOf(sampleChild(10, "Initial")), null))
            runCurrent()
            val ready1 = assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            val collapsedKey = TaskEnvironmentKey(TaskSessionStatus.Idle, "env-1")
            sidebar.toggleEnvironment(collapsedKey)

            advanceTimeBy(249.milliseconds)
            runCurrent()
            assertEquals(1, requests.size)

            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(2, requests.size)
            assertEquals(0, cancellations)
            gates.removeFirst().complete(SubagentsSnapshot(listOf(sampleChild(11, "Updated")), null))
            runCurrent()
            val ready2 = assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            assertEquals(listOf(AgentId(11)), ready2.groups.flatMap { it.rows }.map { it.rootAgentId })
            assertEquals(setOf(collapsedKey), ready2.collapsedEnvironments)

            // Same query calls must NOT cancel an in-flight read or trigger a new read.
            frames.emit(SubagentsCatalogEvent.Refresh)
            advanceTimeBy(250.milliseconds)
            runCurrent()
            assertEquals(3, requests.size)
            sidebar.setIncludeCompleted(true)
            sidebar.showLessIdle()
            runCurrent()
            assertEquals(3, requests.size)
            assertEquals(0, cancellations)
            gates.removeFirst().complete(SubagentsSnapshot(listOf(sampleChild(11, "Updated")), null))
            runCurrent()
            assertEquals(ready1.includeCompleted, assertIs<SubagentsSidebarState.Ready>(sidebar.state.value).includeCompleted)
        } finally {
            vm.shutdown()
        }
    }

    @Test
    fun sidebarDiscardsStaleSuccessAndFailureAcrossTabSwitchABAHidingQueryChangesAndDisconnectWithImmediateRetry() = runTest {
        val tabA = TrackingPersistedSession(AgentId(1))
        val tabB = TrackingPersistedSession(AgentId(2))
        val frames = MutableSharedFlow<SubagentsCatalogEvent>()
        val activeGates = mutableMapOf<Pair<AgentId, Int?>, CompletableDeferred<SubagentsSnapshot>>()
        val calls = mutableListOf<Pair<AgentId, SubagentsQuery>>()
        var subscriptionCount = 0
        val port = object : SubagentsCatalogPort {
            override fun changes(): Flow<SubagentsCatalogEvent> {
                subscriptionCount++
                return frames
            }

            override suspend fun listSubagents(agentId: AgentId, query: SubagentsQuery): SubagentsSnapshot {
                calls += agentId to query
                val key = agentId to query.idleLimit
                val gate = CompletableDeferred<SubagentsSnapshot>()
                activeGates[key] = gate
                return withContext(NonCancellable) { gate.await() }
            }
        }
        val vm = buildApp(
            TrackingRegistry(mapOf(tabA.agentId to tabA, tabB.agentId to tabB)),
            port,
            backgroundScope,
        )
        try {
            val sidebar = assertNotNull(vm.subagentsSidebar)
            vm.openSession(tabA.agentId)
            sidebar.setVisible(true)
            runCurrent()
            frames.emit(SubagentsCatalogEvent.Refresh)
            runCurrent()
            val oldTabAGate = assertNotNull(activeGates[tabA.agentId to 20])

            // A -> B -> A: old A read finishing late (success) must NOT overwrite fresh A state.
            vm.openSession(tabB.agentId)
            runCurrent()
            frames.emit(SubagentsCatalogEvent.Refresh)
            runCurrent()
            val tabBGate = assertNotNull(activeGates[tabB.agentId to 20])
            vm.selectTab(tabA)
            runCurrent()
            frames.emit(SubagentsCatalogEvent.Refresh)
            runCurrent()
            val newTabAGate = assertNotNull(activeGates[tabA.agentId to 20])
            newTabAGate.complete(SubagentsSnapshot(listOf(sampleChild(100, "Fresh A")), null))
            runCurrent()
            assertEquals(
                listOf(AgentId(100)),
                assertIs<SubagentsSidebarState.Ready>(sidebar.state.value).groups.flatMap { it.rows }.map { it.rootAgentId },
            )

            // Late success from old A and late failure from B must both be discarded.
            oldTabAGate.complete(SubagentsSnapshot(listOf(sampleChild(999, "Stale A")), null))
            tabBGate.completeExceptionally(IllegalStateException("Stale B failure"))
            runCurrent()
            val afterLate = assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            assertEquals(listOf(AgentId(100)), afterLate.groups.flatMap { it.rows }.map { it.rootAgentId })
            assertNull(afterLate.failure)

            // Real query change Q1 (20) -> Q2 (45) -> Q1 (20) starts immediately without waiting for old transport.
            sidebar.showMoreIdle()
            runCurrent()
            val q45Gate = assertNotNull(activeGates[tabA.agentId to 45])
            sidebar.showLessIdle()
            runCurrent()
            val q20SecondGate = assertNotNull(activeGates[tabA.agentId to 20])
            q20SecondGate.complete(SubagentsSnapshot(listOf(sampleChild(101, "Current Q20")), null))
            runCurrent()
            q45Gate.complete(SubagentsSnapshot(listOf(sampleChild(404, "Stale Q45")), null))
            runCurrent()
            assertEquals(
                listOf(AgentId(101)),
                assertIs<SubagentsSidebarState.Ready>(sidebar.state.value).groups.flatMap { it.rows }.map { it.rootAgentId },
            )

            // Read failure surfaces in Ready.failure, and manual retry() skips 250ms window immediately.
            frames.emit(SubagentsCatalogEvent.Refresh)
            advanceTimeBy(250.milliseconds)
            runCurrent()
            val failingGate = assertNotNull(activeGates[tabA.agentId to 20])
            failingGate.completeExceptionally(IllegalStateException("Transient read boom"))
            runCurrent()
            val withError = assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            assertNotNull(withError.failure)
            val callsBeforeRetry = calls.size
            sidebar.retry()
            runCurrent()
            assertEquals(callsBeforeRetry + 1, calls.size, "Manual retry with active frame must bypass 250ms window")
            assertNotNull(activeGates[tabA.agentId to 20]).complete(SubagentsSnapshot(listOf(sampleChild(102, "Recovered")), null))
            runCurrent()
            val recovered = assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            assertNull(recovered.failure)
            assertEquals(listOf(AgentId(102)), recovered.groups.flatMap { it.rows }.map { it.rootAgentId })

            // Disconnect clears hasFrame; reconnecting Refresh triggers immediate read.
            frames.emit(SubagentsCatalogEvent.Disconnected)
            runCurrent()
            assertNotNull(assertIs<SubagentsSidebarState.Ready>(sidebar.state.value).failure)
            val callsBeforeReconnect = calls.size
            frames.emit(SubagentsCatalogEvent.Refresh)
            runCurrent()
            assertEquals(callsBeforeReconnect + 1, calls.size, "First frame after disconnect must read immediately")
            assertNotNull(activeGates[tabA.agentId to 20]).complete(SubagentsSnapshot(listOf(sampleChild(103, "Reconnected")), null))
            runCurrent()
            assertNull(assertIs<SubagentsSidebarState.Ready>(sidebar.state.value).failure)

            // Hiding closes sidebar and stops listening.
            sidebar.setVisible(false)
            runCurrent()
            assertEquals(SubagentsSidebarState.Closed, sidebar.state.value)
            assertEquals(0, frames.subscriptionCount.value)
            assertTrue(subscriptionCount >= 3)
        } finally {
            vm.shutdown()
        }

        // Separate cancellable transport check: tab switch, query change, disconnect, and hide each cancel in-flight read.
        var realCancellations = 0
        val cancellableFrames = MutableSharedFlow<SubagentsCatalogEvent>()
        val cancellablePort = object : SubagentsCatalogPort {
            override fun changes(): Flow<SubagentsCatalogEvent> = cancellableFrames
            override suspend fun listSubagents(agentId: AgentId, query: SubagentsQuery): SubagentsSnapshot {
                val wait = CompletableDeferred<SubagentsSnapshot>()
                return try {
                    wait.await()
                } catch (cancelled: CancellationException) {
                    realCancellations++
                    throw cancelled
                }
            }
        }
        val cancelVm = buildApp(
            TrackingRegistry(mapOf(tabA.agentId to tabA, tabB.agentId to tabB)),
            cancellablePort,
            backgroundScope,
        )
        try {
            val sidebar = assertNotNull(cancelVm.subagentsSidebar)
            cancelVm.openSession(tabA.agentId)
            sidebar.setVisible(true)
            runCurrent()
            cancellableFrames.emit(SubagentsCatalogEvent.Refresh)
            runCurrent()
            // 1. Tab switch cancels in-flight read.
            cancelVm.openSession(tabB.agentId)
            runCurrent()
            assertEquals(1, realCancellations)

            // 2. Real query change cancels in-flight read.
            cancellableFrames.emit(SubagentsCatalogEvent.Refresh)
            runCurrent()
            sidebar.showMoreIdle()
            runCurrent()
            assertEquals(2, realCancellations)

            // 3. Disconnect cancels in-flight read.
            cancellableFrames.emit(SubagentsCatalogEvent.Disconnected)
            runCurrent()
            assertEquals(3, realCancellations)

            // 4. Hiding cancels in-flight read after reconnect.
            cancellableFrames.emit(SubagentsCatalogEvent.Refresh)
            runCurrent()
            sidebar.setVisible(false)
            runCurrent()
            assertEquals(4, realCancellations)
        } finally {
            cancelVm.shutdown()
        }
    }

    @Test
    fun publishNavigationSynchronizesTabActivationDeactivatingOldBeforeActivatingNewAndHandlingBackgroundRestore() = runTest {
        val log = mutableListOf<String>()
        val root1 = TrackingPersistedSession(AgentId(1), log)
        val root2 = TrackingPersistedSession(AgentId(2), log)
        val child3 = TrackingAgentTab(AgentId(3), log)
        val registry = TrackingRegistry(
            sessions = mapOf(root1.agentId to root1, root2.agentId to root2),
            agents = mapOf(root1.agentId to root1, root2.agentId to root2, child3.agentId to child3),
        )
        val vm = buildAppImpl(registry, null, backgroundScope)
        try {
            // 1. Batch restore: root1 selected, root2 and child3 restored as background tabs.
            vm.publishNavigation(
                ApplicationNavigationState(
                    tabs = listOf(
                        ApplicationTab.BuiltInAgent(root1),
                        ApplicationTab.BuiltInAgent(root2),
                        ApplicationTab.BuiltInAgent(child3),
                    ),
                    selection = ApplicationTabSelection.SelectedTab(0),
                ),
            )
            assertEquals(listOf("2:false", "3:false", "1:true"), log)
            log.clear()

            // 2. Re-publishing the exact same selection does NOT fire duplicate activation signals.
            vm.publishNavigation(vm.navigation.value.copy())
            assertTrue(log.isEmpty())

            // 3. Switching from root1 to child3 deactivates old BEFORE activating new.
            assertTrue(vm.selectTab(child3))
            assertEquals(listOf("1:false", "3:true"), log)
            log.clear()

            // 4. Returning to NewSession deactivates active tab (all tabs background).
            vm.openNewSession()
            assertEquals(listOf("3:false"), log)
            log.clear()

            // 5. Repeated openNewSession emits nothing.
            vm.openNewSession()
            assertTrue(log.isEmpty())

            // 6. Selecting root2 activates root2; closing root2 auto-selects neighbor child3 (old off, neighbor on).
            assertTrue(vm.selectTab(root2))
            assertEquals(listOf("2:true"), log)
            log.clear()

            assertTrue(vm.closeTab(root2))
            assertSame(child3, vm.navigation.value.selectedTab)
            assertEquals(listOf("2:false", "3:true"), log)
            log.clear()

            // 7. Closing background root1 does NOT touch currently active child3.
            assertTrue(vm.closeTab(root1))
            assertSame(child3, vm.navigation.value.selectedTab)
            assertTrue(log.isEmpty())

            // 8. Closing final tab deactivates it and returns to NewSession.
            assertTrue(vm.closeTab(child3))
            assertNull(vm.navigation.value.selectedTab)
            assertEquals(listOf("3:false"), log)
        } finally {
            vm.shutdown()
        }
    }
}

private fun sampleChild(id: Int, name: String) = SubagentSummary(
    agentId = AgentId(id),
    parentAgentId = AgentId(1),
    rootAgentId = AgentId(1),
    name = name,
    cwd = AgentCwd("env-1", "/repo"),
    providerConfig = AgentProviderConfig.Responses("p", OpenAiModelId("m")),
    running = false,
    hasPendingAsk = false,
    awaitingEvent = false,
    completionStatus = null,
    updatedAt = null,
    online = true,
    hasError = false,
)

private fun sampleSettings() = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("p", OpenAiModelId("m"))),
)

private fun buildApp(
    registry: PersistedSessionViewModelRegistry,
    port: SubagentsCatalogPort?,
    scope: kotlinx.coroutines.CoroutineScope,
) = createApplicationViewModel(
    sessions = registry,
    newSessionFactory = DefaultNewSessionViewModelFactory(
        createDraft = { _, _ -> MinimalDraftPort() },
        models = MutableStateFlow(emptyList()),
        sessions = registry,
        scope = scope,
    ),
    settingsFactory = SettingsViewModelFactory { error("Unused") },
    loginFactory = OpenAiLoginViewModelFactory { error("Unused") },
    createDirectoryPicker = { path, envId -> MinimalDirectoryPicker(path, envId) },
    newSessionArguments = NewSessionViewModelArguments(initialWorkingDirectory = "/repo", initialEnvironmentId = "env-1"),
    ownerScope = scope,
    subagents = port,
)

private fun buildAppImpl(
    registry: PersistedSessionViewModelRegistry,
    port: SubagentsCatalogPort?,
    scope: kotlinx.coroutines.CoroutineScope,
): ApplicationViewModelImpl = ApplicationViewModelImpl(
    sessions = registry,
    newSessionFactory = DefaultNewSessionViewModelFactory(
        createDraft = { _, _ -> MinimalDraftPort() },
        models = MutableStateFlow(emptyList()),
        sessions = registry,
        scope = scope,
    ),
    settingsFactory = SettingsViewModelFactory { error("Unused") },
    loginFactory = OpenAiLoginViewModelFactory { error("Unused") },
    createDirectoryPicker = { path, envId -> MinimalDirectoryPicker(path, envId) },
    newSessionArguments = NewSessionViewModelArguments(initialWorkingDirectory = "/repo", initialEnvironmentId = "env-1"),
    ownerScope = scope,
    subagents = port,
)

private open class TrackingAgentTab(
    override val agentId: AgentId,
    private val activationLog: MutableList<String>? = null,
) : AgentTabViewModel {
    override val name: StateFlow<String> = MutableStateFlow("Agent #$agentId")
    override val agent: StateFlow<AgentViewModel?> = MutableStateFlow(null)
    override val lifecycle: StateFlow<PersistedSessionLifecycleState> = MutableStateFlow(PersistedSessionLifecycleState.Open)

    override fun setActive(active: Boolean) {
        activationLog?.add("${agentId.value}:$active")
    }

    override fun close() = Unit
}

private class TrackingPersistedSession(
    agentId: AgentId,
    activationLog: MutableList<String>? = null,
) : TrackingAgentTab(agentId, activationLog), PersistedSessionViewModel {
    override val rootAgent: StateFlow<AgentViewModel?> = super<TrackingAgentTab>.agent
    override val agent: StateFlow<AgentViewModel?> get() = rootAgent
    override val settings: StateFlow<KodexAgentSettings> = MutableStateFlow(sampleSettings())
    override val models: StateFlow<List<ModelInfo>> = MutableStateFlow(emptyList())
    override suspend fun rename(name: String) = Unit
    override suspend fun readCreatedAt(): Instant? = null
    override suspend fun readUpdatedAt(): Instant? = null
    override suspend fun updateModel(model: OpenAiModelId) = Unit
    override suspend fun updateWorkingDirectory(workingDirectory: String) = Unit
    override suspend fun updateReasoningEffort(reasoningEffort: ReasoningEffort) = Unit
    override suspend fun updateServiceTier(serviceTier: ServiceTier) = Unit
    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) = Unit
    override suspend fun updateModelConfiguration(model: OpenAiModelId, reasoningEffort: ReasoningEffort, serviceTier: ServiceTier) = Unit
    override suspend fun shutdown() = Unit
}

private class TrackingRegistry(
    private val sessions: Map<AgentId, PersistedSessionViewModel>,
    private val agents: Map<AgentId, AgentTabViewModel> = sessions,
) : PersistedSessionViewModelRegistry {
    override suspend fun open(rootAgentId: AgentId): PersistedSessionViewModel = sessions.getValue(rootAgentId)
    override suspend fun openAgent(agentId: AgentId): AgentTabViewModel = agents.getValue(agentId)
    override suspend fun release(rootAgentId: AgentId) = Unit
    override suspend fun releaseAgent(target: AgentTabViewModel) = Unit
    override suspend fun archiveSession(rootAgentId: AgentId) = Unit
    override suspend fun unarchiveSession(rootAgentId: AgentId) = Unit
    override suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome) = Unit
    override suspend fun reopenAgent(agentId: AgentId) = Unit
    override suspend fun delete(rootAgentId: AgentId): Boolean = true
    override suspend fun shutdown() = Unit
}

private class MinimalDirectoryPicker(
    initialPath: String,
    override val environmentId: String,
) : DirectoryPickerViewModel {
    override val state: StateFlow<DirectoryPickerState> = MutableStateFlow(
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

private class MinimalComposer : ComposerViewModel {
    private val mutable = MutableStateFlow(ComposerState(ownerId = ComposerOwnerId("minimal")))
    override val state: StateFlow<ComposerState> = mutable.asStateFlow()
    override fun update(text: String, cursorOffset: Int): Long {
        val next = mutable.value.revision + 1
        mutable.value = mutable.value.copy(text = text, cursorOffset = cursorOffset, revision = next)
        return next
    }

    override fun clear(expectedRevision: Long): Boolean = true
    override suspend fun submit(expectedRevision: Long) = Unit
    override fun close() {
        mutable.value = mutable.value.copy(lifecycle = ComposerLifecycle.Closed)
    }
}

private class MinimalDraftPort : NewSessionDraftPort {
    override val environments: StateFlow<List<EnvironmentDescriptor>> = MutableStateFlow(emptyList())
    override val providerCatalog: StateFlow<List<ProviderCatalogEntry>> = MutableStateFlow(emptyList())
    override val composer: ComposerViewModel = MinimalComposer()
    override val environmentId: StateFlow<String> = MutableStateFlow("")
    override val settings: StateFlow<NewSessionDraftSettings> = MutableStateFlow(
        NewSessionDraftSettings(
            cwd = AgentCwd("env-1", "/repo"),
            providerSelection = DraftProviderSelection.Unselected,
            requestUserInputMode = RequestUserInputMode.AskUser,
        ),
    )

    override suspend fun <F> editDefaults(
        select: (KodexNewSessionSettings) -> F,
        replace: (KodexNewSessionSettings) -> KodexNewSessionSettings,
    ) = Unit

    override fun updateWorkingDirectory(path: String) = Unit
    override fun selectProvider(expectedCwd: AgentCwd?, configuration: AgentProviderConfig) = Unit
    override suspend fun <T> submit(
        expectedRevision: Long,
        canUseAcp: (AgentCwd, AgentProviderConfig.Acp) -> Boolean,
        open: suspend (AgentId) -> T,
    ): T? = null

    override fun close() = composer.close()
}
