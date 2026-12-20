package io.github.stream29.kodex.app.sessioncatalog

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val sessionCatalogFoldsPersistenceTest by testSuite {
    test("initialFolds populates the very first CatalogReadQuery.View with zero duplicate RPCs") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val reads = RecordingSessionGroupReads(sampleEntries())
            val actions = NoopSessionGroupActions(createAgentSummaryStore())
            val keyB = SessionGroupKey("env-b", "/work/b")
            val seed = SessionCatalogManualFolds(
                manualEnvironmentExpansion = mapOf("env-a" to false, "env-b" to true, " " to true),
                manualExpansion = mapOf(keyB to true, SessionGroupKey("env-a", "") to false),
            )

            val vm = createSessionGroupsViewModel(scope, reads, actions, initialFolds = seed)
            assertNull(vm.localFoldsPersistence.value)
            assertFalse(vm.state.value.showArchived)
            assertFalse(vm.state.value.showScheduled)
            assertEquals(mapOf("env-a" to false, "env-b" to true), vm.state.value.manualEnvironmentExpansion)
            assertEquals(mapOf(keyB to true), vm.state.value.manualExpansion)

            val focus = MutableStateFlow<SessionGroupFocus?>(null)
            val observeJob = scope.launch { vm.observeGroups(focus) { error("Unexpected failure: $it") } }
            vm.state.first { it.groups != null }
            delay(50)

            assertEquals(1, reads.viewQueries.size, "Expected exactly 1 CatalogReadQuery.View RPC on initial load")
            val firstQuery = reads.viewQueries.single()
            assertTrue(firstQuery.isValid())
            assertFalse(firstQuery.showArchived)
            assertFalse(firstQuery.showScheduled)
            assertEquals(
                listOf(EnvExpansion("env-a", false), EnvExpansion("env-b", true)),
                firstQuery.manualEnvironmentExpansion,
            )
            assertEquals(listOf(Expansion(keyB, true)), firstQuery.manualExpansion)
            assertTrue(firstQuery.pageLimits.isEmpty())
            assertNull(vm.localFoldsPersistence.value)

            observeJob.cancel()
            vm.close()
        } finally {
            scope.cancel()
            job.join()
        }
    }

    test("restoreManualFolds respects onlyIfUntouched, ignores transient flags, and avoids duplicate RPC when applied before observeGroups") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val reads = RecordingSessionGroupReads(sampleEntries())
            val actions = NoopSessionGroupActions(createAgentSummaryStore())
            val keyA = SessionGroupKey("env-a", "/work/a")
            val keyB = SessionGroupKey("env-b", "/work/b")

            val vm = createSessionGroupsViewModel(scope, reads, actions)
            vm.restoreManualFolds(
                SessionCatalogManualFolds(
                    manualEnvironmentExpansion = mapOf("env-a" to false),
                    manualExpansion = mapOf(keyB to true),
                ),
                onlyIfUntouched = true,
            )
            assertNull(vm.localFoldsPersistence.value)

            val observeJob = scope.launch {
                vm.observeGroups(MutableStateFlow(null)) { error("Unexpected failure: $it") }
            }
            vm.state.first { it.groups != null }
            delay(50)
            assertEquals(1, reads.viewQueries.size)
            assertEquals(listOf(EnvExpansion("env-a", false)), reads.viewQueries.single().manualEnvironmentExpansion)

            // Transient toggles and page limits must NEVER emit localFoldsPersistence.
            vm.setShowArchived(true)
            vm.setShowScheduled(true)
            vm.showMore(keyA)
            assertNull(vm.localFoldsPersistence.value)

            // Explicit user fold toggle emits ONLY manualEnvironmentExpansion and manualExpansion.
            vm.toggleEnvironment("env-a", focus = null)
            val persisted = assertNotNull(vm.localFoldsPersistence.value)
            assertEquals(mapOf("env-a" to true), persisted.manualEnvironmentExpansion)
            assertEquals(mapOf(keyB to true), persisted.manualExpansion)

            // Late restore with onlyIfUntouched = true must be discarded after user interaction.
            vm.restoreManualFolds(
                SessionCatalogManualFolds(
                    manualEnvironmentExpansion = mapOf("env-a" to false),
                    manualExpansion = mapOf(keyA to false),
                ),
                onlyIfUntouched = true,
            )
            assertEquals(mapOf("env-a" to true), vm.state.value.manualEnvironmentExpansion)
            assertEquals(mapOf(keyB to true), vm.state.value.manualExpansion)

            // Simulating reload with only persisted folds resets showArchived/showScheduled/pageLimits to default.
            val reloaded = createSessionGroupsViewModel(scope, reads, actions, initialFolds = persisted)
            assertFalse(reloaded.state.value.showArchived)
            assertFalse(reloaded.state.value.showScheduled)
            assertTrue(reloaded.state.value.pageLimits.isEmpty())
            assertEquals(persisted.manualEnvironmentExpansion, reloaded.state.value.manualEnvironmentExpansion)
            assertEquals(persisted.manualExpansion, reloaded.state.value.manualExpansion)

            observeJob.cancel()
            reloaded.close()
            vm.close()
        } finally {
            scope.cancel()
            job.join()
        }
    }

    test("TasksCatalog persists only manualEnvironmentExpansion, respects onlyIfUntouched, and resets transient filters on reload") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val reads = RecordingSessionGroupReads(sampleEntries())
            val actions = NoopSessionGroupActions(createAgentSummaryStore())
            val taskKeyRunning = TaskEnvironmentKey(TaskSessionStatus.Running, "env-a")
            val taskKeyIdle = TaskEnvironmentKey(TaskSessionStatus.Idle, "env-b")

            val vm = createTasksCatalogViewModel(
                scope,
                reads,
                actions,
                initialFolds = TasksCatalogManualFolds(mapOf(taskKeyRunning to false)),
            )
            assertNull(vm.localFoldsPersistence.value)
            assertFalse(vm.state.value.isEnvironmentExpanded(taskKeyRunning))
            assertTrue(vm.state.value.isEnvironmentExpanded(taskKeyIdle))

            // Transient toggles and idle limit changes must never emit fold persistence.
            vm.setShowArchived(true)
            vm.setShowScheduled(true)
            vm.showMoreIdle()
            assertNull(vm.localFoldsPersistence.value)

            // User toggles task environment -> emits manualEnvironmentExpansion.
            vm.toggleEnvironment(taskKeyIdle)
            val persisted = assertNotNull(vm.localFoldsPersistence.value)
            assertEquals(mapOf(taskKeyRunning to false, taskKeyIdle to false), persisted.manualEnvironmentExpansion)

            // Late restore with onlyIfUntouched = true must NOT overwrite user's toggle.
            vm.restoreManualFolds(
                TasksCatalogManualFolds(mapOf(taskKeyIdle to true)),
                onlyIfUntouched = true,
            )
            assertFalse(vm.state.value.isEnvironmentExpanded(taskKeyIdle))

            // Reloading from persisted folds always starts with showArchived/showScheduled false and idleLimit 20.
            val reloaded = createTasksCatalogViewModel(scope, reads, actions, initialFolds = persisted)
            assertFalse(reloaded.state.value.showArchived)
            assertFalse(reloaded.state.value.showScheduled)
            assertEquals(20, reloaded.state.value.idleLimit)
            assertEquals(0, reloaded.state.value.hiddenIdleCount)
            assertFalse(reloaded.state.value.isEnvironmentExpanded(taskKeyRunning))
            assertFalse(reloaded.state.value.isEnvironmentExpanded(taskKeyIdle))

            reloaded.close()
            vm.close()
        } finally {
            scope.cancel()
            job.join()
        }
    }
}

private fun sampleEntries(): List<UnifiedSessionEntry> {
    val t1 = Instant.parse("2026-12-20T10:00:00Z")
    val t2 = Instant.parse("2026-12-20T09:00:00Z")
    return listOf(
        UnifiedSessionEntry(
            rootAgentId = AgentId(1),
            name = "Session A",
            cwd = "/work/a",
            environmentId = "env-a",
            lifecycle = SessionLifecycle.Active,
            running = true,
            hasPendingAsk = false,
            awaitingEvent = false,
            hasError = false,
            environmentOnline = true,
            createdAt = t1,
            updatedAt = t1,
        ),
        UnifiedSessionEntry(
            rootAgentId = AgentId(2),
            name = "Session B",
            cwd = "/work/b",
            environmentId = "env-b",
            lifecycle = SessionLifecycle.Active,
            running = false,
            hasPendingAsk = false,
            awaitingEvent = false,
            hasError = false,
            environmentOnline = true,
            createdAt = t2,
            updatedAt = t2,
        ),
    )
}

private class RecordingSessionGroupReads(
    private val entries: List<UnifiedSessionEntry>,
) : SessionGroupReads {
    private val nonces = MutableSharedFlow<Long>(replay = 1).apply { tryEmit(1L) }
    val viewQueries = mutableListOf<CatalogReadQuery.View>()
    val allQueries = mutableListOf<CatalogReadQuery>()

    override val environments: StateFlow<List<EnvironmentDescriptor>> =
        MutableStateFlow<List<EnvironmentDescriptor>>(emptyList()).asStateFlow()

    override fun unifiedSessionCatalogNonce(): SharedFlow<Long> = nonces.asSharedFlow()

    override suspend fun readCatalog(query: CatalogReadQuery): CatalogReadResult {
        allQueries += query
        if (query is CatalogReadQuery.View) viewQueries += query
        return when (query) {
            is CatalogReadQuery.View -> {
                val groups = entries.groupBy { Key(it.environmentId, it.cwd) }.map { (key, rows) ->
                    UnifiedSessionGroupSummary(
                        environmentId = key.environmentId,
                        cwd = key.cwd,
                        partitions = mapOf(
                            SessionLifecycleKind.Active to UnifiedSessionGroupPartition(
                                hasRunning = rows.any { it.running },
                                hasError = rows.any { it.hasError },
                                latestUpdatedAt = rows.mapNotNull { it.updatedAt }.maxOrNull(),
                            ),
                        ),
                    )
                }
                val limits = query.expandedLimits(groups)
                val pages = limits.map { (key, limit) ->
                    val rows = entries.filter { it.environmentId == key.environmentId && it.cwd == key.cwd }.take(limit)
                    Page(key, UnifiedSessionGroupPage(key.environmentId, rows, hiddenCount = 0))
                }
                CatalogReadResult.View(groups, pages)
            }
            CatalogReadQuery.GroupsOnly -> CatalogReadResult.GroupsOnly(emptyList())
            is CatalogReadQuery.GroupPage -> CatalogReadResult.GroupPage(
                UnifiedSessionGroupPage(query.query.environmentId, emptyList(), hiddenCount = 0),
            )
        }
    }

    override suspend fun listTaskSessions(query: UnifiedTasksQuery): UnifiedTasksSnapshot =
        UnifiedTasksSnapshot(entries = entries, hiddenIdleCount = 0)
}

private class NoopSessionGroupActions(
    override val store: AgentSummaryStore,
) : SessionGroupActions {
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = Unit
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) = Unit
    override suspend fun open(rootAgentId: AgentId) = Unit
    override suspend fun rename(rootAgentId: AgentId) = Unit
    override suspend fun requestDelete(rootAgentId: AgentId) = Unit
}
