package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val retry = OpenAiClientRetryConfig(
    maxRetries = 2, baseDelayMillis = 1, maxDelayMillis = 1, randomizationMillis = 0,
)
private val sseHeaders = headersOf(
    HttpHeaders.ContentType to listOf("text/event-stream"),
    "x-request-id" to listOf("req_stream"),
)

val openAiSseIdleAndRetryTest by testSuite {
    test("an idle partial stream is surfaced once; a new collection can succeed") {
        val stalled = ByteChannel(autoFlush = true)
        var sends = 0
        HttpClient(SseMockEngine {
            when (++sends) {
                1 -> {
                    stalled.writeStringUtf8(responseTimingFrame("created", "resp_stalled"))
                    respond(stalled, headers = sseHeaders)
                }
                2 -> respond(responseTimingFrame("completed", "resp_success"), headers = sseHeaders)
                else -> error("Unexpected replay")
            }
        }) { configureOpenAiClient(OpenAiClientConfig(retry = retry)) }.use { client ->
            try {
                val stream = client.streamResponseEvents(600_000, retry, idleTimeoutMillis = 75) {
                    url("https://example.test/responses")
                }
                val delivered = mutableListOf<ResponsesStreamEvent>()
                val failure = assertFailsWith<OpenAiRetryableStreamException> {
                    stream.onEach { delivered += it }.toList()
                }
                assertEquals("resp_stalled", assertIs<ResponsesStreamEvent.Created>(delivered.single()).response.id)
                assertEquals(OpenAiFailureTermination.TransportError, failure.diagnostic.termination)
                assertEquals("req_stream", failure.diagnostic.requestId)
                assertEquals("resp_stalled", failure.diagnostic.responseId)
                assertTrue(requireNotNull(failure.diagnostic.errorMessage).contains("75 ms"))
                assertEquals(1, sends)
                assertEquals("resp_success", assertIs<ResponsesStreamEvent.Completed>(stream.toList().single()).response.id)
                assertEquals(2, sends)
            } finally {
                stalled.cancel()
            }
        }
    }

    test("progress extends the deadline and a stalled tail after completion is not retried") {
        coroutineScope {
            val body = ByteChannel(autoFlush = true)
            val producer = launch {
                body.writeStringUtf8(responseTimingFrame("created"))
                repeat(3) {
                    delay(40)
                    body.writeStringUtf8(
                        """data: {"type":"response.output_text.delta","item_id":"msg","output_index":0,"content_index":0,"delta":"a"}""" +
                            "\n\n",
                    )
                }
                delay(40)
                body.writeStringUtf8(responseTimingFrame("completed"))
                // Do not close the response body; completion must survive a silent tail.
            }
            try {
                HttpClient(SseMockEngine { respond(body, headers = sseHeaders) }) {
                    configureOpenAiClient(OpenAiClientConfig(retry = retry))
                }.use { client ->
                    val events = client.streamResponseEvents(600_000, retry, idleTimeoutMillis = 75) {
                        url("https://example.test/responses")
                    }.toList()
                    assertEquals(3, events.filterIsInstance<ResponsesStreamEvent.OutputTextDelta>().size)
                    assertIs<ResponsesStreamEvent.Completed>(events.last())
                }
            } finally {
                producer.cancel()
                body.cancel()
            }
        }
    }

    test("the TTFT clock starts at the successful send, not the earlier transient 429") {
        coroutineScope {
            val scheduler = checkNotNull(currentCoroutineContext()[TestCoroutineScheduler])
            val body = ByteChannel(autoFlush = true)
            var sends = 0
            HttpClient(SseMockEngine {
                if (++sends == 1) {
                    delay(100)
                    respond(
                        """{"error":{"code":"rate_limit_exceeded","message":"Retry later"}}""",
                        HttpStatusCode.TooManyRequests,
                    )
                } else {
                    this@coroutineScope.launch {
                        delay(20)
                        body.writeStringUtf8("data: {\"type\":\"unknown.progress\"}\n\n")
                        delay(30)
                        body.writeStringUtf8(responseTimingFrame("created"))
                        delay(20)
                        body.writeStringUtf8(responseTimingFrame("completed"))
                        body.flushAndClose()
                    }
                    respond(body, headers = sseHeaders)
                }
            }) { configureOpenAiClient(OpenAiClientConfig(retry = retry)) }.use { client ->
                try {
                    val events = client.streamObservedResponseEvents(
                        600_000, retry, clock = scheduler.timeSource, idleTimeoutMillis = 1_000,
                    ) { url("https://example.test/responses") }.toList()
                    val completion = assertNotNull(events.last().completion)
                    assertEquals(2, sends)
                    assertEquals(50_000_000L, completion.ttftNanoseconds)
                    assertEquals(20_000_000L, completion.elapsed?.inWholeNanoseconds)
                } finally {
                    body.cancel()
                }
            }
        }
    }

    test("an explicit quota marker takes precedence over transient 429 fields without retrying") {
        val cases = listOf(
            """{"detail":{"code":"rate_limit_exceeded","type":"usage_limit_reached","message":"Usage resets tomorrow"}}""",
            """{"error":{"code":"insufficient_quota","type":"rate_limit_exceeded","message":"Usage resets tomorrow"}}""",
            "usage_limit_reached",
        )
        for (body in cases) {
            var sends = 0
            HttpClient(SseMockEngine {
                sends++
                respond(body, HttpStatusCode.TooManyRequests)
            }) { configureOpenAiClient(OpenAiClientConfig(retry = retry)) }.use { client ->
                val failure = assertFailsWith<OpenAiHttpStreamException> {
                    client.streamResponseEvents(600_000, retry) { url("https://example.test/responses") }.toList()
                }
                val diagnostic = assertNotNull(failure.failureDiagnostic)
                assertEquals(429, diagnostic.httpStatus)
                assertEquals(OpenAiFailureReason.InsufficientQuota, diagnostic.reason)
                assertEquals(if (body.startsWith('{')) "Usage resets tomorrow" else body, diagnostic.errorMessage)
                assertEquals(1, sends)
            }
        }
    }

    test("spend limit, credit exhaustion, usage_not_included, and flex_unavailable 429 responses never retry") {
        val cases = listOf(
            """{"error":{"type":"insufficient_quota","code":"api_key_spend_limit_exceeded","message":"API key spend limit reached"}}""" to OpenAiFailureReason.SpendLimitExceeded,
            """{"error":{"type":"insufficient_quota","code":"project_spend_limit_exceeded","message":"Project spend limit reached"}}""" to OpenAiFailureReason.SpendLimitExceeded,
            """{"error":{"type":"insufficient_quota","code":"organization_spend_limit_exceeded","message":"Org spend limit reached"}}""" to OpenAiFailureReason.SpendLimitExceeded,
            """{"error":{"type":"usage_limit_reached","code":"spend_limit_reached","message":"Spend limit reached"}}""" to OpenAiFailureReason.SpendLimitExceeded,
            """{"error":{"code":"credit_balance_exhausted","message":"No credits left"}}""" to OpenAiFailureReason.InsufficientQuota,
            """{"error":{"code":"usage_not_included","message":"Not included in plan"}}""" to OpenAiFailureReason.InsufficientQuota,
            """{"error":{"code":"flex_unavailable","message":"Flex capacity unavailable"}}""" to OpenAiFailureReason.FlexUnavailable,
        )
        for ((body, expectedReason) in cases) {
            var sends = 0
            HttpClient(SseMockEngine {
                sends++
                respond(body, HttpStatusCode.TooManyRequests)
            }) { configureOpenAiClient(OpenAiClientConfig(retry = retry)) }.use { client ->
                val failure = assertFailsWith<OpenAiHttpStreamException> {
                    client.streamResponseEvents(600_000, retry) { url("https://example.test/responses") }.toList()
                }
                assertEquals(expectedReason, assertNotNull(failure.failureDiagnostic).reason)
                assertEquals(1, sends, "Expected 1 send for $body")
            }
        }
    }

    test("HTTP 400 and 403 misalignment_policy_violation immediately throw OpenAiModerationBlockedException") {
        for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.Forbidden)) {
            var sends = 0
            HttpClient(SseMockEngine {
                sends++
                respond(
                    """{"error":{"type":"invalid_request_error","code":"misalignment_policy_violation","message":"Blocked"}}""",
                    status,
                )
            }) { configureOpenAiClient(OpenAiClientConfig(retry = retry)) }.use { client ->
                val failure = assertFailsWith<OpenAiModerationBlockedException> {
                    client.streamResponseEvents(600_000, retry) { url("https://example.test/responses") }.toList()
                }
                assertEquals(OpenAiFailureReason.MisalignmentPolicyViolation, failure.failureDiagnostic?.reason)
                assertEquals(status.value, failure.failureDiagnostic?.httpStatus)
                assertEquals(1, sends)
            }
        }
    }
}
