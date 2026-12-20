package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val openAiClientRetryPolicyTest by testSuite {
    test("retryable statuses are transient only") {
        val retry = OpenAiClientRetryConfig()

        assertTrue(HttpStatusCode.RequestTimeout.isRetryableOpenAiStatus(retry))
        assertTrue(HttpStatusCode.TooManyRequests.isRetryableOpenAiStatus(retry))
        assertTrue(HttpStatusCode.InternalServerError.isRetryableOpenAiStatus(retry))
        assertTrue(HttpStatusCode.ServiceUnavailable.isRetryableOpenAiStatus(retry))

        assertFalse(HttpStatusCode.Forbidden.isRetryableOpenAiStatus(retry))
        assertFalse(HttpStatusCode.NotFound.isRetryableOpenAiStatus(retry))
        assertFalse(HttpStatusCode.BadRequest.isRetryableOpenAiStatus(retry))
    }

    test("retryable statuses respect category switches") {
        val retry = OpenAiClientRetryConfig(
            retryRateLimited = false,
            retryServerErrors = false,
            retryTransport = false,
        )

        assertFalse(HttpStatusCode.RequestTimeout.isRetryableOpenAiStatus(retry))
        assertFalse(HttpStatusCode.TooManyRequests.isRetryableOpenAiStatus(retry))
        assertFalse(HttpStatusCode.InternalServerError.isRetryableOpenAiStatus(retry))
    }

    test("retryable exceptions are transport only") {
        val retry = OpenAiClientRetryConfig()

        assertTrue(IOException("network").isRetryableOpenAiTransportException(retry))
        assertFalse(IllegalStateException("decode").isRetryableOpenAiTransportException(retry))
        assertFalse(CancellationException("cancelled").isRetryableOpenAiTransportException(retry))
        assertFalse(
            IOException("network").isRetryableOpenAiTransportException(
                retry.copy(retryTransport = false),
            ),
        )
    }

    test("HTTP 400 upstream_error is retryable only when retryServerErrors is enabled") {
        val retry = OpenAiClientRetryConfig(retryServerErrors = true)
        val noServerRetry = retry.copy(retryServerErrors = false)

        for (body in listOf(
            """{"error":{"code":"upstream_error","type":"upstream_error","message":"upstream_error"}}""",
            """{"error":{"code":"upstream_error","message":"gateway failed"}}""",
            """{"error":{"type":"upstream_error","message":"gateway failed"}}""",
        )) {
            assertTrue(httpStreamFailure(400, body).isRetryableOpenAiException(retry), body)
            assertFalse(httpStreamFailure(400, body).isRetryableOpenAiException(noServerRetry), body)
        }
    }

    test("ordinary HTTP 400 errors and body-limit failures remain non-retryable") {
        val retry = OpenAiClientRetryConfig(retryServerErrors = true)

        for (body in listOf(
            """{"error":{"code":"invalid_request_error","type":"invalid_request_error","message":"invalid param"}}""",
            """{"error":{"code":"invalid_request_error","type":"upstream_error","message":"invalid param"}}""",
            """{"error":{"code":"unknown_error","type":"unknown_error","message":"unknown"}}""",
            """{"error":{"code":"server_error","type":"server_error","message":"server error"}}""",
            "",
            """{"error":{"message":"upstream_error"}}""",
        )) {
            assertFalse(httpStreamFailure(400, body).isRetryableOpenAiException(retry), body)
        }

        val limited = httpStreamFailure(
            status = 400,
            body = """{"error":{"code":"upstream_error","type":"upstream_error","message":"upstream_error"}}""",
            bodyLimitExceeded = true,
        )
        assertFalse(limited.isRetryableOpenAiException(retry))

        val reasonOnlyServerError = OpenAiHttpStreamException(400).apply {
            failureDiagnostic = OpenAiFailureDiagnostic(
                termination = OpenAiFailureTermination.HttpError,
                httpStatus = 400,
                reason = OpenAiFailureReason.ServerError,
            )
        }
        assertFalse(reasonOnlyServerError.isRetryableOpenAiException(retry))

        for (status in listOf(403, 404)) {
            val non400 = httpStreamFailure(
                status = status,
                body = """{"error":{"code":"upstream_error","type":"upstream_error","message":"upstream_error"}}""",
            )
            assertFalse(non400.isRetryableOpenAiException(retry), "HTTP $status")
        }
    }
}

private fun httpStreamFailure(
    status: Int,
    body: String,
    bodyLimitExceeded: Boolean = false,
): OpenAiHttpStreamException {
    val diagnostic = body.httpFailureDiagnostic(status = status).copy(httpStatus = status)
    return OpenAiHttpStreamException(status).apply {
        this.bodyLimitExceeded = bodyLimitExceeded
        failureDiagnostic = diagnostic
    }
}
