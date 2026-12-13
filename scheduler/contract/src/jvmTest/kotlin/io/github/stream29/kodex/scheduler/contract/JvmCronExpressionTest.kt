package io.github.stream29.kodex.scheduler.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.datetime.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

private fun next(expr: String, after: String, zone: TimeZone = TimeZone.UTC): Instant =
    nextCronTriggerAt(CronExpression(expr), Instant.parse(after), zone)

val jvmCronExpressionTest by testSuite {
    test("steps, weekdays, Sunday aliases and day-of-month/day-of-week restrictions") {
        for ((expr, after, expected) in listOf(
            Triple("*/5 * * * *", "2026-11-15T10:00:00Z", "2026-11-15T10:05:00Z"),
            Triple("*/5 * * * *", "2026-11-15T10:00:01Z", "2026-11-15T10:05:00Z"),
            Triple("0 9 * * 1-5", "2026-11-15T08:00:00Z", "2026-11-16T09:00:00Z"),
            Triple("0 12 * * 0", "2026-11-15T08:00:00Z", "2026-11-15T12:00:00Z"),
            Triple("0 12 * * 7", "2026-11-15T08:00:00Z", "2026-11-15T12:00:00Z"),
            Triple("0 0 20 * MON", "2026-11-15T12:00:00Z", "2026-11-16T00:00:00Z"),
            Triple("0 0 */2 * MON", "2026-11-15T12:00:00Z", "2026-11-23T00:00:00Z"),
            Triple("0 0 1-31/2 * MON", "2026-11-15T12:00:00Z", "2026-11-16T00:00:00Z"),
        )) {
            assertEquals(Instant.parse(expected), next(expr, after), expr)
        }
        assertEquals(
            Instant.parse("2026-11-16T01:30:00Z"),
            next("30 9 * * *", "2026-11-15T02:00:00Z", TimeZone.of("Asia/Shanghai")),
        )
    }

    test("returns both instants of 23-hour, 1-hour and 30-minute overlaps in chronological order") {
        for ((zoneId, expr, first, second) in listOf(
            Overlap("Pacific/Kwajalein", "0 12 * * *", "1969-09-30T01:00:00Z", "1969-10-01T00:00:00Z"),
            Overlap("America/New_York", "30 1 * * *", "2026-11-01T05:30:00Z", "2026-11-01T06:30:00Z"),
            Overlap("Australia/Lord_Howe", "45 1 * * *", "2026-04-04T14:45:00Z", "2026-04-04T15:15:00Z"),
        )) {
            val zone = TimeZone.of(zoneId)
            val firstInstant = Instant.parse(first)
            val justBefore = Instant.fromEpochSeconds(firstInstant.epochSeconds - 1)
            assertEquals(firstInstant, nextCronTriggerAt(CronExpression(expr), justBefore, zone))
            assertEquals(Instant.parse(second), next(expr, first, zone))
        }
    }

    test("a candidate on the previous local day beats a candidate on a later day in the Kwajalein rollback") {
        val zone = TimeZone.of("Pacific/Kwajalein")
        assertEquals(Instant.parse("1969-10-01T11:00:00Z"), next("0 0,23 * * *", "1969-10-01T10:01:00Z", zone))
    }

    test("skips nonexistent wall times and resolves Gregorian leap days across a non-leap century") {
        assertEquals(
            Instant.parse("2026-03-09T06:30:00Z"),
            next("30 2 * * *", "2026-03-08T05:00:00Z", TimeZone.of("America/New_York")),
        )
        assertEquals(Instant.parse("2028-02-29T00:00:00Z"), next("0 0 29 2 *", "2026-11-15T00:00:00Z"))
        assertEquals(Instant.parse("2104-02-29T00:00:00Z"), next("0 0 29 2 *", "2096-02-29T00:00:00Z"))
        assertFailsWith<IllegalArgumentException> { next("0 0 31 2 *", "2026-11-15T00:00:00Z") }
    }
}

private data class Overlap(val zone: String, val expr: String, val first: String, val second: String)
