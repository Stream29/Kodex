package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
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
        assertFalse(vm.state.value.loading)
        val root = entry(id = 9, root = 1).copy(environmentId = "dev", cwd = "/repo", sessionRunning = true, sessionHasPendingAsk = true)
        val second = root.copy(record = root.record.copy(scheduleId = 2))
        val archived = entry(id = 1, root = 2).copy(environmentId = "other", cwd = "/repo", sessionArchived = true)
        val other = entry(id = 10, root = 11, sessionName = null).copy(environmentId = "dev", cwd = "/repo", environmentOnline = true)
        port.snapshots.value = listOf(archived, other, root, second)
        runCurrent()
        val environment = vm.state.value.groups.single()
        assertEquals("dev", environment.environmentId)
        val directory = environment.directories.single()
        assertEquals("/repo", directory.cwd)
        val (builtIn, client) = directory.sessions
        assertEquals(listOf(root.rootAgentId, other.rootAgentId), directory.sessions.map { it.rootAgentId })
        assertTrue(builtIn.running && builtIn.hasPendingAsk && builtIn.expanded)
        assertEquals(listOf(2L, 9L), builtIn.items.map { it.scheduleId })
        assertEquals(2, builtIn.scheduleCount)
        assertEquals("Session #11", client.title)
        assertTrue(client.environmentOnline && client.expanded)
        assertEquals(10L, client.items.single().scheduleId)
        vm.toggleSession(builtIn.rootAgentId)
        vm.setShowArchived(true)
        assertEquals(setOf("dev", "other"), vm.state.value.groups.map { it.environmentId }.toSet())
        vm.setShowArchived(false)
        assertFalse(vm.state.value.groups.single().directories.single().sessions.first().expanded)
        vm.open(root.rootAgentId)
        vm.open(other.rootAgentId)
        vm.rename(other.rootAgentId)
        vm.setArchived(root.rootAgentId, true)
        vm.requestDelete(root.rootAgentId) // Running rows cannot request deletion.
        vm.requestDelete(other.rootAgentId)
        assertEquals(listOf("open" to root.rootAgentId, "open" to other.rootAgentId, "rename" to other.rootAgentId,
            "archive" to root.rootAgentId, "delete" to other.rootAgentId), actions.calls)
        vm.close()
        runCurrent()
        assertEquals(0, port.snapshots.subscriptionCount.value)
    }

    @Test
    fun reconnectsAfterFailureAndRefreshPullsAFreshSnapshot() = runTest {
        val port = RecordingPort().apply { failNextSubscription = true }
        val vm = createSchedulesCatalogViewModel(backgroundScope, port, RecordingSessionActions())
        runCurrent()
        assertEquals("stream failed", vm.state.value.loadError)
        port.snapshots.value = listOf(entry(7))
        advanceTimeBy(1_000)
        runCurrent()
        assertNull(vm.state.value.loadError)
        assertEquals(7L, vm.state.value.groups.single().directories.single().sessions.single().items.single().scheduleId)
        vm.refresh()
        runCurrent()
        assertEquals(1, port.listReads)
        assertEquals(3, port.subscriptions)
        vm.close()
    }

    @Test
    fun editsAndDeletesAreSerializedAndActionErrorsAreRecoverable() = runTest {
        val port = RecordingPort().apply { snapshots.value = listOf(entry(4)) }
        val vm = createSchedulesCatalogViewModel(backgroundScope, port, RecordingSessionActions())
        runCurrent()
        vm.updateSchedule(4, null, "Edited")
        runCurrent()
        assertEquals("update failed", vm.state.value.actionError)
        val gate = CompletableDeferred<Unit>()
        port.updateGate = gate
        vm.updateSchedule(4, ScheduleTriggerSpec.Cron("* * * * *"), "Edited")
        vm.deleteSchedule(4)
        runCurrent()
        assertNull(vm.state.value.actionError)
        assertEquals(listOf("update:4", "update:4"), port.actions)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("update:4", "update:4", "delete:4"), port.actions)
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
        override suspend fun open(row: SessionCatalogRow) { calls += "open" to row.rootAgentId }
        override suspend fun rename(row: SessionCatalogRow) { calls += "rename" to row.rootAgentId }
        override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) { calls += "archive" to rootAgentId }
        override suspend fun requestDelete(row: SessionCatalogRow) { calls += "delete" to row.rootAgentId }
        override suspend fun requestNewSession(environmentId: String?, cwd: String?) = Unit
    }

    private class RecordingPort : SchedulesCatalogPort {
        val snapshots = MutableStateFlow<List<ManagedScheduleEntry>>(emptyList())
        var failNextSubscription = false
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
            if (failNextSubscription) {
                failNextSubscription = false
                error("stream failed")
            }
            emitAll(snapshots)
        }

        override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) {
            actions += "update:$scheduleId"
            (updateGate ?: error("update failed")).await()
            snapshots.value = snapshots.value.map {
                it.copy(record = it.record.copy(description = requireNotNull(description)))
            }
        }

        override suspend fun deleteSchedule(scheduleId: Long) {
            actions += "delete:$scheduleId"
            snapshots.value = snapshots.value.filterNot { it.record.scheduleId == scheduleId }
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
