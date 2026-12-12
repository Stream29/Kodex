package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import kotlin.time.Instant

public enum class ScheduleEditMode { At, DelaySeconds, Cron }

/** Nullable fields represent values the editor leaves unchanged. */
public data class ScheduleEditChanges(
    public val trigger: ScheduleTriggerSpec?,
    public val description: String?,
) {
    public val changed: Boolean get() = trigger != null || description != null
}

/** Text fields shared by the Web and Mosaic editors. Only the selected trigger is validated. */
public data class ScheduleEditDraft(
    public val description: String,
    public val mode: ScheduleEditMode,
    public val at: String,
    public val delaySeconds: String,
    public val cron: String,
) {
    public companion object
}

public expect fun ScheduleEditDraft.Companion.from(record: ScheduleItem): ScheduleEditDraft
public expect fun ScheduleEditDraft.validationError(): String?
/** @throws IllegalArgumentException when this draft has an invalid trigger. */
public expect fun ScheduleEditDraft.changesFrom(record: ScheduleItem): ScheduleEditChanges

/** Displays "Next Today/Tomorrow/YYYY-MM-DD HH:mm" in the local time zone, not the cron time zone. */
public expect fun scheduleTriggerTimeLabel(instant: Instant, now: Instant = kotlin.time.Clock.System.now()): String
public expect fun schedulePeriodLabel(cron: String): String
