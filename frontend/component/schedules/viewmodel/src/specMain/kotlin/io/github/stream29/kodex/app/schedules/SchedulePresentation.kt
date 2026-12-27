package io.github.stream29.kodex.app.schedules

import kotlin.time.Instant

public enum class ScheduleEditMode { At, DelaySeconds, Cron }

public enum class ScheduleEditField {
    Description,
    Message,
    At,
    DelaySeconds,
    Cron,
}

public data class ScheduleValidationError(
    public val field: ScheduleEditField?,
    public val message: String,
)

public class ScheduleDraftValidationException(
    public val field: ScheduleEditField?,
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/** The validated draft delta is the exact edit submitted by either renderer. */
public typealias ScheduleEditChanges = ScheduleMutation.Edit

/** Text fields shared by the Web and Mosaic editors. Only the selected trigger is validated. */
public data class ScheduleEditDraft(
    public val description: String,
    public val message: String,
    public val enabled: Boolean,
    public val mode: ScheduleEditMode,
    public val at: String,
    public val delaySeconds: String,
    public val cron: String,
) {
    public companion object
}

public expect fun ScheduleEditDraft.Companion.from(record: ScheduleItem): ScheduleEditDraft
/** @throws IllegalArgumentException for blank text or an invalid trigger. */
public expect fun ScheduleEditDraft.changesFrom(record: ScheduleItem): ScheduleEditChanges

/** Displays "Paused" or the next trigger in the local time zone, not the cron time zone. */
public expect fun scheduleTriggerTimeLabel(item: ScheduleItem, now: Instant = kotlin.time.Clock.System.now()): String
public expect fun schedulePeriodLabel(cron: String): String
