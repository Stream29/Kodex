package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Instant

public actual fun ScheduleEditDraft.Companion.from(record: ScheduleItem): ScheduleEditDraft = ScheduleEditDraft(
    description = record.description,
    mode = if (record.cron == null) ScheduleEditMode.At else ScheduleEditMode.Cron,
    at = record.nextTriggerAt.toString(),
    delaySeconds = "",
    cron = record.cron.orEmpty(),
)

public actual fun ScheduleEditDraft.validationError(): String? =
    try {
        parseTrigger()
        null
    } catch (failure: IllegalArgumentException) {
        failure.message ?: "Invalid schedule trigger."
    }

public actual fun ScheduleEditDraft.changesFrom(record: ScheduleItem): ScheduleEditChanges {
    val trigger = parseTrigger().takeUnless {
        when (it) {
            is ScheduleTriggerSpec.At -> record.cron == null && it.triggerAt == record.nextTriggerAt
            is ScheduleTriggerSpec.Cron -> it.expression == record.cron
            is ScheduleTriggerSpec.DelaySeconds -> false
        }
    }
    return ScheduleEditChanges(trigger, description.takeUnless { it == record.description })
}

private fun ScheduleEditDraft.parseTrigger(): ScheduleTriggerSpec = when (mode) {
    ScheduleEditMode.At -> ScheduleTriggerSpec.At(
        Instant.parseOrNull(at.trim())
            ?: throw IllegalArgumentException("Enter an ISO-8601 instant with a time zone (e.g. 2030-05-01T12:00:00Z)."),
    )
    ScheduleEditMode.DelaySeconds -> ScheduleTriggerSpec.DelaySeconds(
        delaySeconds.trim().toLongOrNull()?.takeIf { it > 0 }
            ?: throw IllegalArgumentException("Enter a positive whole number of seconds."),
    )
    ScheduleEditMode.Cron -> ScheduleTriggerSpec.Cron(cron.trim()).also {
        // Validate the expression, not the next due time; only the backend chooses the cron time zone.
        nextCronTriggerAt(it.expression, Clock.System.now(), TimeZone.UTC)
    }
}

public actual fun scheduleTriggerTimeLabel(instant: Instant, now: Instant): String {
    val zone = TimeZone.currentSystemDefault()
    val local = instant.toLocalDateTime(zone)
    val day = when (local.date.toEpochDays() - now.toLocalDateTime(zone).date.toEpochDays()) {
        0L -> "Today"
        1L -> "Tomorrow"
        else -> local.date.toString()
    }
    return "Next $day ${local.time.toString().take(5)}"
}

public actual fun schedulePeriodLabel(cron: String): String {
    val fields = cron.trim().split(Regex("\\s+"))
    if (fields.size == 5) {
        val (minute, hour, day, month, weekday) = fields
        val m = minute.toIntOrNull()?.takeIf { it in 0..59 }
        val h = hour.toIntOrNull()?.takeIf { it in 0..23 }
        if (m != null && day == "*" && month == "*") {
            if (hour == "*" && weekday == "*") return if (m == 0) "Hourly" else "Hourly at :${minute.padStart(2, '0')}"
            if (h != null) {
                val time = "${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}"
                if (weekday == "*") return "Daily $time"
                val days = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
                val weekdayLabel = weekday.toIntOrNull()?.let(days::getOrNull)
                    ?: days.firstOrNull { it.equals(weekday, ignoreCase = true) }
                if (weekdayLabel != null) return "$weekdayLabel $time"
            }
        }
    }
    return "Cron: $cron"
}
