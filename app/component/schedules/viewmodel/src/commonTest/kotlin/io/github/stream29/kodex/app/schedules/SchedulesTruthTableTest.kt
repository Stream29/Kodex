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
}
