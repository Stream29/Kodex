package io.github.stream29.kodex.provider.llm.responses

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.provider.llm.OracleClock
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

val responsesRetryDelayTest by testSuite {
    test("retry jitter follows exponential backoff and caps Retry-After") {
        val random = Random(12)
        assertTrue(responsesRetryDelayMillis(1, null, OracleClock, random) in 900L..1100L)
        assertTrue(responsesRetryDelayMillis(4, null, OracleClock, random) in 7200L..8800L)
        assertEquals(30_000L, responsesRetryDelayMillis(6, OpenAiRetryAfter.Delay(45.seconds), OracleClock, random))
    }
}
