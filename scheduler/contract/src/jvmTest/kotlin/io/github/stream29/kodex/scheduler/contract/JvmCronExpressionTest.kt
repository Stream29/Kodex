package io.github.stream29.kodex.scheduler.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toJavaLocalDateTime
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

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

    test("cronTimeRules tightens fixed-offset bounds and preserves +/-18h envelope for variable-offset zones") {
        val sampleWalls = listOf(
            LocalDateTime(2026, 3, 8, 2, 30),
            LocalDateTime(2026, 6, 15, 12, 30),
            LocalDateTime(2026, 11, 1, 1, 30),
            LocalDateTime(2026, 12, 21, 0, 0),
        )
        for (zone in listOf(
            TimeZone.UTC,
            TimeZone.of("UTC"),
            TimeZone.of("Etc/UTC"),
            TimeZone.of("UTC+08:00"),
            TimeZone.of("Etc/GMT+5"),
            TimeZone.of("UTC+18:00"),
            TimeZone.of("UTC-18:00"),
        )) {
            val rules = cronTimeRules(zone)
            for (wall in sampleWalls) {
                val instants = rules.instants(wall)
                assertEquals(1, instants.size, "$zone $wall")
                assertEquals(instants.single(), rules.earliest(wall), "$zone $wall earliest")
                assertEquals(instants.single(), rules.latest(wall), "$zone $wall latest")
                assertEquals(rules.earliest(wall), rules.latest(wall), "$zone $wall tight")
            }
        }

        val utcRules = cronTimeRules(TimeZone.UTC)
        val after = Instant.parse("2026-12-21T00:00:01Z")
        val best = Instant.parse("2026-12-21T00:01:00Z")
        val dayBoundary = LocalDateTime(2026, 12, 21, 0, 0)
        assertTrue(utcRules.latest(dayBoundary) <= after)
        val minute01 = LocalDateTime(2026, 12, 21, 0, 1)
        assertTrue(utcRules.latest(minute01) > after)
        assertEquals(listOf(best), utcRules.instants(minute01))
        assertTrue(best > after)
        assertTrue(utcRules.earliest(LocalDateTime(2026, 12, 21, 0, 2)) >= best)
        assertTrue(utcRules.earliest(LocalDateTime(2026, 12, 22, 0, 0)) >= best)

        val variableChecks = listOf(
            "America/New_York" to listOf(
                LocalDateTime(2026, 3, 8, 2, 30),
                LocalDateTime(2026, 11, 1, 1, 30),
                LocalDateTime(2026, 12, 21, 0, 0),
            ),
            "Asia/Shanghai" to listOf(LocalDateTime(2026, 12, 21, 0, 0)),
            "Pacific/Kwajalein" to listOf(
                LocalDateTime(1969, 9, 30, 12, 0),
                LocalDateTime(2026, 12, 21, 0, 0),
            ),
            "Australia/Lord_Howe" to listOf(
                LocalDateTime(2026, 4, 5, 1, 45),
                LocalDateTime(2026, 12, 21, 0, 0),
            ),
        )
        for ((zoneId, walls) in variableChecks) {
            val rules = cronTimeRules(TimeZone.of(zoneId))
            for (wall in walls) {
                val expectedEarliest = wall.toJavaLocalDateTime().toInstant(ZoneOffset.MAX).toKotlinInstant()
                val expectedLatest = wall.toJavaLocalDateTime().toInstant(ZoneOffset.MIN).toKotlinInstant()
                assertEquals(expectedEarliest, rules.earliest(wall), "$zoneId $wall earliest")
                assertEquals(expectedLatest, rules.latest(wall), "$zoneId $wall latest")
                for (instant in rules.instants(wall)) {
                    assertTrue(instant in expectedEarliest..expectedLatest, "$zoneId $wall $instant")
                }
            }
        }
    }

    test("fixed-offset nextCronTriggerAt preserves exact/sub-second bounds, extreme offsets, year boundaries and errors") {
        for ((expr, after, zone, expected) in listOf(
            FixedOffsetCase("* * * * *", "2026-12-21T00:00:01Z", TimeZone.UTC, "2026-12-21T00:01:00Z"),
            FixedOffsetCase("* * * * *", "2026-12-21T00:00:00Z", TimeZone.UTC, "2026-12-21T00:01:00Z"),
            FixedOffsetCase("* * * * *", "2026-12-20T23:59:59.999999999Z", TimeZone.UTC, "2026-12-21T00:00:00Z"),
            FixedOffsetCase("* * * * *", "2026-12-21T00:00:00.000000001Z", TimeZone.UTC, "2026-12-21T00:01:00Z"),
            FixedOffsetCase("* * * * *", "2026-12-21T00:00:01Z", TimeZone.of("Etc/UTC"), "2026-12-21T00:01:00Z"),
            FixedOffsetCase("0 0 1 1 *", "2026-12-31T23:59:59Z", TimeZone.of("Etc/UTC"), "2027-01-01T00:00:00Z"),
            FixedOffsetCase("0 0 * * *", "2026-12-21T15:59:59Z", TimeZone.of("UTC+08:00"), "2026-12-21T16:00:00Z"),
            FixedOffsetCase("0 0 1 1 *", "2026-12-31T15:59:59Z", TimeZone.of("UTC+08:00"), "2026-12-31T16:00:00Z"),
            FixedOffsetCase("0 0 * * *", "2026-12-21T04:59:59Z", TimeZone.of("Etc/GMT+5"), "2026-12-21T05:00:00Z"),
            FixedOffsetCase("0 0 * * *", "2026-12-21T05:59:59.999999999Z", TimeZone.of("UTC+18:00"), "2026-12-21T06:00:00Z"),
            FixedOffsetCase("0 0 * * *", "2026-12-21T06:00:00Z", TimeZone.of("UTC+18:00"), "2026-12-22T06:00:00Z"),
            FixedOffsetCase("0 0 1 1 *", "2026-12-31T05:59:59Z", TimeZone.of("UTC+18:00"), "2026-12-31T06:00:00Z"),
            FixedOffsetCase("0 9 * * *", "2026-12-21T02:00:00Z", TimeZone.of("UTC-18:00"), "2026-12-21T03:00:00Z"),
            FixedOffsetCase("0 7 31 12 *", "2027-01-01T00:30:00Z", TimeZone.of("UTC-18:00"), "2027-01-01T01:00:00Z"),
            FixedOffsetCase("0 0 1 1 *", "2027-01-01T17:59:59Z", TimeZone.of("UTC-18:00"), "2027-01-01T18:00:00Z"),
        )) {
            assertEquals(Instant.parse(expected), next(expr, after, zone), "$expr@$zone after $after")
        }

        assertFailsWith<IllegalArgumentException> { next("0 0 31 2 *", "2026-12-21T00:00:00Z", TimeZone.of("UTC+08:00")) }
        val pgEnd = 9_224_318_016_000L
        val pgMin = -210_866_803_200L
        assertFailsWith<IllegalArgumentException> {
            nextCronTriggerAt(CronExpression("* * * * *"), Instant.fromEpochSeconds(pgEnd - 1, 999_999_000), TimeZone.UTC)
        }
        assertFailsWith<IllegalArgumentException> {
            nextCronTriggerAt(CronExpression("* * * * *"), Instant.fromEpochSeconds(pgEnd), TimeZone.UTC)
        }
        assertFailsWith<IllegalArgumentException> {
            nextCronTriggerAt(CronExpression("* * * * *"), Instant.fromEpochSeconds(pgMin - 1), TimeZone.UTC)
        }
    }

    test("variable-offset DST fallback selects chronological earliest instant across overlapped minutes") {
        val ny = TimeZone.of("America/New_York")
        assertEquals(Instant.parse("2026-11-01T05:30:00Z"), next("0,30 1 * * *", "2026-11-01T05:15:00Z", ny))
        assertEquals(Instant.parse("2026-11-01T06:00:00Z"), next("0,30 1 * * *", "2026-11-01T05:30:00Z", ny))
        assertEquals(Instant.parse("2026-11-01T06:30:00Z"), next("30 1 * * *", "2026-11-01T05:30:00Z", ny))
    }

    test("nextCronAfter matches ScheduleSpec.Cron.nextAfter for named zones, DST overlaps and spring gaps") {
        val ny = TimeZone.of("America/New_York")
        val shanghai = TimeZone.of("Asia/Shanghai")
        val lordHowe = TimeZone.of("Australia/Lord_Howe")
        for ((raw, zone, due, now, expected) in listOf(
            NamedAdvanceCase("30 9 * * *", shanghai, "2026-11-15T01:30:00Z", "2026-11-15T02:00:00Z", "2026-11-16T01:30:00Z"),
            NamedAdvanceCase("30 9 * * *", shanghai, "2026-11-16T01:30:00Z", "2026-11-15T02:00:00Z", "2026-11-17T01:30:00Z"),
            NamedAdvanceCase("0,30 1 * * *", ny, "2026-11-01T05:00:00Z", "2026-11-01T05:15:00Z", "2026-11-01T05:30:00Z"),
            NamedAdvanceCase("0,30 1 * * *", ny, "2026-11-01T05:30:00Z", "2026-11-01T05:30:00Z", "2026-11-01T06:00:00Z"),
            NamedAdvanceCase("30 1 * * *", ny, "2026-11-01T05:30:00Z", "2026-11-01T05:00:00Z", "2026-11-01T06:30:00Z"),
            NamedAdvanceCase("45 1 * * *", lordHowe, "2026-04-04T14:45:00Z", "2026-04-04T14:45:00Z", "2026-04-04T15:15:00Z"),
            NamedAdvanceCase("30 2 * * *", ny, "2026-03-08T05:00:00Z", "2026-03-08T05:00:00Z", "2026-03-09T06:30:00Z"),
            NamedAdvanceCase("30 2 * * *", ny, "2026-03-08T05:00:00Z", "2026-03-08T06:59:59Z", "2026-03-09T06:30:00Z"),
        )) {
            val dueInstant = Instant.parse(due)
            val nowInstant = Instant.parse(now)
            val expectedInstant = Instant.parse(expected)
            val fromRaw = nextCronAfter(raw, zone, dueInstant, nowInstant)
            val fromSpec = ScheduleSpec.Cron(CronExpression(raw), zone, dueInstant).nextAfter(dueInstant, nowInstant)
            assertEquals(expectedInstant, fromRaw, "$raw@$zone due=$due now=$now")
            assertEquals(expectedInstant, fromSpec, "$raw@$zone due=$due now=$now")
        }
    }
}

private data class Overlap(val zone: String, val expr: String, val first: String, val second: String)
private data class FixedOffsetCase(val expr: String, val after: String, val zone: TimeZone, val expected: String)
private data class NamedAdvanceCase(
    val raw: String,
    val zone: TimeZone,
    val due: String,
    val now: String,
    val expected: String,
)
