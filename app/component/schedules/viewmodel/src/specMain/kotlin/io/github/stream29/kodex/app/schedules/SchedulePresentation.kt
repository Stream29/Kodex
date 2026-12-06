package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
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

public expect fun ScheduleEditDraft.Companion.from(record: ScheduleRecord): ScheduleEditDraft
public expect fun ScheduleEditDraft.validationError(): String?
/** @throws IllegalArgumentException when this draft has an invalid trigger. */
public expect fun ScheduleEditDraft.changesFrom(record: ScheduleRecord): ScheduleEditChanges

/** Displays the next scheduled instant in the renderer's local time zone, not the cron time zone. */
public expect fun scheduleTriggerTimeLabel(instant: Instant): String
public expect fun ScheduleSessionGroup.sessionLabel(): String
public expect fun ManagedScheduleEntry.subagentLabel(): String?
public expect fun ManagedScheduleEntry.openTargetLabel(): String
