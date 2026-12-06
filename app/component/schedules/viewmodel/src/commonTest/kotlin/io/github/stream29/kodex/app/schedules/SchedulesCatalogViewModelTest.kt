package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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
        val sessions = mutableListOf<AgentId>()
        val agents = mutableListOf<AgentId>()
        val acpSessions = mutableListOf<AcpSessionId>()
        val vm = createSchedulesCatalogViewModel(backgroundScope, port, sessions::add, agents::add, acpSessions::add)
        assertTrue(vm.state.value.loading)
        runCurrent()
        assertFalse(vm.state.value.loading)
        val root = entry(id = 9, root = 1)
        val child = entry(id = 2, root = 1, agent = 7)
        val other = entry(id = 1, root = 2)
        val late = entry(id = 1, root = 1, minute = 3)
        val acp = acpEntry(id = 10, session = 1)
        val acpLater = acpEntry(id = 11, session = 1, minute = 1)
        val otherAcp = acpEntry(id = 12, session = 2, minute = 2)
        port.snapshots.value = listOf(otherAcp, acpLater, late, other, acp, root, child)
        runCurrent()
        val builtInKey = ScheduleSessionKey.BuiltIn(AgentId(1))
        val acpKey = ScheduleSessionKey.Acp(AcpSessionId(1))
        assertEquals(
            listOf(builtInKey, ScheduleSessionKey.BuiltIn(AgentId(2)), acpKey, ScheduleSessionKey.Acp(AcpSessionId(2))),
            vm.state.value.groups.map { it.key },
        )
        assertEquals(listOf(child, root, late), vm.state.value.groups.first().items)
        assertEquals(listOf(acp, acpLater), vm.state.value.groups.single { it.key == acpKey }.items)
        vm.setFocus(ScheduleCatalogFocus(builtInKey, child.record.target))
        vm.setFilterCurrentSessionOnly(true)
        assertEquals(listOf(child, root, late), vm.state.value.groups.single().items)
        assertEquals(child.record.target, vm.state.value.focus?.target)
        vm.setFocus(ScheduleCatalogFocus(acpKey, acp.record.target))
        assertEquals(listOf(acp, acpLater), vm.state.value.groups.single().items)
        vm.setFocus(null)
        assertTrue(vm.state.value.groups.isEmpty())
        vm.setFilterCurrentSessionOnly(false)
        vm.openTarget(root)
        vm.openTarget(child)
        vm.openTarget(acp)
        assertEquals(listOf(AgentId(1)), sessions)
        assertEquals(listOf(AgentId(7)), agents)
        assertEquals(listOf(AcpSessionId(1)), acpSessions)
        vm.close()
        vm.openTarget(otherAcp)
        runCurrent()
        assertEquals(listOf(AcpSessionId(1)), acpSessions)
        assertEquals(0, port.snapshots.subscriptionCount.value)
    }

    @Test
    fun reconnectsAfterFailureAndRefreshPullsAFreshSnapshot() = runTest {
        val port = RecordingPort().apply { failNextSubscription = true }
        val vm = createSchedulesCatalogViewModel(backgroundScope, port, {}, {}, {})
        runCurrent()
        assertEquals("stream failed", vm.state.value.loadError)
        port.snapshots.value = listOf(entry(7))
        advanceTimeBy(1_000)
        runCurrent()
        assertNull(vm.state.value.loadError)
        assertEquals(7L, vm.state.value.groups.single().items.single().record.scheduleId)
        vm.refresh()
        runCurrent()
        assertEquals(1, port.listReads)
        assertEquals(3, port.subscriptions)
        vm.close()
    }

    @Test
    fun editsAndDeletesAreSerializedAndActionErrorsAreRecoverable() = runTest {
        val port = RecordingPort().apply { snapshots.value = listOf(entry(4)) }
        val vm = createSchedulesCatalogViewModel(backgroundScope, port, {}, {}, {})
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
        val oneShot = entry(5).record
        val draft = ScheduleEditDraft.from(oneShot)
        assertFalse(draft.changesFrom(oneShot).changed)
        assertEquals(ScheduleEditChanges(null, ""), draft.copy(description = "").changesFrom(oneShot))
        val cron = draft.copy(mode = ScheduleEditMode.Cron, cron = " 0 8 * * * ")
        assertEquals(ScheduleTriggerSpec.Cron("0 8 * * *"), cron.changesFrom(oneShot).trigger)
        assertNotNull(cron.copy(cron = "61 * * * *").validationError())
        val recurring = oneShot.copy(cron = "0 8 * * *")
        val recurringDraft = ScheduleEditDraft.from(recurring)
        assertEquals(
            ScheduleTriggerSpec.At(oneShot.triggerAt),
            recurringDraft.copy(mode = ScheduleEditMode.At).changesFrom(recurring).trigger,
        )
        assertEquals(
            ScheduleTriggerSpec.DelaySeconds(12),
            recurringDraft.copy(mode = ScheduleEditMode.DelaySeconds, delaySeconds = "12").changesFrom(recurring).trigger,
        )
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

    private fun entry(id: Long, root: Int = 1, agent: Int = root, minute: Int = 0): ManagedScheduleEntry =
        ManagedScheduleEntry(
            ScheduleRecord(
                id, AgentId(agent), Instant.parse("2030-02-03T08:0$minute:00Z"),
                description = "Schedule $id", createdAt = Instant.parse("2029-12-31T00:00:00Z"),
            ),
            AgentId(root), sessionName = "Root $root", isSubagent = agent != root,
        )

    private fun acpEntry(id: Long, session: Int, minute: Int = 0): ManagedScheduleEntry =
        ManagedScheduleEntry(
            ScheduleRecord(
                id, ScheduleTarget.AcpSession(AcpSessionId(session)), Instant.parse("2030-02-03T08:0$minute:00Z"),
                description = "Schedule $id", createdAt = Instant.parse("2029-12-31T00:00:00Z"),
            ),
        )
}
