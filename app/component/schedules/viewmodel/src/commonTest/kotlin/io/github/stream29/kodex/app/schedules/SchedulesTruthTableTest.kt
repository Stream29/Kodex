@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.schedules

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

private val truthBaseInstant = Instant.parse("2030-05-01T12:00:00Z")
private val truthLaterInstant = Instant.parse("2030-06-01T09:30:00Z")

val schedulesDraftAndLabelTruthTableTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    val baseInstant = truthBaseInstant
    val laterInstant = truthLaterInstant
    test("ScheduleEditDraft.from initializes mode and fields from one-shot vs recurring item") {
            val oneShot = ScheduleItem(1L, "Check build", null, baseInstant)
            assertEquals(
                ScheduleEditDraft(
                    description = "Check build",
                    mode = ScheduleEditMode.At,
                    at = baseInstant.toString(),
                    delaySeconds = "",
                    cron = "",
                ),
                ScheduleEditDraft.from(oneShot),
            )

            val recurring = ScheduleItem(2L, "Daily digest", "0 9 * * *", baseInstant)
            assertEquals(
                ScheduleEditDraft(
                    description = "Daily digest",
                    mode = ScheduleEditMode.Cron,
                    at = baseInstant.toString(),
                    delaySeconds = "",
                    cron = "0 9 * * *",
                ),
                ScheduleEditDraft.from(recurring),
            )
        }

        test("validationError validates only the active mode across At, DelaySeconds, and Cron") {
            // Valid inputs per mode even when inactive mode fields are invalid.
            val validDrafts = listOf(
                ScheduleEditDraft("d", ScheduleEditMode.At, "2030-05-01T12:00:00Z", "bad", "bad cron"),
                ScheduleEditDraft("d", ScheduleEditMode.At, "  2030-05-01T12:00:00+08:00  ", "-1", ""),
                ScheduleEditDraft("d", ScheduleEditMode.DelaySeconds, "not-an-instant", "1", "bad cron"),
                ScheduleEditDraft("d", ScheduleEditMode.DelaySeconds, "", " 3600 ", "99 * * * *"),
                ScheduleEditDraft("d", ScheduleEditMode.Cron, "bad", "0", "*/5 * * * *"),
                ScheduleEditDraft("d", ScheduleEditMode.Cron, "", "-5", "  0 9 * * Mon  "),
            )
            for (draft in validDrafts) {
                assertNull(draft.validationError(), "Expected valid draft: $draft")
            }

            // Invalid At drafts.
            for (badAt in listOf("", "   ", "2030-05-01", "2030-05-01T12:00:00", "not-a-date")) {
                val err = ScheduleEditDraft("d", ScheduleEditMode.At, badAt, "10", "0 9 * * *").validationError()
                assertNotNull(err, "Expected invalid At for '$badAt'")
                assertTrue("ISO-8601" in err, err)
            }

            // Invalid DelaySeconds drafts.
            for (badDelay in listOf("", "  ", "0", "-1", "-100", "1.5", "abc", "999999999999999999999")) {
                val err = ScheduleEditDraft("d", ScheduleEditMode.DelaySeconds, baseInstant.toString(), badDelay, "0 9 * * *").validationError()
                assertNotNull(err, "Expected invalid DelaySeconds for '$badDelay'")
                assertTrue("positive whole number" in err, err)
            }

            // Invalid Cron drafts.
            for (badCron in listOf("", "   ", "* * * *", "* * * * * *", "60 * * * *", "75 * * * *", "0 24 * * *", "0 9 * * 9")) {
                val err = ScheduleEditDraft("d", ScheduleEditMode.Cron, baseInstant.toString(), "10", badCron).validationError()
                assertNotNull(err, "Expected invalid Cron for '$badCron'")
            }
        }

        test("changesFrom truth table computes minimal changed trigger and description") {
            val oneShot = ScheduleItem(5L, "Review changes", null, baseInstant)
            val recurring = ScheduleItem(6L, "Review changes", "0 9 * * *", baseInstant)

            // Unchanged one-shot -> changed=false.
            assertEquals(
                ScheduleEditChanges(null, null),
                ScheduleEditDraft.from(oneShot).changesFrom(oneShot),
            )
            assertFalse(ScheduleEditDraft.from(oneShot).changesFrom(oneShot).changed)

            // One-shot description-only change (including empty string).
            assertEquals(
                ScheduleEditChanges(null, "Updated"),
                ScheduleEditDraft.from(oneShot).copy(description = "Updated").changesFrom(oneShot),
            )
            assertEquals(
                ScheduleEditChanges(null, ""),
                ScheduleEditDraft.from(oneShot).copy(description = "").changesFrom(oneShot),
            )

            // One-shot trigger-only change in At, Cron, DelaySeconds modes.
            assertEquals(
                ScheduleEditChanges(ScheduleTriggerSpec.At(laterInstant), null),
                ScheduleEditDraft.from(oneShot).copy(at = " $laterInstant ").changesFrom(oneShot),
            )
            assertEquals(
                ScheduleEditChanges(ScheduleTriggerSpec.Cron("*/5 * * * *"), "Review build"),
                ScheduleEditDraft.from(oneShot)
                    .copy(mode = ScheduleEditMode.Cron, cron = " */5 * * * * ", description = "Review build")
                    .changesFrom(oneShot),
            )
            assertEquals(
                ScheduleEditChanges(ScheduleTriggerSpec.DelaySeconds(60), null),
                ScheduleEditDraft.from(oneShot)
                    .copy(mode = ScheduleEditMode.DelaySeconds, delaySeconds = " 60 ")
                    .changesFrom(oneShot),
            )

            // Unchanged recurring -> changed=false (trimmed equal cron counts as unchanged).
            assertEquals(
                ScheduleEditChanges(null, null),
                ScheduleEditDraft.from(recurring).copy(cron = " 0 9 * * * ").changesFrom(recurring),
            )

            // Recurring switched to At with SAME nextTriggerAt still emits At trigger because record.cron != null.
            assertEquals(
                ScheduleEditChanges(ScheduleTriggerSpec.At(baseInstant), null),
                ScheduleEditDraft.from(recurring).copy(mode = ScheduleEditMode.At).changesFrom(recurring),
            )

            // Recurring switched to DelaySeconds always emits trigger.
            assertEquals(
                ScheduleEditChanges(ScheduleTriggerSpec.DelaySeconds(30), null),
                ScheduleEditDraft.from(recurring)
                    .copy(mode = ScheduleEditMode.DelaySeconds, delaySeconds = "30")
                    .changesFrom(recurring),
            )

            // Invalid active trigger throws IllegalArgumentException.
            assertFailsWith<IllegalArgumentException> {
                ScheduleEditDraft.from(oneShot).copy(mode = ScheduleEditMode.Cron, cron = "75 * * * *").changesFrom(oneShot)
            }
            assertFailsWith<IllegalArgumentException> {
                ScheduleEditDraft.from(oneShot).copy(mode = ScheduleEditMode.DelaySeconds, delaySeconds = "0").changesFrom(oneShot)
            }
        }

        test("schedulePeriodLabel formats hourly, daily, weekday, and fallback cron labels") {
            val cases = listOf(
                "0 * * * *" to "Hourly",
                "5 * * * *" to "Hourly at :05",
                "45 * * * *" to "Hourly at :45",
                "0 9 * * *" to "Daily 09:00",
                "5 0 * * *" to "Daily 00:05",
                "59 23 * * *" to "Daily 23:59",
                "0 8 * * 0" to "Sun 08:00",
                "0 8 * * 1" to "Mon 08:00",
                "0 8 * * 2" to "Tue 08:00",
                "0 8 * * 3" to "Wed 08:00",
                "0 8 * * 4" to "Thu 08:00",
                "0 8 * * 5" to "Fri 08:00",
                "0 8 * * 6" to "Sat 08:00",
                "0 8 * * 7" to "Sun 08:00",
                "0 18 * * Fri" to "Fri 18:00",
                "15 7 * * mon" to "Mon 07:15",
                "*/5 * * * *" to "Cron: */5 * * * *",
                "0 9 1 * *" to "Cron: 0 9 1 * *",
                "0 9 * 1 *" to "Cron: 0 9 * 1 *",
                "0 9 * * 1-5" to "Cron: 0 9 * * 1-5",
                "invalid" to "Cron: invalid",
            )
            for ((cron, expected) in cases) {
                assertEquals(expected, schedulePeriodLabel(cron), "cron='$cron'")
            }
            assertEquals("Once", ScheduleItem(1L, "one-shot", null, baseInstant).periodLabel)
            assertEquals("Daily 09:00", ScheduleItem(2L, "daily", "0 9 * * *", baseInstant).periodLabel)
        }
}

val schedulesTruthTableTest by testSuite {
    val baseInstant = truthBaseInstant

    test("four-level grouping sorts items by (triggerAt, scheduleId), preserves completed/error rows, and guards unknown/running actions") {
        runTest {
            val port = TruthSchedulesPort()
            val actions = TruthSessionActions()
            val vm = createSchedulesCatalogViewModel(backgroundScope, port, actions)
            backgroundScope.launch { vm.state.collect {} }
            try {
                val t1 = Instant.parse("2030-02-03T08:00:00Z")
                val t2 = Instant.parse("2030-02-03T08:05:00Z")
                val s1Late = managedEntry(id = 12, root = 1, env = "mac", cwd = "/repo/a", at = t2, name = "Build")
                    .copy(sessionRunning = true, sessionHasPendingAsk = true, sessionHasError = true)
                val s1EarlyB = managedEntry(id = 9, root = 1, env = "mac", cwd = "/repo/a", at = t1, name = "Build")
                    .copy(sessionRunning = true, sessionHasPendingAsk = true, sessionHasError = true)
                val s1EarlyA = managedEntry(id = 4, root = 1, env = "mac", cwd = "/repo/a", at = t1, name = "Build")
                    .copy(sessionRunning = true, sessionHasPendingAsk = true, sessionHasError = true)
                val s2BlankName = managedEntry(id = 20, root = 2, env = "mac", cwd = "/repo/a", at = t1, name = "   ")
                val s3OtherDir = managedEntry(id = 21, root = 3, env = "mac", cwd = "/repo/b", at = t1, name = "Docs")
                val s4Completed = managedEntry(id = 22, root = 4, env = "linux", cwd = "/srv", at = t1, name = "Retired")
                    .copy(sessionCompletionStatus = AgentCompletionOutcome.Failure, sessionHasError = true, createdAt = t1, updatedAt = t2)
                port.snapshots.value = listOf(s1Late, s1EarlyB, s1EarlyA, s2BlankName, s3OtherDir, s4Completed)
                runCurrent()

                // Scheduled sessions are never archived; completed scheduled sessions remain visible immediately.
                assertEquals(listOf("mac", "linux"), vm.state.value.groups.map { it.environmentId })
                val macDirs = vm.state.value.groups.first().directories
                assertEquals(listOf("/repo/a", "/repo/b"), macDirs.map { it.cwd })

                val dirASessions = macDirs.first().sessions
                assertEquals(listOf(AgentId(1), AgentId(2)), dirASessions.map { it.rootAgentId })
                assertEquals(listOf(4L, 9L, 12L), dirASessions[0].items.map { it.scheduleId })
                assertEquals(3, dirASessions[0].scheduleCount)
                assertEquals("Build", dirASessions[0].title)
                assertTrue(dirASessions[0].hasError)
                assertEquals("Session #2", dirASessions[1].title)
                assertFalse(dirASessions[1].hasError)

                // Actions on unknown session are no-ops.
                vm.toggleSession(AgentId(999))
                vm.open(AgentId(999))
                vm.rename(AgentId(999))
                vm.setCompletion(AgentId(999), null)
                vm.requestDelete(AgentId(999))
                assertTrue(actions.calls.isEmpty())

                // Running session cannot be deleted, but non-running sibling can.
                vm.requestDelete(AgentId(1))
                vm.requestDelete(AgentId(2))
                assertEquals(listOf("delete" to AgentId(2)), actions.calls)

                // Completed scheduled session carries completionStatus + hasError and accepts actions.
                vm.open(AgentId(4))
                val failed = vm.state.value.groups.last().directories.single().sessions.single()
                assertEquals(AgentCompletionOutcome.Failure, failed.completionStatus)
                assertTrue(failed.hasError)
                assertEquals(t1, failed.createdAt)
                assertEquals(t2, failed.updatedAt)
                vm.setCompletion(AgentId(4), null)
                vm.setCompletion(AgentId(2), AgentCompletionOutcome.Success)
                assertEquals(
                    listOf("delete" to AgentId(2), "open" to AgentId(4), "completion:null" to AgentId(4),
                        "completion:Success" to AgentId(2)),
                    actions.calls,
                )

                // Collapse state retained across sibling removal, pruned when session vanishes.
                vm.toggleSession(AgentId(1))
                assertFalse(vm.state.value.groups.first().directories.first().sessions.first().expanded)
                port.snapshots.value = listOf(s1EarlyA, s2BlankName)
                runCurrent()
                assertFalse(vm.state.value.groups.single().directories.single().sessions.first().expanded)
                port.snapshots.value = listOf(s2BlankName)
                runCurrent()
                port.snapshots.value = listOf(s1EarlyA, s2BlankName)
                runCurrent()
                assertTrue(vm.state.value.groups.single().directories.single().sessions.first().expanded)
            } finally {
                vm.close()
            }
            // Closed ViewModel rejects suspended session actions with CancellationException.
            assertFailsWith<CancellationException> { vm.open(AgentId(2)) }
            assertFailsWith<CancellationException> { vm.rename(AgentId(2)) }
            assertFailsWith<CancellationException> { vm.setCompletion(AgentId(2), AgentCompletionOutcome.Success) }
            assertFailsWith<CancellationException> { vm.requestDelete(AgentId(2)) }
        }
    }

    test("EOF and failure reconnect backoff doubles up to 8s cap and resets on next live snapshot") {
        runTest {
            val port = TruthSchedulesPort()
            val streamBehavior = ArrayDeque<String>(listOf("eof", "err", "err", "err", "err", "ok"))
            port.onSubscribe = {
                when (streamBehavior.removeFirstOrNull()) {
                    "eof" -> Unit
                    "err" -> error("broker unreachable")
                    else -> emitAll(port.snapshots)
                }
            }
            val vm = createSchedulesCatalogViewModel(backgroundScope, port, TruthSessionActions())
            backgroundScope.launch { vm.state.collect {} }
            try {
                runCurrent()
                assertEquals(1, port.subscriptions)
                assertEquals("Could not subscribe to schedule updates: Schedules subscription ended unexpectedly (EOF).", vm.state.value.loadError)

                // Backoff 1s -> attempt 2 (err)
                advanceTimeBy(999); runCurrent()
                assertEquals(1, port.subscriptions)
                advanceTimeBy(1); runCurrent()
                assertEquals(2, port.subscriptions)
                assertEquals("Could not subscribe to schedule updates: broker unreachable", vm.state.value.loadError)

                // Backoff 2s -> attempt 3 (err)
                advanceTimeBy(1_999); runCurrent()
                assertEquals(2, port.subscriptions)
                advanceTimeBy(1); runCurrent()
                assertEquals(3, port.subscriptions)

                // Backoff 4s -> attempt 4 (err)
                advanceTimeBy(3_999); runCurrent()
                assertEquals(3, port.subscriptions)
                advanceTimeBy(1); runCurrent()
                assertEquals(4, port.subscriptions)

                // Backoff 8s -> attempt 5 (err)
                advanceTimeBy(7_999); runCurrent()
                assertEquals(4, port.subscriptions)
                advanceTimeBy(1); runCurrent()
                assertEquals(5, port.subscriptions)

                // Capped at 8s -> attempt 6 (ok)
                advanceTimeBy(7_999); runCurrent()
                assertEquals(5, port.subscriptions)
                advanceTimeBy(1); runCurrent()
                assertEquals(6, port.subscriptions)
                assertNull(vm.state.value.loadError)
                assertFalse(vm.state.value.loading)
            } finally {
                vm.close()
            }
        }
    }

    test("schedule mutations target exact IDs and clear the previous action error") {
        runTest {
            val port = TruthSchedulesPort().apply {
                snapshots.value = listOf(
                    managedEntry(10L, 1, "mac", "/repo", baseInstant, "Build"),
                    managedEntry(11L, 1, "mac", "/repo", baseInstant, "Build"),
                )
                deleteError = IllegalStateException("delete refused", IllegalArgumentException("schedule is locked"))
                updateError = IllegalStateException("update refused")
            }
            val vm = createSchedulesCatalogViewModel(backgroundScope, port, TruthSessionActions())
            backgroundScope.launch { vm.state.collect {} }
            try {
                runCurrent()
                val rejected = vm.submitScheduleMutation(AgentId(2), 10L, ScheduleMutation.Delete)
                assertEquals("Could not delete schedule #10: Schedule #10 no longer exists under session #2.", rejected.await())
                assertTrue(port.actions.isEmpty())
                vm.submitScheduleMutation(AgentId(1), 10L, ScheduleMutation.Delete)
                runCurrent()
                assertEquals("Could not delete schedule #10: delete refused; caused by schedule is locked", vm.state.value.actionError)

                vm.submitScheduleMutation(AgentId(1), 11L, ScheduleMutation.Edit(ScheduleTriggerSpec.DelaySeconds(60), "Updated build"))
                runCurrent()
                assertEquals("Could not update schedule #11: update refused", vm.state.value.actionError)
                assertEquals(
                    listOf<Triple<Long, ScheduleTriggerSpec?, String?>>(
                        Triple(11L, ScheduleTriggerSpec.DelaySeconds(60), "Updated build"),
                    ),
                    port.updates,
                )

                port.deleteError = null
                vm.submitScheduleMutation(AgentId(1), 10L, ScheduleMutation.Delete)
                runCurrent()
                assertNull(vm.state.value.actionError)
                assertEquals(listOf("delete:10", "update:11", "delete:10"), port.actions)
            } finally {
                vm.close()
            }
        }
    }
}

private fun managedEntry(
    id: Long,
    root: Int,
    env: String,
    cwd: String,
    at: Instant,
    name: String?,
) = ManagedScheduleEntry(
    record = ScheduleRecord(
        scheduleId = id,
        agentId = AgentId(root),
        triggerAt = at,
        description = "Schedule $id",
        createdAt = Instant.parse("2029-12-31T00:00:00Z"),
    ),
    sessionName = name,
    cwd = cwd,
    environmentId = env,
    environmentOnline = true,
)

private class TruthSessionActions : SessionGroupActions {
    val calls = mutableListOf<Pair<String, AgentId>>()
    override suspend fun open(row: SessionCatalogRow) { calls += "open" to row.rootAgentId }
    override suspend fun rename(row: SessionCatalogRow) { calls += "rename" to row.rootAgentId }
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) { calls += "archive:$archived" to rootAgentId }
    override suspend fun setCompletion(agentId: AgentId, outcome: AgentCompletionOutcome?) { calls += "completion:$outcome" to agentId }
    override suspend fun requestDelete(row: SessionCatalogRow) { calls += "delete" to row.rootAgentId }
    override suspend fun requestNewSession(environmentId: String?, cwd: String?) = Unit
}

private class TruthSchedulesPort : SchedulesCatalogPort {
    val snapshots = MutableStateFlow<List<ManagedScheduleEntry>>(emptyList())
    var subscriptions = 0
    var onSubscribe: (suspend kotlinx.coroutines.flow.FlowCollector<List<ManagedScheduleEntry>>.() -> Unit)? = null
    var deleteError: Throwable? = null
    var updateError: Throwable? = null
    val actions = mutableListOf<String>()
    val updates = mutableListOf<Triple<Long, ScheduleTriggerSpec?, String?>>()

    override suspend fun listAllSchedules(): List<ManagedScheduleEntry> = snapshots.value

    override fun getSchedulesFlow() = flow {
        subscriptions++
        val custom = onSubscribe
        if (custom != null) custom() else emitAll(snapshots)
    }

    override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) {
        actions += "update:$scheduleId"
        updates += Triple(scheduleId, trigger, description)
        updateError?.let { throw it }
    }

    override suspend fun deleteSchedule(scheduleId: Long) {
        actions += "delete:$scheduleId"
        deleteError?.let { throw it }
    }
}
