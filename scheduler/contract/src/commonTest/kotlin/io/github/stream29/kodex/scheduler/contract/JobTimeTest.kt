package io.github.stream29.kodex.scheduler.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.datetime.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val jobTimeTest by testSuite {
    test("v18 job keys match scheduler registrations") {
        assertEquals(listOf("await.timeout", "events.gc", "schedule.fire"),
            listOf(JobKind.AwaitTimeout, JobKind.EventsGc, JobKind.ScheduleFire).map { it.value })
    }

    test("rounds positive intervals and signed UTC instants upward without losing precision") {
        val zero = Instant.fromEpochSeconds(0)
        assertEquals(1L, positiveJobMicros(1.nanoseconds))
        assertEquals(2L, positiveJobMicros(1_001.nanoseconds))
        assertEquals(1L, positiveJobMicros(1.microseconds))
        assertEquals(zero, normalizeJobInstant(Instant.fromEpochSeconds(-1, 999_999_001)))
        assertEquals(Instant.fromEpochSeconds(0, 1_000), checkedAdd(zero, 1.nanoseconds))
        assertEquals(Instant.fromEpochSeconds(0, 2_000), checkedAdd(Instant.fromEpochSeconds(0, 1), 1.nanoseconds))
    }

    test("rejects non-finite, overflowing or non-positive values rather than saturating") {
        val end = 9_224_318_016_000L
        val last = Instant.fromEpochSeconds(end - 1, 999_999_000)
        assertEquals(last, normalizeJobInstant(last))
        assertFailsWith<IllegalArgumentException> { normalizeJobInstant(Instant.fromEpochSeconds(end - 1, 999_999_001)) }
        assertFailsWith<IllegalArgumentException> { checkedAdd(last, 1.nanoseconds) }
        assertFailsWith<IllegalArgumentException> { normalizeJobInstant(Instant.fromEpochSeconds(Long.MAX_VALUE)) }
        assertFailsWith<IllegalArgumentException> { normalizeJobInstant(Instant.fromEpochSeconds(Long.MIN_VALUE)) }
        assertFailsWith<IllegalArgumentException> { positiveJobMicros(200_000_000.days) }
        assertFailsWith<IllegalArgumentException> { positiveJobMicros(Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { positiveJobMicros(Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { positiveJobMicros((-1).nanoseconds) }
    }

    test("fixed delay and capped retry do not jump behind the logical due time after a clock rollback") {
        val now = Instant.fromEpochSeconds(0)
        val due = Instant.fromEpochSeconds(10)
        val retry = RetryPolicy(4, 1.seconds, 3.seconds)
        assertEquals(due, retry.retryAt(due, now, 1))
        assertEquals(Instant.fromEpochSeconds(11), retry.retryAt(due, due, 1))
        assertEquals(Instant.fromEpochSeconds(12), retry.retryAt(due, due, 2))
        assertEquals(Instant.fromEpochSeconds(13), retry.retryAt(due, due, Int.MAX_VALUE))
        assertEquals(Instant.fromEpochSeconds(11), ScheduleSpec.FixedDelay(1.seconds, due).nextAfter(due, now))
        assertEquals(Instant.fromEpochSeconds(11), ScheduleSpec.FixedDelay(1.seconds, now).nextAfter(now, due))
    }

    test("nextCronAfter matches ScheduleSpec.Cron.nextAfter across due/now ordering and sub-microsecond inputs") {
        for ((raw, zone, due, now, expected) in listOf(
            CronAdvanceCase(
                raw = "30 * * * *",
                zone = TimeZone.UTC,
                due = Instant.parse("2026-12-21T00:30:00Z"),
                now = Instant.parse("2026-12-21T01:30:00Z"),
                expected = Instant.parse("2026-12-21T02:30:00Z"),
            ),
            CronAdvanceCase(
                raw = "30 * * * *",
                zone = TimeZone.UTC,
                due = Instant.parse("2026-12-21T02:30:00Z"),
                now = Instant.parse("2026-12-21T01:00:00Z"),
                expected = Instant.parse("2026-12-21T03:30:00Z"),
            ),
            CronAdvanceCase(
                raw = "30 * * * *",
                zone = TimeZone.UTC,
                due = Instant.parse("2026-12-21T01:30:00Z"),
                now = Instant.parse("2026-12-21T01:30:00Z"),
                expected = Instant.parse("2026-12-21T02:30:00Z"),
            ),
            CronAdvanceCase(
                raw = "* * * * *",
                zone = TimeZone.UTC,
                due = Instant.parse("2026-12-20T23:59:59.999999001Z"),
                now = Instant.parse("2026-12-20T23:59:59.999999999Z"),
                expected = Instant.parse("2026-12-21T00:00:00Z"),
            ),
            CronAdvanceCase(
                raw = "* * * * *",
                zone = TimeZone.UTC,
                due = Instant.parse("2026-12-21T00:00:00.000000001Z"),
                now = Instant.parse("2026-12-21T00:00:00Z"),
                expected = Instant.parse("2026-12-21T00:01:00Z"),
            ),
            CronAdvanceCase(
                raw = "0 0 * * *",
                zone = TimeZone.of("UTC+08:00"),
                due = Instant.parse("2026-12-20T16:00:00Z"),
                now = Instant.parse("2026-12-21T15:59:59.999999999Z"),
                expected = Instant.parse("2026-12-21T16:00:00Z"),
            ),
        )) {
            val fromRaw = nextCronAfter(raw, zone, due, now)
            val fromSpec = ScheduleSpec.Cron(CronExpression(raw), zone, due).nextAfter(due, now)
            assertEquals(expected, fromRaw, "$raw@$zone due=$due now=$now")
            assertEquals(expected, fromSpec, "$raw@$zone due=$due now=$now")
        }
    }

    test("nextCronAfter rejects invalid syntax, unreachable calendars and out-of-range instants") {
        val base = Instant.parse("2026-12-21T00:00:00Z")
        for (invalid in listOf("60 * * * *", "", "* * * *")) {
            assertFailsWith<IllegalArgumentException>(invalid) {
                nextCronAfter(invalid, TimeZone.UTC, base, base)
            }
        }

        assertEquals("0 0 31 FEB *", CronExpression("0 0 31 FEB *").value)
        assertFailsWith<IllegalArgumentException> {
            nextCronAfter("0 0 31 FEB *", TimeZone.UTC, base, base)
        }

        val min = -210_866_803_200L
        val end = 9_224_318_016_000L
        val last = Instant.fromEpochSeconds(end - 1, 999_999_000)
        assertFailsWith<IllegalArgumentException> { nextCronAfter("* * * * *", TimeZone.UTC, last, last) }
        assertFailsWith<IllegalArgumentException> { nextCronAfter("* * * * *", TimeZone.UTC, Instant.fromEpochSeconds(end), base) }
        assertFailsWith<IllegalArgumentException> { nextCronAfter("* * * * *", TimeZone.UTC, base, Instant.fromEpochSeconds(end)) }
        assertFailsWith<IllegalArgumentException> {
            nextCronAfter("* * * * *", TimeZone.UTC, Instant.fromEpochSeconds(min - 1), Instant.fromEpochSeconds(min - 1))
        }
    }
}

private data class CronAdvanceCase(
    val raw: String,
    val zone: TimeZone,
    val due: Instant,
    val now: Instant,
    val expected: Instant,
)
