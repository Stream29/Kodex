package io.github.stream29.kodex.app.schedules

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummaryStore
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import io.github.stream29.kodex.app.sessioncatalog.contract.createAgentSummaryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val schedulesCatalogFoldsPersistenceTest by testSuite {
    test("initialFolds applies on first snapshot and collecting localFoldsPersistence alone triggers zero RPCs") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val changes = MutableSharedFlow<Long>(replay = 1).apply { tryEmit(1L) }
            var listCalls = 0
            val port = SchedulesCatalogPort(
                changes = changes,
                list = {
                    listCalls++
                    sampleSchedules()
                },
                update = { _, _ -> },
                delete = { _ -> },
            )
            val vm = createSchedulesCatalogViewModel(
                scope = scope,
                port = port,
                actions = NoopScheduleActions(createAgentSummaryStore()),
                initialFolds = SchedulesCatalogManualFolds(collapsedSessions = setOf(AgentId(10))),
            )

            // Observing localFoldsPersistence must NOT increment state.subscriptionCount or trigger port.list().
            val persistJob = scope.launch { vm.localFoldsPersistence.collect {} }
            delay(50)
            assertEquals(0, listCalls)
            assertNull(vm.localFoldsPersistence.value)

            // Subscribing to state triggers a single list RPC with restored collapsedSessions already applied.
            val loaded = vm.state.first { !it.loading }
            assertEquals(1, listCalls)
            val sessions = loaded.groups.flatMap { it.directories }.flatMap { it.sessions }.associateBy { it.rootAgentId }
            assertFalse(assertNotNull(sessions[AgentId(10)]).expanded)
            assertTrue(assertNotNull(sessions[AgentId(20)]).expanded)
            assertNull(vm.localFoldsPersistence.value)

            persistJob.cancel()
            vm.close()
        } finally {
            scope.cancel()
            job.join()
        }
    }

    test("toggleSession emits persistence updates and guards against late onlyIfUntouched restore") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val changes = MutableSharedFlow<Long>(replay = 1).apply { tryEmit(1L) }
            val port = SchedulesCatalogPort(
                changes = changes,
                list = { sampleSchedules() },
                update = { _, _ -> },
                delete = { _ -> },
            )
            val vm = createSchedulesCatalogViewModel(
                scope = scope,
                port = port,
                actions = NoopScheduleActions(createAgentSummaryStore()),
            )
            val collectorJob = scope.launch { vm.state.collect {} }
            vm.state.first { !it.loading }

            // Restore while untouched updates the loaded state without emitting persistence.
            vm.restoreManualFolds(
                SchedulesCatalogManualFolds(collapsedSessions = setOf(AgentId(10))),
                onlyIfUntouched = true,
            )
            assertNull(vm.localFoldsPersistence.value)
            assertFalse(vm.sessionExpanded(AgentId(10)))
            assertTrue(vm.sessionExpanded(AgentId(20)))

            // User collapses session #20 -> emits both #10 and #20 as collapsed.
            vm.toggleSession(AgentId(20))
            assertEquals(
                SchedulesCatalogManualFolds(setOf(AgentId(10), AgentId(20))),
                vm.localFoldsPersistence.value,
            )
            assertFalse(vm.sessionExpanded(AgentId(20)))

            // Late restore with onlyIfUntouched = true must NOT overwrite user interaction.
            vm.restoreManualFolds(
                SchedulesCatalogManualFolds(collapsedSessions = emptySet()),
                onlyIfUntouched = true,
            )
            assertFalse(vm.sessionExpanded(AgentId(10)))
            assertFalse(vm.sessionExpanded(AgentId(20)))

            // User re-expands both -> emits empty folds so storage deletes the record.
            vm.toggleSession(AgentId(10))
            vm.toggleSession(AgentId(20))
            assertEquals(SchedulesCatalogManualFolds(emptySet()), vm.localFoldsPersistence.value)
            assertTrue(vm.sessionExpanded(AgentId(10)))
            assertTrue(vm.sessionExpanded(AgentId(20)))

            collectorJob.cancel()
            vm.close()
        } finally {
            scope.cancel()
            job.join()
        }
    }
}

private fun SchedulesCatalogViewModel.sessionExpanded(agentId: AgentId): Boolean =
    state.value.groups.asSequence()
        .flatMap { it.directories.asSequence() }
        .flatMap { it.sessions.asSequence() }
        .first { it.rootAgentId == agentId }
        .expanded

private fun sampleSchedules(): List<ManagedScheduleEntry> {
    val now = Instant.parse("2026-12-20T12:00:00Z")
    return listOf(
        ManagedScheduleEntry(
            record = ScheduleRecord(
                scheduleId = 101L,
                agentId = AgentId(10),
                triggerAt = now,
                description = "Daily check",
                message = "Check status",
                createdAt = now,
            ),
            rootAgentId = AgentId(10),
            sessionName = "Session 10",
            cwd = "/repo/a",
            environmentId = "env-1",
            environmentOnline = true,
            createdAt = now,
            updatedAt = now,
        ),
        ManagedScheduleEntry(
            record = ScheduleRecord(
                scheduleId = 102L,
                agentId = AgentId(20),
                triggerAt = now,
                description = "Nightly report",
                message = "Generate report",
                createdAt = now,
            ),
            rootAgentId = AgentId(20),
            sessionName = "Session 20",
            cwd = "/repo/b",
            environmentId = "env-1",
            environmentOnline = true,
            createdAt = now,
            updatedAt = now,
        ),
    )
}

private class NoopScheduleActions(
    override val store: AgentSummaryStore,
) : SessionGroupActions {
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = Unit
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) = Unit
    override suspend fun open(rootAgentId: AgentId) = Unit
    override suspend fun rename(rootAgentId: AgentId) = Unit
    override suspend fun requestDelete(rootAgentId: AgentId) = Unit
}
