package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.contract.formatZonedCron
import io.github.stream29.kodex.agentschedule.contract.parseZonedCron
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

public actual fun ScheduleEditDraft.Companion.from(record: ScheduleItem): ScheduleEditDraft = ScheduleEditDraft(
    description = record.description,
    message = record.message,
    enabled = record.enabled,
    mode = if (record.cron == null) ScheduleEditMode.At else ScheduleEditMode.Cron,
    at = record.nextTriggerAt?.toString().orEmpty(),
    delaySeconds = "",
    cron = record.cron.orEmpty(),
)

public actual fun ScheduleEditDraft.changesFrom(record: ScheduleItem): ScheduleEditChanges {
    val trigger = validateAndParseTrigger().takeUnless {
        when (it) {
            is ScheduleTriggerSpec.At -> record.cron == null && it.triggerAt == record.nextTriggerAt
            is ScheduleTriggerSpec.Cron -> it.expression == record.cron?.let(::canonicalCron)
            is ScheduleTriggerSpec.DelaySeconds -> false
        }
    }
    return ScheduleEditChanges(
        trigger = trigger,
        description = description.takeUnless { it == record.description },
        message = message.takeUnless { it == record.message },
        enabled = enabled.takeUnless { it == record.enabled },
    )
}

private fun canonicalCron(raw: String): String {
    val parsed = parseZonedCron(raw.trim())
    return formatZonedCron(parsed.zoneId, parsed.cron.value)
}

private fun ScheduleEditDraft.validateAndParseTrigger(): ScheduleTriggerSpec {
    if (description.isBlank()) {
        throw ScheduleDraftValidationException(ScheduleEditField.Description, "Enter a description.")
    }
    if (message.isBlank()) {
        throw ScheduleDraftValidationException(ScheduleEditField.Message, "Enter a message.")
    }
    return when (mode) {
        ScheduleEditMode.At -> ScheduleTriggerSpec.At(
            Instant.parseOrNull(at.trim())
                ?: throw ScheduleDraftValidationException(
                    ScheduleEditField.At,
                    "Enter an ISO-8601 instant with a time zone (e.g. 2030-05-01T12:00:00Z).",
                ),
        )
        ScheduleEditMode.DelaySeconds -> ScheduleTriggerSpec.DelaySeconds(
            delaySeconds.trim().toLongOrNull()?.takeIf { it > 0 }
                ?: throw ScheduleDraftValidationException(
                    ScheduleEditField.DelaySeconds,
                    "Enter a positive whole number of seconds.",
                ),
        )
        ScheduleEditMode.Cron -> ScheduleTriggerSpec.Cron(
            try {
                canonicalCron(cron)
            } catch (failure: IllegalArgumentException) {
                throw ScheduleDraftValidationException(
                    ScheduleEditField.Cron,
                    failure.message?.takeIf(String::isNotBlank) ?: failure.toString(),
                    failure,
                )
            },
        )
    }
}

public actual fun scheduleTriggerTimeLabel(item: ScheduleItem, now: Instant): String {
    if (!item.enabled) return "Paused"
    val instant = item.nextTriggerAt ?: return "No next trigger"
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
    val parsed = try {
        parseZonedCron(cron)
    } catch (_: IllegalArgumentException) {
        return "Cron: $cron"
    }
    val (minute, hour, day, month, weekday) = parsed.cron.value.split(' ')
    val m = minute.toIntOrNull() ?: return "Cron: $cron"
    if (day != "*" || month != "*") return "Cron: $cron"
    val mm = m.toString().padStart(2, '0')
    val zone = "(${parsed.zoneId})"
    if (hour == "*" && weekday == "*") return if (m == 0) "Hourly $zone" else "Hourly at :$mm $zone"
    val h = hour.toIntOrNull() ?: return "Cron: $cron"
    val time = "${h.toString().padStart(2, '0')}:$mm"
    if (weekday == "*") return "Daily $time $zone"
    val days = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    val weekdayLabel = weekday.toIntOrNull()?.let(days::getOrNull)
        ?: days.firstOrNull { it.equals(weekday, ignoreCase = true) }
        ?: return "Cron: $cron"
    return "$weekdayLabel $time $zone"
}
