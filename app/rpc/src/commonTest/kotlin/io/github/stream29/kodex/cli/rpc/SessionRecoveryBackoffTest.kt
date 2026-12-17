package io.github.stream29.kodex.cli.rpc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

class SessionRecoveryBackoffTest {
    @Test fun jitterPersistsAfterCeilingAndResetStartsFromBase() {
        var jitter = 0.8
        val backoff = SessionRecoveryBackoff { jitter }
        assertEquals(400.milliseconds, backoff.next())
        repeat(16) { backoff.next() }
        assertEquals(10_000.milliseconds, backoff.next())
        jitter = 1.19
        assertEquals(14_875.milliseconds, backoff.next())
        backoff.reset()
        assertEquals(595.milliseconds, backoff.next())
    }
}
