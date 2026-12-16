@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogEvent
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogPort
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerEffect
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerLoadState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.session.contract.DraftProviderSelection
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabRegistry
import io.github.stream29.kodex.app.session.contract.AgentTabRole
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class SubagentsSidebarAndTabActivationCoalescingTest {
    @Test
    fun sidebarReadsBeforeFirstFrameCoversTheGapAt250msAndReusesHotReplay() = runTest {
        val rootTab = TrackingAgentTab(AgentId(1))
        val frames = MutableSharedFlow<SubagentsCatalogEvent>(replay = 1)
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
        val vm = buildApp(FakeSessionRegistry(mapOf(rootTab.agentId to rootTab)), port, backgroundScope)
        try {
            val sidebar = assertNotNull(vm.subagentsSidebar)
            vm.openSession(rootTab.agentId)
            sidebar.setVisible(true)
            runCurrent()

            // G106 starts even if the subscription is still waiting for its first frame.
            assertEquals(SubagentsSidebarState.Loading, sidebar.state.value)
            assertEquals(1, requests.size)
            assertEquals(1, inFlight)

            // Same-condition Refreshes during in-flight read do NOT cancel or overlap.
            repeat(5) { frames.emit(SubagentsCatalogEvent.Refresh(it + 1L)) }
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
            frames.emit(SubagentsCatalogEvent.Refresh(6L))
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
            sidebar.setVisible(false)
            runCurrent()
            sidebar.setVisible(true)
            assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            advanceTimeBy(251.milliseconds)
            runCurrent()
            assertEquals(3, requests.size)
            sidebar.setVisible(false)
            runCurrent()
            frames.emit(SubagentsCatalogEvent.Refresh(7L))
            sidebar.setVisible(true)
            assertIs<SubagentsSidebarState.Ready>(sidebar.state.value)
            runCurrent()
            assertEquals(4, requests.size)
            gates.removeFirst().complete(SubagentsSnapshot(emptyList(), null))
        } finally {
            vm.shutdown()
        }
    }

    @Test
    fun sidebarDiscardsStaleSuccessAndFailureAcrossTabSwitchABAHidingQueryChangesAndDisconnectWithImmediateRetry() = runTest {
        val tabA = TrackingAgentTab(AgentId(1))
        val tabB = TrackingAgentTab(AgentId(2))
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
            FakeSessionRegistry(mapOf(tabA.agentId to tabA, tabB.agentId to tabB)),
            port,
            backgroundScope,
        )
        try {
            val sidebar = assertNotNull(vm.subagentsSidebar)
            vm.openSession(tabA.agentId)
            sidebar.setVisible(true)
            runCurrent()
            frames.emit(SubagentsCatalogEvent.Refresh(1L))
            runCurrent()
            val oldTabAGate = assertNotNull(activeGates[tabA.agentId to 20])

            // A -> B -> A: old A read finishing late (success) must NOT overwrite fresh A state.
            vm.openSession(tabB.agentId)
            runCurrent()
            frames.emit(SubagentsCatalogEvent.Refresh(2L))
            runCurrent()
            val tabBGate = assertNotNull(activeGates[tabB.agentId to 20])
            vm.selectTab(tabA)
            runCurrent()
            frames.emit(SubagentsCatalogEvent.Refresh(3L))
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
            frames.emit(SubagentsCatalogEvent.Refresh(4L))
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

            // Reconnection starts a new worker immediately.
            frames.emit(SubagentsCatalogEvent.Disconnected)
            runCurrent()
            assertNotNull(assertIs<SubagentsSidebarState.Ready>(sidebar.state.value).failure)
            val callsBeforeReconnect = calls.size
            frames.emit(SubagentsCatalogEvent.Refresh(5L))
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
            FakeSessionRegistry(mapOf(tabA.agentId to tabA, tabB.agentId to tabB)),
            cancellablePort,
            backgroundScope,
        )
        try {
            val sidebar = assertNotNull(cancelVm.subagentsSidebar)
            cancelVm.openSession(tabA.agentId)
            sidebar.setVisible(true)
            runCurrent()
            cancellableFrames.emit(SubagentsCatalogEvent.Refresh(1L))
            runCurrent()
            // 1. Tab switch cancels in-flight read.
            cancelVm.openSession(tabB.agentId)
            runCurrent()
            assertEquals(1, realCancellations)

            // 2. Real query change cancels in-flight read.
            cancellableFrames.emit(SubagentsCatalogEvent.Refresh(2L))
            runCurrent()
            sidebar.showMoreIdle()
            runCurrent()
            assertEquals(2, realCancellations)

            // Disconnect cancels in-flight read.
            cancellableFrames.emit(SubagentsCatalogEvent.Disconnected)
            runCurrent()
            assertEquals(3, realCancellations)

            // Hiding cancels in-flight read after reconnect.
            cancellableFrames.emit(SubagentsCatalogEvent.Refresh(3L))
            runCurrent()
            sidebar.setVisible(false)
            runCurrent()
            assertEquals(4, realCancellations)
        } finally {
            cancelVm.shutdown()
        }
    }

    @Test
    fun restorePublishesAll32TabsAndActivatesOnlySelectionWhileOneMetadataBatchIsInFlight() = runTest {
        val log = mutableListOf<String>()
        val tabs = List(32) { TrackingAgentTab(AgentId(it + 1), log, AgentTabRole.Resolving) }
        val selected = tabs[17]
        val background = tabs - selected
        val batch = CompletableDeferred<List<AgentTabViewModel>>()
        val registry = RestoreRegistry(tabs, batch)
        val vm = buildApp(registry, null, backgroundScope)
        try {
            val ids = tabs.map { it.agentId }
            vm.restoreTabs(vm.navigation.value, ids, selected.agentId)
            runCurrent()
            val restored = vm.navigation.value
            assertEquals(tabs, restored.builtInTabs)
            assertSame(selected, restored.selectedTab)
            assertNull(restored.selectedRootAgentId)
            assertNull(restored.selectedSession)
            assertEquals(ids, registry.created)
            assertEquals(background, registry.batches.single())
            assertEquals(listOf("18:true"), log)
            assertTrue(background.all { it.lifecycle.subscriptionCount.value == 0 && it.role.subscriptionCount.value == 0 })

            log.clear()
            val closed = tabs.first()
            val activated = tabs.last()
            assertTrue(vm.closeTab(closed))
            assertEquals(listOf(closed), registry.released.toList())
            assertTrue(vm.selectTab(activated))
            assertSame(activated, vm.navigation.value.selectedTab)
            assertEquals(listOf("18:false", "32:true"), log)
            assertFalse(batch.isCompleted)
            activated.role.value = AgentTabRole.Subagent(selected.agentId, selected.agentId)
            val missing = tabs[2]
            val runningChild = tabs[3]
            runningChild.role.value = AgentTabRole.Subagent(selected.agentId, selected.agentId)
            runningChild.running.value = true
            selected.role.value = AgentTabRole.Root
            batch.complete(listOf(missing))
            runCurrent()
            assertEquals(tabs - closed - missing, vm.navigation.value.builtInTabs)
            assertEquals(listOf(closed, missing), registry.released.toList())
            assertSame(activated, vm.navigation.value.selectedTab)
            assertEquals(selected.agentId, vm.navigation.value.parentAgentIds[activated.agentId])
            assertEquals(selected.agentId, vm.navigation.value.selectedRootAgentId)
            assertFalse(vm.canDeleteOpenRoot(selected.agentId))
            runningChild.running.value = false
            assertTrue(vm.canDeleteOpenRoot(selected.agentId))
            assertEquals(1, registry.batches.size)
            assertEquals(listOf("18:false", "32:true"), log)
        } finally {
            batch.cancel()
            vm.shutdown()
        }
        runCurrent()
        assertTrue(tabs.all { it.lifecycle.subscriptionCount.value == 0 && it.role.subscriptionCount.value == 0 })
    }

    @Test
    fun restoreKeepsNewSessionUntilActivationAndOnlyPrunesAuthoritativeMissingTabs() = runTest {
        val log = mutableListOf<String>()
        val tabs = List(2) { TrackingAgentTab(AgentId(it + 1), log, AgentTabRole.Resolving) }
        val registry = RestoreRegistry(tabs, CompletableDeferred(emptyList()))
        val vm = buildApp(registry, null, backgroundScope)
        try {
            val before = vm.navigation.value
            val ids = tabs.map { it.agentId }
            vm.restoreTabs(before, ids, null)
            runCurrent()
            assertEquals(ApplicationTabSelection.NewSession, vm.navigation.value.selection)
            assertEquals(tabs, registry.batches.single())
            assertTrue(log.isEmpty())
            assertTrue(vm.selectTab(tabs.first()))
            vm.restoreTabs(before, ids, tabs.last().agentId)
            runCurrent()
            assertSame(tabs.first(), vm.navigation.value.selectedTab)
            assertEquals(ids, registry.created)
            tabs.first().lifecycle.value = PersistedSessionLifecycleState.Failed("disconnected", retryable = true)
            runCurrent()
            assertSame(tabs.first(), vm.navigation.value.selectedTab)
            tabs.first().lifecycle.value = PersistedSessionLifecycleState.Loading
            runCurrent()
            tabs.first().lifecycle.value = PersistedSessionLifecycleState.Failed("missing", notFound = true)
            runCurrent()
            assertEquals(listOf(tabs.first()), registry.released.toList())
            assertSame(tabs.last(), vm.navigation.value.selectedTab)
            assertEquals(listOf("1:true", "1:false", "2:true"), log)
        } finally {
            vm.shutdown()
        }
    }

    @Test
    fun publishNavigationSynchronizesTabActivationDeactivatingOldBeforeActivatingNewAndHandlingBackgroundRestore() = runTest {
        val log = mutableListOf<String>()
        val root1 = TrackingAgentTab(AgentId(1), log)
        val root2 = TrackingAgentTab(AgentId(2), log)
        val child3 = TrackingAgentTab(AgentId(3), log, AgentTabRole.Subagent(root1.agentId, root1.agentId))
        val registry = FakeSessionRegistry(
            sessions = mapOf(root1.agentId to root1, root2.agentId to root2),
            agents = mapOf(root1.agentId to root1, root2.agentId to root2, child3.agentId to child3),
        )
        val vm = buildApp(registry, null, backgroundScope)
        try {
            val ids = listOf(root1.agentId, root2.agentId, child3.agentId)
            vm.restoreTabs(vm.navigation.value, ids, root1.agentId)
            assertEquals(listOf("1:true"), log)
            log.clear()

            assertTrue(vm.selectTab(root1))
            assertTrue(log.isEmpty())

            // Switching from root1 to child3 deactivates old BEFORE activating new.
            assertTrue(vm.selectTab(child3))
            assertEquals(listOf("1:false", "3:true"), log)
            log.clear()

            // Returning to NewSession deactivates active tab (all tabs background).
            vm.openNewSession()
            assertEquals(listOf("3:false"), log)
            log.clear()

            // Repeated openNewSession emits nothing.
            vm.openNewSession()
            assertTrue(log.isEmpty())

            // Selecting root2 activates root2; closing root2 auto-selects neighbor child3 (old off, neighbor on).
            assertTrue(vm.selectTab(root2))
            assertEquals(listOf("2:true"), log)
            log.clear()

            assertTrue(vm.closeTab(root2))
            assertSame(child3, vm.navigation.value.selectedTab)
            assertEquals(listOf("2:false", "3:true"), log)
            log.clear()

            // Closing background root1 does NOT touch currently active child3.
            assertTrue(vm.closeTab(root1))
            assertSame(child3, vm.navigation.value.selectedTab)
            assertTrue(log.isEmpty())

            // Closing final tab deactivates it and returns to NewSession.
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
    registry: AgentTabRegistry,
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

private class RestoreRegistry(
    tabs: List<TrackingAgentTab>,
    private val batch: CompletableDeferred<List<AgentTabViewModel>>,
) : AgentTabRegistry by FakeSessionRegistry(emptyMap()) {
    private val byId = tabs.associateBy { it.agentId }
    val created = mutableListOf<AgentId>()
    val batches = mutableListOf<List<AgentTabViewModel>>()
    val released = mutableListOf<AgentTabViewModel>()

    override suspend fun dormant(agentId: AgentId): AgentTabViewModel {
        created += agentId
        return byId.getValue(agentId)
    }

    override suspend fun refreshDormant(tabs: List<AgentTabViewModel>): List<AgentTabViewModel> {
        batches += tabs.toList()
        return batch.await()
    }

    override suspend fun releaseAgent(target: AgentTabViewModel) {
        released += target
    }
}

private class TrackingAgentTab(
    override val agentId: AgentId,
    private val activationLog: MutableList<String>? = null,
    initialRole: AgentTabRole = AgentTabRole.Root,
) : AgentTabViewModel {
    override val role = MutableStateFlow(initialRole)
    override val running = MutableStateFlow(false)
    override val name: StateFlow<String> = MutableStateFlow("Agent #$agentId")
    override val agent: StateFlow<AgentViewModel?> = MutableStateFlow(null)
    override val lifecycle = MutableStateFlow<PersistedSessionLifecycleState>(
        if (initialRole == AgentTabRole.Resolving) PersistedSessionLifecycleState.Loading else PersistedSessionLifecycleState.Open,
    )

    override fun setActive(active: Boolean) {
        activationLog?.add("${agentId.value}:$active")
    }

    override fun close() = Unit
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
