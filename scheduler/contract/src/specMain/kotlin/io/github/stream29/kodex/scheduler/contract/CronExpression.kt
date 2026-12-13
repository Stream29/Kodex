package io.github.stream29.kodex.scheduler.contract

import kotlinx.datetime.TimeZone
import kotlin.jvm.JvmInline
import kotlin.time.Instant

/**
 * A five-field `minute hour day-of-month month day-of-week` expression.
 * Lists, inclusive ranges, steps and month/weekday names are accepted; this validates syntax,
 * not whether the expression has an occurrence in any particular calendar or zone.
 * @throws IllegalArgumentException when [value] is not a valid five-field expression.
 */
@JvmInline
public value class CronExpression(public val value: String) {
    init {
        validateCronSyntax(value)
    }
}

internal expect fun validateCronSyntax(value: String)

/**
 * Returns the earliest occurrence strictly after [after], using [zone]. The JVM resolves named
 * zones using their full rules: overlapped wall times fire twice and nonexistent wall times are skipped.
 * Other targets support fixed-offset zones, including UTC.
 * @throws IllegalArgumentException for an unsupported zone, an out-of-range instant, or no occurrence
 * through the year of the initial candidate date plus eight.
 */
public expect fun nextCronTriggerAt(expr: CronExpression, after: Instant, zone: TimeZone): Instant
