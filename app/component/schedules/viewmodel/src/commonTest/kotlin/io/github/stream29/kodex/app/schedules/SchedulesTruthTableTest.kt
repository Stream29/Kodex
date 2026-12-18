package io.github.stream29.kodex.app.schedules

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import kotlin.test.*
import kotlin.time.Instant

private val truthBaseInstant = Instant.parse("2030-05-01T12:00:00Z")
private val truthLaterInstant = Instant.parse("2030-06-01T09:30:00Z")

val schedulesDraftTruthTableTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    val baseInstant = truthBaseInstant
    val laterInstant = truthLaterInstant
    val daily = "CRON_TZ=Asia/Shanghai 0 9 * * *"
    val oneShot = ScheduleItem(1L, "Check build", "Review the build log.", null, baseInstant)
    val recurring = ScheduleItem(2L, "Daily digest", "Summarize changes.\nInclude links.", daily, baseInstant)
    test("ScheduleEditDraft.from initializes mode and fields from one-shot vs recurring item") {
        assertEquals(
            ScheduleEditDraft(
                description = "Check build",
                message = "Review the build log.",
                enabled = true,
                mode = ScheduleEditMode.At,
                at = baseInstant.toString(),
                delaySeconds = "",
                cron = "",
            ),
            ScheduleEditDraft.from(oneShot),
        )

        assertEquals(
            ScheduleEditDraft(
                description = "Daily digest",
                message = "Summarize changes.\nInclude links.",
                enabled = true,
                mode = ScheduleEditMode.Cron,
                at = baseInstant.toString(),
                delaySeconds = "",
                cron = daily,
            ),
            ScheduleEditDraft.from(recurring),
        )
    }

    test("Paused schedules keep the original one-shot instant or an empty cron instant without advertising a next fire") {
        assertTrue(scheduleTriggerTimeLabel(oneShot, baseInstant).startsWith("Next Today "))
        for (item in listOf(oneShot.copy(enabled = false), recurring.copy(enabled = false, nextTriggerAt = null))) {
            val draft = ScheduleEditDraft.from(item)
            assertFalse(draft.enabled)
            assertEquals(item.message, draft.message)
            assertEquals(if (item.cron == null) ScheduleEditMode.At else ScheduleEditMode.Cron, draft.mode)
            assertEquals(if (item.cron == null) baseInstant.toString() else "", draft.at)
            assertEquals(item.cron.orEmpty(), draft.cron)
            assertEquals("Paused", scheduleTriggerTimeLabel(item, baseInstant))
            assertNull(draft.validationError())
            assertFalse(draft.changesFrom(item).changed)
            assertEquals(ScheduleMutation.Edit(message = "Revised"), draft.copy(message = "Revised").changesFrom(item))
            assertEquals(ScheduleMutation.Edit(enabled = true), draft.copy(enabled = true).changesFrom(item))
            assertEquals("Resume", item.toggleLabel)
            assertEquals(ScheduleMutation.Edit(enabled = true), item.toggleMutation())
        }
    }

    test("Period labels include the cron time zone and keep unsupported patterns verbatim") {
        assertEquals("Daily 09:00 (Asia/Shanghai)", recurring.periodLabel)
        assertEquals("Once", oneShot.periodLabel)
        assertEquals("Mon 09:00 (UTC)", schedulePeriodLabel("CRON_TZ=UTC 0 9 * * Mon"))
        assertEquals("Mon 09:00 (+08:00)", schedulePeriodLabel("CRON_TZ=+08:00 0 9 * * 1"))
        assertEquals("Hourly (Asia/Shanghai)", schedulePeriodLabel("CRON_TZ=Asia/Shanghai 0 * * * *"))
        assertEquals("Hourly at :05 (UTC)", schedulePeriodLabel("CRON_TZ=UTC 5 * * * *"))
        for (cron in listOf("CRON_TZ=UTC 0 9 * * 1-5", "0 9 * * *")) {
            assertEquals("Cron: $cron", schedulePeriodLabel(cron))
        }
    }

    test("Blank descriptions and messages cannot be submitted") {
        for (item in listOf(oneShot, recurring)) {
            val draft = ScheduleEditDraft.from(item)
            for (invalid in listOf(draft.copy(description = " \t"), draft.copy(message = " \n"), draft.copy(message = ""))) {
                assertNotNull(invalid.validationError())
                assertFailsWith<IllegalArgumentException> { invalid.changesFrom(item) }
            }
        }
    }

    test("validationError validates only the active mode across At, DelaySeconds, and Cron") {
        val at = ScheduleEditDraft.from(oneShot)
        val delay = at.copy(mode = ScheduleEditMode.DelaySeconds)
        val cron = ScheduleEditDraft.from(recurring)
        // Valid inputs per mode even when inactive mode fields are invalid.
        val validDrafts = listOf(
            at.copy(delaySeconds = "bad", cron = "bad cron"),
            at.copy(at = "  2030-05-01T12:00:00+08:00  ", delaySeconds = "-1"),
            delay.copy(at = "not-an-instant", delaySeconds = "1", cron = "bad cron"),
            delay.copy(at = "", delaySeconds = " 3600 ", cron = "99 * * * *"),
            cron.copy(at = "bad", delaySeconds = "0", cron = "CRON_TZ=UTC */5 * * * *"),
            cron.copy(at = "", delaySeconds = "-5", cron = "  CRON_TZ=Asia/Shanghai  0 9 * * Mon  "),
            cron.copy(cron = "CRON_TZ=Unknown/Zone 0 9 * * *"),
        )
        for (draft in validDrafts) {
            assertNull(draft.validationError(), "Expected valid draft: $draft")
        }

        // Invalid At drafts.
        for (badAt in listOf("", "   ", "2030-05-01", "2030-05-01T12:00:00", "not-a-date")) {
            val err = at.copy(at = badAt).validationError()
            assertNotNull(err, "Expected invalid At for '$badAt'")
            assertTrue("ISO-8601" in err, err)
        }

        // Invalid DelaySeconds drafts.
        for (badDelay in listOf("", "  ", "0", "-1", "-100", "1.5", "abc", "999999999999999999999")) {
            val err = delay.copy(delaySeconds = badDelay).validationError()
            assertNotNull(err, "Expected invalid DelaySeconds for '$badDelay'")
            assertTrue("positive whole number" in err, err)
        }

        // Invalid Cron drafts.
        for (badCron in listOf(
            "", "   ", "0 9 * * *", "CRON_TZ= 0 9 * * *", "CRON_TZ=localtime 0 9 * * *",
            "CRON_TZ=UTC * * * *", "CRON_TZ=UTC * * * * * *", "CRON_TZ=UTC 60 * * * *",
            "CRON_TZ=UTC 0 24 * * *", "CRON_TZ=UTC 0 9 * * 9",
        )) {
            val err = cron.copy(cron = badCron).validationError()
            assertNotNull(err, "Expected invalid Cron for '$badCron'")
        }
    }

    test("Message and enabled changes are independent and preserve the full message") {
        val draft = ScheduleEditDraft.from(oneShot)
        val message = "  First line\nSecond line  "
        val messageOnly = draft.copy(message = message).changesFrom(oneShot)
        assertTrue(messageOnly.changed)
        assertEquals(ScheduleMutation.Edit(message = message), messageOnly)
        val pause = draft.copy(enabled = false).changesFrom(oneShot)
        assertTrue(pause.changed)
        assertEquals(ScheduleMutation.Edit(enabled = false), pause)
        assertEquals("Pause", oneShot.toggleLabel)
        assertEquals(pause, oneShot.toggleMutation())
        assertEquals(
            ScheduleMutation.Edit(ScheduleTriggerSpec.At(laterInstant), "Later", message, false),
            draft.copy(at = laterInstant.toString(), description = "Later", message = message, enabled = false).changesFrom(oneShot),
        )
    }

    test("changesFrom truth table computes minimal changed trigger and description") {
        // Unchanged one-shot -> changed=false.
        assertEquals(
            ScheduleEditChanges(null, null),
            ScheduleEditDraft.from(oneShot).changesFrom(oneShot),
        )
        assertFalse(ScheduleEditDraft.from(oneShot).changesFrom(oneShot).changed)

        // One-shot description-only change.
        assertEquals(
            ScheduleEditChanges(null, "Updated"),
            ScheduleEditDraft.from(oneShot).copy(description = "Updated").changesFrom(oneShot),
        )

        // One-shot trigger-only change in At, Cron, DelaySeconds modes.
        assertEquals(
            ScheduleEditChanges(ScheduleTriggerSpec.At(laterInstant), null),
            ScheduleEditDraft.from(oneShot).copy(at = " $laterInstant ").changesFrom(oneShot),
        )
        assertEquals(
            ScheduleEditChanges(ScheduleTriggerSpec.Cron("CRON_TZ=UTC */5 * * * *"), "Review build"),
            ScheduleEditDraft.from(oneShot)
                .copy(mode = ScheduleEditMode.Cron, cron = " CRON_TZ=UTC  */5 * * * * ", description = "Review build")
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
            ScheduleEditDraft.from(recurring).copy(cron = " CRON_TZ=Asia/Shanghai   0  9 * * * ").changesFrom(recurring),
        )
        assertEquals(
            ScheduleEditChanges(trigger = ScheduleTriggerSpec.Cron("CRON_TZ=UTC 0 9 * * *")),
            ScheduleEditDraft.from(recurring).copy(cron = " CRON_TZ=UTC  0 9 * * * ").changesFrom(recurring),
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
            ScheduleEditDraft.from(oneShot).copy(mode = ScheduleEditMode.Cron, cron = "CRON_TZ=UTC 75 * * * *").changesFrom(oneShot)
        }
        assertFailsWith<IllegalArgumentException> {
            ScheduleEditDraft.from(oneShot).copy(mode = ScheduleEditMode.DelaySeconds, delaySeconds = "0").changesFrom(oneShot)
        }
    }
}
