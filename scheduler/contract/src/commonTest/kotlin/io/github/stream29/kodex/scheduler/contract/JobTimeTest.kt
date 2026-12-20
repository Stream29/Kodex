package io.github.stream29.kodex.scheduler.contract

import de.infix.testBalloon.framework.core.testSuite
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
}
