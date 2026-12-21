package io.github.stream29.kodex.scheduler.contract

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.minus
import kotlinx.datetime.number
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

internal actual fun validateCronSyntax(value: String) {
    parseCron(value)
}

public actual fun nextCronTriggerAt(expr: CronExpression, after: Instant, zone: TimeZone): Instant =
    evaluateCronAfter(expr.value, after, zone)

internal fun evaluateCronAfter(expression: String, after: Instant, zone: TimeZone): Instant {
    val cron = parseCron(expression)
    val rules = cronTimeRules(zone)
    // A local date can be at most one day behind its UTC date (offsets are bounded by 18h).
    normalizeJobInstant(after)
    // Use the original instant: rounding just before midnight must not change the lower bound.
    var date = after.toLocalDateTime(TimeZone.UTC).date.minus(1, DateTimeUnit.DAY)
    val lastYear = date.year + 8
    var best: Instant? = null
    while (date.year <= lastYear) {
        val midnight = LocalDateTime(date.year, date.month, date.day, 0, 0)
        // Even the maximum possible offset cannot make this or any subsequent day earlier.
        if (best != null && rules.earliest(midnight) >= best) break

        if (date.month.number !in cron.months) {
            date = if (date.month.number == 12) LocalDate(date.year + 1, 1, 1)
            else LocalDate(date.year, date.month.number + 1, 1)
            continue
        }
        val tomorrow = date.plus(1, DateTimeUnit.DAY)
        if (cron.matches(date) && rules.latest(LocalDateTime(tomorrow.year, tomorrow.month, tomorrow.day, 0, 0)) > after) {
            candidates@ for (hour in cron.hours) {
                for (minute in cron.minutes) {
                    val wall = LocalDateTime(date.year, date.month, date.day, hour, minute)
                    if (best != null && rules.earliest(wall) >= best) break@candidates
                    if (rules.latest(wall) <= after) continue
                    for (candidate in rules.instants(wall)) {
                        if (candidate > after && (best == null || candidate < best)) best = candidate
                    }
                }
            }
        }
        date = tomorrow
    }
    return best?.let(::normalizeJobInstant)
        ?: throw IllegalArgumentException("Cron expression '$expression' produces no valid trigger within the search horizon.")
}

internal interface CronTimeRules {
    fun earliest(wall: LocalDateTime): Instant
    fun latest(wall: LocalDateTime): Instant
    fun instants(wall: LocalDateTime): List<Instant>
}

internal expect fun cronTimeRules(zone: TimeZone): CronTimeRules

private class ParsedCron(
    val minutes: List<Int>,
    val hours: List<Int>,
    val daysOfMonth: Field,
    val months: Set<Int>,
    val weekdays: Field,
) {
    fun matches(date: LocalDate): Boolean {
        val dom = date.day in daysOfMonth.values
        val dow = date.dayOfWeek.isoDayNumber % 7
        val dayOfWeek = dow in weekdays.values || (dow == 0 && 7 in weekdays.values)
        return if (daysOfMonth.wildcard || weekdays.wildcard) dom && dayOfWeek else dom || dayOfWeek
    }
}

private class Field(val values: Set<Int>, val wildcard: Boolean)

private val Months = listOf("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC")
private val Weekdays = listOf("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT")

private fun parseCron(value: String): ParsedCron {
    val trimmed = value.trim()
    require(trimmed.isNotEmpty()) { "Cron expression must not be blank." }
    val fields = trimmed.split(Regex("\\s+"))
    require(fields.size == 5) {
        "Invalid 5-field cron expression '$value': expected 5 fields (minute hour day-of-month month day-of-week), got ${fields.size}."
    }
    return ParsedCron(
        parseField(fields[0], 0..59, "minute").values.sorted(),
        parseField(fields[1], 0..23, "hour").values.sorted(),
        parseField(fields[2], 1..31, "day-of-month"),
        parseField(fields[3], 1..12, "month", Months).values,
        parseField(fields[4], 0..7, "day-of-week", Weekdays),
    )
}

private fun parseField(raw: String, bounds: IntRange, name: String, aliases: List<String> = emptyList()): Field {
    fun atom(token: String): Int {
        val alias = aliases.indexOf(token.uppercase())
        val value = (if (alias >= 0) bounds.first + alias else token.asciiInt())
            ?: throw IllegalArgumentException("Invalid value '$token' in cron $name field.")
        require(value in bounds) { "Value $value out of range $bounds in cron $name field." }
        return value
    }

    val values = mutableSetOf<Int>()
    for (part in raw.split(',')) {
        require(part.isNotEmpty()) { "Empty list element in cron $name field '$raw'." }
        val stepParts = part.split('/')
        require(stepParts.size <= 2) { "Invalid step syntax '$part' in cron $name field." }
        val step = if (stepParts.size == 2) {
            val parsed = stepParts[1].asciiInt()
                ?: throw IllegalArgumentException("Invalid step '${stepParts[1]}' in cron $name field.")
            require(parsed > 0) { "Cron $name step must be >= 1, got $parsed." }
            parsed
        } else {
            1
        }
        val base = stepParts.first()
        val range = when {
            base == "*" -> bounds
            '-' in base -> {
                val limits = base.split('-')
                require(limits.size == 2) { "Invalid range '$base' in cron $name field." }
                val first = atom(limits[0])
                val last = atom(limits[1])
                require(first <= last) { "Cron $name range start $first must not exceed end $last in '$part'." }
                first..last
            }
            else -> {
                val first = atom(base)
                first..(if (stepParts.size == 2) bounds.last else first)
            }
        }
        values.addAll(range step step)
    }
    return Field(values, raw.startsWith('*'))
}

private fun String.asciiInt(): Int? = takeIf { token -> token.all { it in '0'..'9' } }?.toIntOrNull()
