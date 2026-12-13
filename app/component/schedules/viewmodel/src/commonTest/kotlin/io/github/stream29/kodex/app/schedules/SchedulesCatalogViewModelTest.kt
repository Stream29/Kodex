package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class SchedulesCatalogViewModelTest {
    @Test
    fun snapshotsSortFilterAndOpenTheExactTarget() = runTest {
        val port = RecordingPort()
        val actions = RecordingSessionActions()
        val vm = createSchedulesCatalogViewModel(backgroundScope, port, actions)
        assertTrue(vm.state.value.loading)
        runCurrent()
        assertEquals(0, port.subscriptions)
        val viewer = backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        assertFalse(vm.state.value.loading)
        val root = entry(id = 9, root = 1).copy(
            environmentId = "dev", cwd = "/repo", sessionRunning = true, sessionHasPendingAsk = true, sessionHasError = true,
        )
        val second = root.copy(record = root.record.copy(scheduleId = 2))
        val completed = entry(id = 1, root = 2).copy(
            environmentId = "other", cwd = "/repo", sessionCompletionStatus = AgentCompletionOutcome.Failure,
            sessionHasError = true,
            createdAt = Instant.parse("2029-01-01T00:00:00Z"), updatedAt = Instant.parse("2030-02-03T00:00:00Z"),
        )
        val other = entry(id = 10, root = 11, sessionName = null).copy(environmentId = "dev", cwd = "/repo", environmentOnline = true)
        port.snapshots.value = listOf(completed, other, root, second)
        runCurrent()
        assertEquals(setOf("dev", "other"), vm.state.value.groups.map { it.environmentId }.toSet())
        val environment = vm.state.value.groups.single { it.environmentId == "dev" }
        val directory = environment.directories.single()
        assertEquals("/repo", directory.cwd)
        val (builtIn, client) = directory.sessions
        assertEquals(listOf(root.rootAgentId, other.rootAgentId), directory.sessions.map { it.rootAgentId })
        assertTrue(builtIn.running && builtIn.hasPendingAsk && builtIn.hasError && builtIn.expanded)
        assertEquals(listOf(2L, 9L), builtIn.items.map { it.scheduleId })
        assertEquals(2, builtIn.scheduleCount)
        assertEquals("Session #11", client.title)
        assertTrue(client.environmentOnline && client.expanded && !client.hasError)
        assertEquals(10L, client.items.single().scheduleId)
        vm.toggleSession(builtIn.rootAgentId)
        val failed = vm.state.value.groups.single { it.environmentId == "other" }.directories.single().sessions.single()
        assertEquals(AgentCompletionOutcome.Failure, failed.completionStatus)
        assertEquals("Failed", failed.completionLabel)
        assertTrue(failed.hasError)
        assertEquals(completed.createdAt, failed.createdAt)
        assertEquals(completed.updatedAt, failed.updatedAt)
        vm.open(completed.rootAgentId)
        assertEquals(completed.sessionCompletionStatus, actions.opened.single().completionStatus)
        assertTrue(actions.opened.single().hasError)
        assertEquals(completed.createdAt, actions.opened.single().createdAt)
        assertEquals(completed.updatedAt, actions.opened.single().updatedAt)
        vm.setCompletion(completed.rootAgentId, null)
        assertFalse(vm.state.value.groups.single { it.environmentId == "dev" }.directories.single().sessions.first().expanded)
        vm.open(root.rootAgentId)
        vm.open(other.rootAgentId)
        vm.rename(other.rootAgentId)
        vm.setCompletion(root.rootAgentId, AgentCompletionOutcome.Failure)
        vm.requestDelete(root.rootAgentId) // Running rows cannot request deletion.
        vm.requestDelete(other.rootAgentId)
        assertEquals(listOf("open" to completed.rootAgentId, "completion:null" to completed.rootAgentId,
            "open" to root.rootAgentId, "open" to other.rootAgentId, "rename" to other.rootAgentId,
            "completion:Failure" to root.rootAgentId, "delete" to other.rootAgentId), actions.calls)
        viewer.cancel()
        runCurrent()
        assertEquals(0, port.snapshots.subscriptionCount.value)
        vm.close()
    }

    @Test
    fun reconnectsAfterFailureAndUsesTheLatestLiveSnapshot() = runTest {
        val initial = entry(4)
        val port = RecordingPort().apply {
            snapshots.value = listOf(initial)
            disconnectAfterNextSnapshot = true
        }
        val vm = createSchedulesCatalogViewModel(backgroundScope, port, RecordingSessionActions())
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        assertNull(vm.state.value.loadError, "A brief interruption after a complete snapshot is quiet.")
        assertEquals(4L, vm.state.value.groups.single().directories.single().sessions.single().items.single().scheduleId)

        vm.submitScheduleMutation(initial.rootAgentId, 4, ScheduleMutation.Delete)
        port.snapshots.value = listOf(entry(7))
        runCurrent()
        assertEquals(listOf("delete:4"), port.actions)
        assertEquals(1, port.subscriptions) // The mutation does not interrupt the scheduled reconnect.
        advanceTimeBy(1_000)
        runCurrent()
        assertNull(vm.state.value.loadError)
        assertFalse(vm.state.value.loading)
        assertEquals(7L, vm.state.value.groups.single().directories.single().sessions.single().items.single().scheduleId)
        assertEquals(2, port.subscriptions)
        assertEquals(0, port.listReads)
        vm.close()
    }

    @Test
    fun refreshWaitsForTheNewSubscriptionAndEmptySnapshotRemovesStaleRows() = runTest {
        val port = RecordingPort().apply { snapshots.value = listOf(entry(7)) }
        val vm = createSchedulesCatalogViewModel(backgroundScope, port, RecordingSessionActions())
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        val staleGroups = vm.state.value.groups
        assertTrue(staleGroups.isNotEmpty())
        assertEquals(1, port.snapshots.subscriptionCount.value)

        val gate = CompletableDeferred<Unit>()
        port.nextSnapshotGate = gate
        vm.refresh()
        runCurrent()
        assertEquals(2, port.subscriptions)
        assertEquals(0, port.snapshots.subscriptionCount.value)
        port.snapshots.value = emptyList()
        runCurrent()
        assertTrue(vm.state.value.loading)
        assertEquals(staleGroups, vm.state.value.groups)
        assertEquals(0, port.listReads)

        gate.complete(Unit)
        runCurrent()
        assertEquals(1, port.snapshots.subscriptionCount.value)
        assertFalse(vm.state.value.loading)
        assertTrue(vm.state.value.groups.isEmpty())
        vm.close()
    }

    @Test
    fun mutationsAreSerializedButOnlyLiveSnapshotsChangeRows() = runTest {
        val initial = entry(4)
        val port = RecordingPort().apply { snapshots.value = listOf(initial) }
        val vm = createSchedulesCatalogViewModel(backgroundScope, port, RecordingSessionActions())
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        vm.submitScheduleMutation(initial.rootAgentId, 4, ScheduleMutation.Edit(null, "Edited"))
        runCurrent()
        assertEquals("Could not update schedule #4: update failed", vm.state.value.actionError)
        val gate = CompletableDeferred<Unit>()
        port.updateGate = gate
        vm.submitScheduleMutation(initial.rootAgentId, 4, ScheduleMutation.Edit(ScheduleTriggerSpec.Cron("* * * * *"), "Edited"))
        vm.submitScheduleMutation(initial.rootAgentId, 4, ScheduleMutation.Delete)
        runCurrent()
        assertNull(vm.state.value.actionError)
        assertEquals(listOf("update:4", "update:4"), port.actions)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("update:4", "update:4", "delete:4"), port.actions)
        assertEquals(
            "Schedule 4",
            vm.state.value.groups.single().directories.single().sessions.single().items.single().description,
        )
        assertEquals(1, port.subscriptions)
        assertEquals(0, port.listReads)

        port.snapshots.value = listOf(initial.copy(record = initial.record.copy(description = "Edited")))
        runCurrent()
        assertEquals(
            "Edited",
            vm.state.value.groups.single().directories.single().sessions.single().items.single().description,
        )
        port.snapshots.value = emptyList()
        runCurrent()
        assertTrue(vm.state.value.groups.isEmpty())
        vm.close()
    }

    @Test
    fun draftKeepsTheExistingTriggerUnlessChangedAndValidatesActiveMode() {
        val oneShot = ScheduleItem(5, "Schedule 5", null, entry(5).record.triggerAt)
        val draft = ScheduleEditDraft.from(oneShot)
        assertFalse(draft.changesFrom(oneShot).changed)
        assertEquals(ScheduleEditChanges(null, ""), draft.copy(description = "").changesFrom(oneShot))
        val cron = draft.copy(mode = ScheduleEditMode.Cron, cron = " 0 8 * * * ")
        assertEquals(ScheduleTriggerSpec.Cron("0 8 * * *"), cron.changesFrom(oneShot).trigger)
        assertNotNull(cron.copy(cron = "61 * * * *").validationError())
        val recurring = oneShot.copy(cron = "0 8 * * *")
        val recurringDraft = ScheduleEditDraft.from(recurring)
        assertEquals(
            ScheduleTriggerSpec.At(oneShot.nextTriggerAt),
            recurringDraft.copy(mode = ScheduleEditMode.At).changesFrom(recurring).trigger,
        )
        assertEquals(
            ScheduleTriggerSpec.DelaySeconds(12),
            recurringDraft.copy(mode = ScheduleEditMode.DelaySeconds, delaySeconds = "12").changesFrom(recurring).trigger,
        )
        assertEquals("Once", oneShot.periodLabel)
        assertEquals("Daily 08:00", recurring.periodLabel)
        assertEquals("Fri 18:00", schedulePeriodLabel("0 18 * * 5"))
        assertEquals("Hourly", schedulePeriodLabel("0 * * * *"))
    }

    private class RecordingSessionActions : SessionGroupActions {
        val calls = mutableListOf<Pair<String, AgentId>>()
        val opened = mutableListOf<SessionCatalogRow>()
        override suspend fun open(row: SessionCatalogRow) { opened += row; calls += "open" to row.rootAgentId }
        override suspend fun rename(row: SessionCatalogRow) { calls += "rename" to row.rootAgentId }
        override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) {
            calls += "archive:$archived" to rootAgentId
        }
        override suspend fun setCompletion(agentId: AgentId, outcome: AgentCompletionOutcome?) {
            calls += "completion:$outcome" to agentId
        }
        override suspend fun requestDelete(row: SessionCatalogRow) { calls += "delete" to row.rootAgentId }
        override suspend fun requestNewSession(environmentId: String?, cwd: String?) = Unit
    }

    private class RecordingPort : SchedulesCatalogPort {
        val snapshots = MutableStateFlow<List<ManagedScheduleEntry>>(emptyList())
        var disconnectAfterNextSnapshot = false
        var nextSnapshotGate: CompletableDeferred<Unit>? = null
        var subscriptions = 0
        var listReads = 0
        var updateGate: CompletableDeferred<Unit>? = null
        val actions = mutableListOf<String>()

        override suspend fun listAllSchedules(): List<ManagedScheduleEntry> {
            listReads++
            return snapshots.value
        }

        override fun getSchedulesFlow() = flow {
            subscriptions++
            if (disconnectAfterNextSnapshot) {
                disconnectAfterNextSnapshot = false
                emit(snapshots.value)
                error("stream failed")
            }
            val gate = nextSnapshotGate
            nextSnapshotGate = null
            gate?.await()
            emitAll(snapshots)
        }

        override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) {
            actions += "update:$scheduleId"
            (updateGate ?: error("update failed")).await()
        }

        override suspend fun deleteSchedule(scheduleId: Long) {
            actions += "delete:$scheduleId"
        }
    }

    private fun entry(id: Long, root: Int = 1, minute: Int = 0, sessionName: String? = "Root $root"): ManagedScheduleEntry =
        ManagedScheduleEntry(
            ScheduleRecord(
                id, AgentId(root), Instant.parse("2030-02-03T08:0$minute:00Z"),
                description = "Schedule $id", createdAt = Instant.parse("2029-12-31T00:00:00Z"),
            ),
            sessionName = sessionName,
        )
}
