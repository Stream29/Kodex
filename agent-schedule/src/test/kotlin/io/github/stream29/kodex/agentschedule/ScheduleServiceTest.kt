package io.github.stream29.kodex.agentschedule

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobSnapshot
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.Version
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant

val scheduleServiceTest by testSuite {
    val now = Instant.parse("2026-12-10T00:05:00.000000001Z")
    val rounded = Instant.parse("2026-12-10T00:05:00.000001Z")
    val past = Instant.parse("2026-12-06T00:05:00Z")
    val future = Instant.parse("2026-12-11T00:05:00Z")
    val root = LockedScheduleRoot(AgentId(7), AgentId(7), RevertClock(4L))
    val row = StoredScheduleRow(42L, root.rootAgentId, "label", "body", true, past, StoredScheduleTrigger.OneShot(past))
    val cron = StoredScheduleTrigger.Cron("5 8 * * *", "+08:00")

    test("enabled records order by due time, null last, then ID; paused records only by ID") {
        fun record(id: Long, due: Instant?, enabled: Boolean = true) = ScheduleRecord(
            scheduleId = id, agentId = root.rootAgentId, triggerAt = due, enabled = enabled,
            description = "label", message = "body", createdAt = past,
        )
        val records = listOf(
            record(2, past, false), record(6, past), record(3, null),
            record(4, future), record(1, future, false), record(5, past),
        )
        assertEquals(listOf(5L, 6L, 4L, 3L, 1L, 2L), records.sortedWith(ScheduleRecordComparator).map { it.scheduleId })
    }

    test("absolute and relative times round up before storage") {
        val at = resolveTrigger(ScheduleTriggerSpec.At(now), past)
        assertEquals(ScheduleSpec.OneShot(rounded), at)
        assertEquals(StoredScheduleTrigger.OneShot(rounded), at.toStoredTrigger())
        val delay = resolveTrigger(ScheduleTriggerSpec.DelaySeconds(60), now)
        assertEquals(ScheduleSpec.OneShot(Instant.parse("2026-12-10T00:06:00.000001Z")), delay)
    }

    test("only resuming clamps one-shot jobs, including a simultaneous trigger edit") {
        val paused = row.copy(enabled = false)
        val overdue = ScheduleSpec.OneShot(past)
        val immediate = JobEdit.Upsert(ScheduleSpec.OneShot(rounded), Guard.Missing)
        assertEquals(JobEdit.Cancel, jobEdit(row, false, null, null, now))
        assertEquals(JobEdit.Cancel, jobEdit(paused, false, overdue, null, now))
        assertEquals(immediate, jobEdit(paused, true, null, null, now))
        assertEquals(immediate, jobEdit(paused, true, overdue, null, now))
        val later = paused.copy(trigger = StoredScheduleTrigger.OneShot(future))
        assertEquals(JobEdit.Upsert(ScheduleSpec.OneShot(future), Guard.Missing), jobEdit(later, true, null, null, now))
        assertEquals(JobEdit.Upsert(overdue, Guard.Missing), jobEdit(row, true, null, null, now))
    }

    test("zoned cron resumes strictly after the boundary without replaying missed days") {
        val trigger = ScheduleTriggerSpec.Cron("  CRON_TZ=+08:00  5 8 * * *  ")
        val initial = assertIs<ScheduleSpec.Cron>(resolveTrigger(trigger, past))
        assertEquals(cron, initial.toStoredTrigger())
        assertEquals(Instant.parse("2026-12-07T00:05:00Z"), initial.first)
        val paused = row.copy(enabled = false, trigger = cron)
        val edit = assertIs<JobEdit.Upsert>(jobEdit(paused, true, null, null, Instant.parse("2026-12-10T00:05:00Z")))
        assertEquals(Guard.Missing, edit.guard)
        assertEquals(future, assertIs<ScheduleSpec.Cron>(edit.spec).first)
    }

    test("live metadata edits preserve the job; replacements use the observed version") {
        val version = Version(3, 2)
        val due = ScheduleSpec.OneShot(past)
        val changed = ScheduleSpec.OneShot(future)
        val job = JobSnapshot(version, due, past, JobStatus.Scheduled, 0, null)
        for (status in listOf(JobStatus.Scheduled, JobStatus.Claimed)) {
            val live = job.copy(status = status)
            assertEquals(JobEdit.Keep, jobEdit(row, true, null, live, now))
            assertEquals(JobEdit.Upsert(changed, Guard.At(version)), jobEdit(row, true, changed, live, now))
        }
        val dead = job.copy(status = JobStatus.DeadLetter)
        assertEquals(JobEdit.ReplaceDeadLetter(due, version), jobEdit(row, true, null, dead, now))
        assertEquals(JobEdit.ReplaceDeadLetter(changed, version), jobEdit(row, true, changed, dead, now))
    }

    test("absent and paused rows consume no sequence; one-shot leaves no row to fire again") {
        assertNull(scheduleFire(row.copy(enabled = false), root) { error("paused") })
        val once = assertNotNull(scheduleFire(row, root) { 1L })
        assertNull(once.remaining)
        assertNull(scheduleFire(once.remaining, root) { error("consumed") })
    }

    test("cron retains the schedule and delivery identity follows the schedule sequence and locked epoch") {
        val recurring = row.copy(trigger = cron)
        val first = assertNotNull(scheduleFire(recurring, root) { 8L })
        assertEquals(recurring, first.remaining)
        val resumed = first.remaining?.copy(message = "edited")
        val replay = assertNotNull(scheduleFire(resumed, root) { 8L })
        val next = assertNotNull(scheduleFire(resumed, root) { 9L })
        assertEquals("schedule:42:fire:8", first.command.sourceEventId)
        assertEquals(first.command.sourceEventId, replay.command.commandId)
        assertEquals("schedule:42:fire:9", next.command.sourceEventId)
        assertEquals(next.command.sourceEventId, next.command.commandId)
        assertEquals(RevertClock(4L), next.command.targetRevertClock)
        assertEquals(root.rootAgentId, next.command.ownerAgentId)
        assertEquals(StableScheduleEvent(42L, "label", "edited"), next.command.events.single())
    }

    test("empty edits, blank text and invalid zones fail before a row change can be derived") {
        assertFailsWith<IllegalArgumentException> { validateScheduleUpdate(null, null, null, null) }
        assertFailsWith<IllegalArgumentException> { validateScheduleUpdate(null, " ", null, null) }
        assertFailsWith<IllegalArgumentException> { validateScheduleUpdate(null, null, "\n\t", null) }
        assertFailsWith<IllegalArgumentException> {
            resolveTrigger(ScheduleTriggerSpec.Cron("CRON_TZ=Invalid/Zone 0 9 * * *"), now)
        }
        validateScheduleUpdate(null, null, null, false)
    }
}
