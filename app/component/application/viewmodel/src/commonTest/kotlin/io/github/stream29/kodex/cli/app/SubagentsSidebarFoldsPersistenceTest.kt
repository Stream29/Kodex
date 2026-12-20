package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.application.contract.SubagentReads
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarManualFolds
import io.github.stream29.kodex.app.application.contract.SubagentsSidebarState
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.createAgentSummaryStore
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val subagentsSidebarFoldsPersistenceTest by testSuite {
    test("persists only collapsedEnvironments, respects onlyIfUntouched, and resets includeCompleted and idleLimit on reload") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val changes = MutableSharedFlow<Long>(replay = 1).apply { tryEmit(1L) }
            val envKeyRunning = TaskEnvironmentKey(TaskSessionStatus.Running, "env-1")
            val envKeyIdle = TaskEnvironmentKey(TaskSessionStatus.Idle, "env-2")
            val tab = StubAgentTab(AgentId(100))
            val reads = SubagentReads(
                changes = changes,
                environments = MutableStateFlow(emptyList<EnvironmentDescriptor>()),
                list = { parentId, _ ->
                    SubagentsSnapshot(
                        parent = null,
                        children = listOf(
                            SubagentSummary(
                                agentId = AgentId(101),
                                parentAgentId = parentId,
                                rootAgentId = parentId,
                                name = "Worker 1",
                                cwd = AgentCwd("env-1", "/repo"),
                                providerConfig = AgentProviderConfig.Acp("acp-1"),
                                state = AgentStateValue.Running(AgentStateValue.UserMessage),
                                updatedAt = Instant.parse("2026-12-20T12:00:00Z"),
                                online = true,
                            ),
                        ),
                    )
                },
            )

            val vm = SubagentsSidebarViewModelImpl(
                scope = scope,
                catalog = reads,
                store = createAgentSummaryStore(),
                selectedTab = { tab },
                resumeAgent = {},
                navigate = { _, _, _, _ -> false },
                initialFolds = SubagentsSidebarManualFolds(setOf(envKeyRunning)),
            )
            vm.setVisible(true)
            val ready = assertIs<SubagentsSidebarState.Ready>(vm.state.first { it is SubagentsSidebarState.Ready })
            assertEquals(setOf(envKeyRunning), ready.collapsedEnvironments)
            assertTrue(ready.includeCompleted)
            assertEquals(20, ready.idleLimit)
            assertNull(vm.localFoldsPersistence.value)

            // Changing includeCompleted or idleLimit must NEVER emit persistence or mark folds touched.
            vm.setIncludeCompleted(false)
            vm.showMoreIdle()
            assertNull(vm.localFoldsPersistence.value)

            // Restore while untouched updates collapsedEnvironments without modifying includeCompleted.
            vm.restoreManualFolds(
                SubagentsSidebarManualFolds(setOf(envKeyIdle)),
                onlyIfUntouched = true,
            )
            val afterRestore = assertIs<SubagentsSidebarState.Ready>(vm.state.value)
            assertEquals(setOf(envKeyIdle), afterRestore.collapsedEnvironments)
            assertEquals(false, afterRestore.includeCompleted)
            assertNull(vm.localFoldsPersistence.value)

            // User toggles an environment -> emits collapsedEnvironments and guards late restore.
            vm.toggleEnvironment(envKeyRunning)
            val persisted = vm.localFoldsPersistence.value
            assertEquals(SubagentsSidebarManualFolds(setOf(envKeyIdle, envKeyRunning)), persisted)

            vm.restoreManualFolds(
                SubagentsSidebarManualFolds(emptySet()),
                onlyIfUntouched = true,
            )
            assertEquals(
                setOf(envKeyIdle, envKeyRunning),
                assertIs<SubagentsSidebarState.Ready>(vm.state.value).collapsedEnvironments,
            )

            // Reloading from persisted folds resets includeCompleted to default true and idleLimit to 20.
            val reloaded = SubagentsSidebarViewModelImpl(
                scope = scope,
                catalog = reads,
                store = createAgentSummaryStore(),
                selectedTab = { tab },
                resumeAgent = {},
                navigate = { _, _, _, _ -> false },
                initialFolds = persisted,
            )
            reloaded.setVisible(true)
            val reloadedReady = assertIs<SubagentsSidebarState.Ready>(
                reloaded.state.first { it is SubagentsSidebarState.Ready },
            )
            assertEquals(setOf(envKeyIdle, envKeyRunning), reloadedReady.collapsedEnvironments)
            assertTrue(reloadedReady.includeCompleted)
            assertEquals(20, reloadedReady.idleLimit)
        } finally {
            scope.cancel()
            job.join()
        }
    }
}

private class StubAgentTab(override val agentId: AgentId) : AgentTabViewModel {
    override val agent: StateFlow<AgentViewModel?> = MutableStateFlow<AgentViewModel?>(null).asStateFlow()
    override val lifecycle: StateFlow<PersistedSessionLifecycleState> =
        MutableStateFlow(PersistedSessionLifecycleState.Open).asStateFlow()
    override val activated: Boolean = true
    override fun activate() = Unit
    override fun close() = Unit
    override suspend fun shutdown() = Unit
}
