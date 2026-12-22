package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.IncompleteDetails
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiDiagnosticText
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.ktor.client.plugins.sse.SSEClientException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.io.IOException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val openAiRemoteCompactionV2Test by testSuite {
    test("remote compaction v2 requires one output before completed") {
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")

        val response = flowOf(
            ResponsesStreamEvent.OutputItemDone(outputIndex = 0, item = compaction),
            ResponsesStreamEvent.Completed(Response(id = "response")),
        ).collectRemoteCompactionV2Response()

        assertEquals(compaction, response.compactionOutput)
        assertEquals("response", response.completedResponse?.id)
    }

    test("remote compaction v2 stops collecting after completed") {
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")
        val response = flow {
            emit(ResponsesStreamEvent.OutputItemDone(outputIndex = 0, item = compaction))
            emit(ResponsesStreamEvent.Completed(Response(id = "response")))
            error("The stream was read after response.completed.")
        }.collectRemoteCompactionV2Response()

        assertEquals(compaction, response.compactionOutput)
    }

    test("remote compaction v2 retries when the stream ends before completed") {
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")
        var attempts = 0

        val response = retryOpenAiStreamingTransport(
            OpenAiClientRetryConfig(
                maxRetries = 1,
                baseDelayMillis = 1,
                maxDelayMillis = 1,
                randomizationMillis = 0,
            ),
        ) {
            attempts += 1
            if (attempts == 1) {
                flowOf<ResponsesStreamEvent>().collectRemoteCompactionV2Response()
            } else {
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(outputIndex = 0, item = compaction),
                    ResponsesStreamEvent.Completed(Response(id = "response")),
                ).collectRemoteCompactionV2Response()
            }
        }

        assertEquals(2, attempts)
        assertEquals(compaction, response.compactionOutput)
    }

    test("EOF after compaction output without completed is incomplete") {
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")

        assertFailsWith<OpenAiRemoteCompactionV2StreamIncompleteException> {
            flowOf(ResponsesStreamEvent.OutputItemDone(outputIndex = 0, item = compaction))
                .collectRemoteCompactionV2Response()
        }
    }

    test("multiple compaction outputs before completed are a protocol error") {
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")

        assertFailsWith<OpenAiRemoteCompactionV2ProtocolException> {
            flowOf(
                ResponsesStreamEvent.OutputItemDone(outputIndex = 0, item = compaction),
                ResponsesStreamEvent.OutputItemDone(outputIndex = 1, item = compaction),
                ResponsesStreamEvent.Completed(Response(id = "response")),
            ).collectRemoteCompactionV2Response()
        }
    }

    test("completed without a compaction output is a protocol error") {
        assertFailsWith<OpenAiRemoteCompactionV2ProtocolException> {
            flowOf(ResponsesStreamEvent.Completed(Response(id = "response"))).collectRemoteCompactionV2Response()
        }
    }

    test("failed and incomplete response events are retryable") {
        assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
            flowOf(
                ResponsesStreamEvent.Failed(
                    response = io.github.stream29.kodex.openai.FailedResponse(),
                ),
            ).collectRemoteCompactionV2Response()
        }
        assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
            flowOf(
                ResponsesStreamEvent.Incomplete(
                    response = io.github.stream29.kodex.openai.IncompleteResponse(),
                ),
            ).collectRemoteCompactionV2Response()
        }
    }

    test("failure takes precedence over compaction count and only explicit transient completed errors consume retries") {
        val retry = OpenAiClientRetryConfig(maxRetries = 2, baseDelayMillis = 1, maxDelayMillis = 1, randomizationMillis = 0)
        val text = OpenAiDiagnosticText("synthetic-token")
        val failed = Response("r", status = "failed")
        val incomplete = Response("r", status = "incomplete", incompleteDetails = IncompleteDetails("server_error"))
        fun errorEvent(code: String) = ResponsesStreamEvent.Completed(
            failed.copy(error = ResponseError(code = code, message = "detail synthetic-token")),
        )
        for (count in 0..1) {
            fun stream(terminal: ResponsesStreamEvent) = flow<ResponsesStreamEvent> {
                if (count == 1) emit(ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Compaction(encryptedContent = "item")))
                emit(terminal)
                error("Read past first terminal")
            }

            val blocked = assertFailsWith<OpenAiModerationBlockedException> {
                retryOpenAiStreamingTransport(retry) {
                    stream(errorEvent("content_policy_violation")).collectRemoteCompactionV2Response(text)
                }
            }
            assertEquals(0, blocked.retries)
            assertEquals(OpenAiFailureReason.ContentPolicyViolation, blocked.failureDiagnostic?.reason)
            assertEquals("detail [redacted]", blocked.failureDiagnostic?.errorMessage)

            for ((event, retries, reason) in listOf(
                Triple(ResponsesStreamEvent.Failed(FailedResponse(id = "r")), 2, null),
                Triple(ResponsesStreamEvent.Completed(failed), 0, null),
                Triple(ResponsesStreamEvent.Completed(incomplete), 0, null),
                Triple(ResponsesStreamEvent.Completed(Response("r", status = "cancelled")), 0, null),
                Triple(errorEvent("server_error"), 2, OpenAiFailureReason.ServerError),
                Triple(errorEvent("invalid_encrypted_content"), 0, OpenAiFailureReason.InvalidEncryptedContent),
            )) {
                var attempts = 0
                val failure = assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
                    retryOpenAiStreamingTransport(retry) {
                        attempts++
                        stream(event).collectRemoteCompactionV2Response(text)
                    }
                }
                assertEquals(1 + retries, attempts)
                assertEquals(retries, failure.retries)
                val diagnostic = assertNotNull(failure.failureDiagnostic)
                assertEquals("r", diagnostic.responseId)
                assertEquals(reason, diagnostic.reason)
                if (reason != null) assertEquals("detail [redacted]", diagnostic.errorMessage)
            }
        }
    }

    test("cancellation is not retried") {
        var attempts = 0

        assertFailsWith<CancellationException> {
            retryOpenAiStreamingTransport(
                OpenAiClientRetryConfig(
                    maxRetries = 4,
                    baseDelayMillis = 1,
                    maxDelayMillis = 1,
                    randomizationMillis = 0,
                ),
            ) {
                attempts += 1
                throw CancellationException("cancelled")
            }
        }

        assertEquals(1, attempts)
    }

    test("SSE transport failures wrapped by Ktor remain retryable") {
        val failure = SSEClientException(cause = IOException("socket closed"))

        assertTrue(failure.isRetryableOpenAiTransportException(noRetryConfig().copy(retryTransport = true)))
    }

    test("wrapped SSE cancellation remains cancellation and is not retried") {
        var attempts = 0
        assertFailsWith<CancellationException> {
            retryOpenAiStreamingTransport(noRetryConfig().copy(maxRetries = 2)) {
                attempts++
                throw SSEClientException(cause = CancellationException("cancelled"))
            }
        }
        assertEquals(1, attempts)
    }

    test("compaction retry budget allows two retries") {
        var attempts = 0

        assertFailsWith<OpenAiRemoteCompactionV2StreamIncompleteException> {
            retryOpenAiStreamingTransportWithBudget(
                retry = noRetryConfig().copy(maxRetries = 2),
            ) {
                attempts += 1
                throw OpenAiRemoteCompactionV2StreamIncompleteException()
            }
        }

        assertEquals(3, attempts)
    }

    test("reserveRetry returns actual exponential delay once per retry and stops at maxRetries") {
        val retry = OpenAiClientRetryConfig(
            maxRetries = 3,
            baseDelayMillis = 200,
            maxDelayMillis = 500,
            randomizationMillis = 0,
        )
        val budget = RemoteCompactionRetryBudget(retry)
        assertEquals(200L, budget.reserveRetry("transport_error"))
        assertEquals(1, budget.retries)
        assertEquals(400L, budget.reserveRetry("http_status", httpStatus = 503))
        assertEquals(2, budget.retries)
        assertEquals(500L, budget.reserveRetry("stream_incomplete"))
        assertEquals(3, budget.retries)
        assertNull(budget.reserveRetry("transport_error"))
        assertEquals(3, budget.retries)
    }

    test("remote compaction v2 stops on stream Error 400/403 and exact quota message, and preserves Error Retry-After") {
        val retry = OpenAiClientRetryConfig(maxRetries = 2, baseDelayMillis = 1, maxDelayMillis = 10, randomizationMillis = 0)
        for (status in listOf(400, 403)) {
            var attempts = 0
            val failure = assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
                retryOpenAiStreamingTransportWithBudget(retry) {
                    attempts++
                    flowOf(
                        ResponsesStreamEvent.Error(
                            error = ResponseError(message = "bad request"),
                            status = status,
                            headers = buildJsonObject { put("Retry-After", "4") },
                        ),
                    ).collectRemoteCompactionV2Response()
                }
            }
            assertEquals(1, attempts, "HTTP $status")
            assertEquals(0, failure.retries, "HTTP $status")
            assertEquals(status, failure.failureDiagnostic?.httpStatus)
            assertEquals(OpenAiRetryAfter.Delay(4.seconds), failure.retryAfter)
        }

        var quotaAttempts = 0
        val quotaFailure = assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
            retryOpenAiStreamingTransportWithBudget(retry) {
                quotaAttempts++
                flowOf(
                    ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(message = "usage_limit_reached"))),
                ).collectRemoteCompactionV2Response()
            }
        }
        assertEquals(1, quotaAttempts)
        assertEquals(OpenAiFailureReason.InsufficientQuota, quotaFailure.failureDiagnostic?.reason)
        assertNull(quotaFailure.retryAfter)
    }

    test("reserveRetry obeys R2 Retry-After floor, dynamic Until recomputation, and maxDelayMillis cap") {
        var now = Instant.parse("2030-01-01T00:00:00Z")
        val fakeClock = object : Clock {
            override fun now(): Instant = now
        }
        val retry = OpenAiClientRetryConfig(
            maxRetries = 10,
            baseDelayMillis = 200,
            maxDelayMillis = 10_000,
            randomizationMillis = 0,
        )
        val budget = RemoteCompactionRetryBudget(retry, wallClock = fakeClock)
        // Delay(0), negative Delay, and past Until never shorten local exponential backoff.
        assertEquals(200L, budget.reserveRetry("http_status", 429, OpenAiRetryAfter.Delay(0.seconds)))
        assertEquals(400L, budget.reserveRetry("http_status", 429, OpenAiRetryAfter.Delay((-5).seconds)))
        assertEquals(800L, budget.reserveRetry("http_status", 429, OpenAiRetryAfter.Until(now - 5.seconds)))
        // Valid Delay and Until raise delay up to retry.maxDelayMillis.
        assertEquals(3_000L, budget.reserveRetry("http_status", 429, OpenAiRetryAfter.Delay(3.seconds)))
        val untilFuture = now + 4.seconds
        assertEquals(4_000L, budget.reserveRetry("http_status", 429, OpenAiRetryAfter.Until(untilFuture)))
        now += 2.seconds
        assertEquals(6_400L, budget.reserveRetry("http_status", 429, OpenAiRetryAfter.Until(untilFuture)))
        assertEquals(10_000L, budget.reserveRetry("http_status", 429, OpenAiRetryAfter.Delay(60.seconds)))
        assertEquals(10_000L, budget.reserveRetry("http_status", 429, OpenAiRetryAfter.Until(now + 60.seconds)))
    }

    test("SSE idle timeout is classified as retryable transport failure bounded by single budget while cancellation is not retried") {
        val idleTimeout = OpenAiSseIdleTimeoutException(DefaultSseIdleTimeoutMillis)
        assertTrue(idleTimeout.isRetryableOpenAiException(noRetryConfig().copy(retryTransport = true)))
        assertFalse(idleTimeout.isRetryableOpenAiException(noRetryConfig().copy(retryTransport = false)))

        var attempts = 0
        val exhausted = assertFailsWith<OpenAiRetryableStreamException> {
            retryOpenAiStreamingTransportWithBudget(
                retry = OpenAiClientRetryConfig(
                    maxRetries = 2,
                    baseDelayMillis = 1,
                    maxDelayMillis = 1,
                    randomizationMillis = 0,
                ),
            ) {
                attempts += 1
                throw OpenAiSseIdleTimeoutException(DefaultSseIdleTimeoutMillis)
            }
        }
        assertEquals(3, attempts)
        assertEquals(2, exhausted.retries)
        assertNotNull(exhausted.operationId)

        var cancelAttempts = 0
        assertFailsWith<CancellationException> {
            retryOpenAiStreamingTransportWithBudget(
                retry = OpenAiClientRetryConfig(
                    maxRetries = 3,
                    baseDelayMillis = 1,
                    maxDelayMillis = 1,
                    randomizationMillis = 0,
                ),
            ) {
                cancelAttempts += 1
                if (cancelAttempts == 1) throw OpenAiSseIdleTimeoutException(DefaultSseIdleTimeoutMillis)
                throw CancellationException("external cancel")
            }
        }
        assertEquals(2, cancelAttempts)
    }
}

private fun noRetryConfig(): OpenAiClientRetryConfig = OpenAiClientRetryConfig(
    maxRetries = 0,
)
