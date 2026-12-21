package io.github.stream29.kodex.scheduler.contract

import kotlinx.datetime.TimeZone
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Rounds up to a UTC microsecond in the finite PostgreSQL timestamp range.
 * @throws IllegalArgumentException if the input or rounded value is outside that range.
 */
public expect fun normalizeJobInstant(instant: Instant): Instant

/**
 * Rounds a strictly positive duration up to a microsecond count.
 * @throws IllegalArgumentException for infinity, non-positive durations or microsecond overflow.
 */
public expect fun positiveJobMicros(duration: Duration): Long

/**
 * Adds an upward-normalized instant and positive duration.
 * @throws IllegalArgumentException if either operand or the result is outside its finite domain.
 */
public expect fun checkedAdd(instant: Instant, duration: Duration): Instant

/** Returns `max(due, now + min(cap, base * 2^(attempt - 1)))`, with an exact microsecond backoff. */
public expect fun RetryPolicy.retryAt(due: Instant, now: Instant, attempt: Int): Instant

/** Normalizes the initial time and any interval before persisting the schedule. */
public expect fun ScheduleSpec.normalized(): ScheduleSpec

/**
 * Computes the next logical time following success; null means the one-shot is complete.
 * Recurring jobs skip missed firings, advancing from `max(due, now)`.
 * @throws IllegalArgumentException if the recurrence has no next firing or exceeds the scheduler time domain.
 */
public expect fun ScheduleSpec.nextAfter(due: Instant, now: Instant): Instant?

/**
 * Computes and normalizes the next Cron firing strictly after `max(due, now)`, using [zone].
 * @throws IllegalArgumentException if [expression] is not a valid five-field Cron expression,
 * [zone] is unsupported, an instant is outside the scheduler time domain, or there is no occurrence
 * through the year of the initial candidate date plus eight.
 */
public expect fun nextCronAfter(expression: String, zone: TimeZone, due: Instant, now: Instant): Instant
