package io.github.stream29.kodex.scheduler.contract

import kotlinx.datetime.TimeZone
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Instant

private const val MicrosPerSecond = 1_000_000L
private const val NanosPerMicro = 1_000

// PostgreSQL's MIN_TIMESTAMP and END_TIMESTAMP, converted from the 2000 epoch to 1970.
private const val PgMinimumSecond = -210_866_803_200L
private const val PgEndSecond = 9_224_318_016_000L

public actual fun normalizeJobInstant(instant: Instant): Instant {
    require(instant.epochSeconds in PgMinimumSecond until PgEndSecond) { "Job time is outside PostgreSQL's finite range." }
    val micros = (instant.nanosecondsOfSecond + NanosPerMicro - 1) / NanosPerMicro
    return fromPgTime(instant.epochSeconds, micros.toLong())
}

public actual fun positiveJobMicros(duration: Duration): Long {
    require(duration.isFinite() && duration.isPositive()) { "Job duration must be finite and positive." }
    return duration.toComponents { seconds, nanos ->
        val micros = (nanos + NanosPerMicro - 1) / NanosPerMicro
        require(seconds <= (Long.MAX_VALUE - micros) / MicrosPerSecond) { "Job duration exceeds signed microseconds." }
        seconds * MicrosPerSecond + micros
    }
}

public actual fun checkedAdd(instant: Instant, duration: Duration): Instant =
    addMicros(instant, positiveJobMicros(duration))

public actual fun RetryPolicy.retryAt(due: Instant, now: Instant, attempt: Int): Instant {
    require(attempt > 0) { "Job attempt must be positive." }
    val limit = positiveJobMicros(cap)
    var micros = positiveJobMicros(base)
    var remaining = attempt - 1
    while (remaining > 0 && micros < limit) {
        micros = if (micros > limit / 2) limit else micros * 2
        remaining--
    }
    return maxOf(normalizeJobInstant(due), addMicros(now, micros))
}

public actual fun ScheduleSpec.normalized(): ScheduleSpec = when (this) {
    is ScheduleSpec.OneShot -> copy(at = normalizeJobInstant(at))
    is ScheduleSpec.Cron -> copy(first = normalizeJobInstant(first))
    is ScheduleSpec.FixedDelay -> copy(
        interval = positiveJobMicros(interval).microseconds,
        first = normalizeJobInstant(first),
    )
}

public actual fun nextCronAfter(expression: String, zone: TimeZone, due: Instant, now: Instant): Instant =
    normalizeJobInstant(evaluateCronAfter(expression, maxOf(due, now), zone))

public actual fun ScheduleSpec.nextAfter(due: Instant, now: Instant): Instant? = when (this) {
    is ScheduleSpec.OneShot -> null
    is ScheduleSpec.Cron -> nextCronAfter(expression.value, zone, due, now)
    is ScheduleSpec.FixedDelay -> checkedAdd(maxOf(due, now), interval)
}

private fun addMicros(instant: Instant, micros: Long): Instant {
    val base = normalizeJobInstant(instant)
    // Both terms are strictly bounded and fit Long when split at the second boundary.
    return fromPgTime(
        base.epochSeconds + micros / MicrosPerSecond,
        base.nanosecondsOfSecond / NanosPerMicro + micros % MicrosPerSecond,
    )
}

private fun fromPgTime(second: Long, micros: Long): Instant {
    val seconds = second + micros / MicrosPerSecond
    require(seconds in PgMinimumSecond until PgEndSecond) { "Job time is outside PostgreSQL's finite range." }
    return Instant.fromEpochSeconds(seconds, micros % MicrosPerSecond * NanosPerMicro)
}
