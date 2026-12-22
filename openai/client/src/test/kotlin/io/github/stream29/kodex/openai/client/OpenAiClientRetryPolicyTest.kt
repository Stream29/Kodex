package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.ContentConvertException
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import javax.net.ssl.SSLException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException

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

    test("device code poll transient status classification covers 408, 429, and 5xx only") {
        for (status in listOf(408, 429, 500, 502, 503, 504, 599)) {
            assertTrue(HttpStatusCode.fromValue(status).isTransientDeviceCodePollStatus(), "HTTP $status")
        }
        for (status in listOf(200, 400, 401, 403, 404, 405, 410, 422)) {
            assertFalse(HttpStatusCode.fromValue(status).isTransientDeviceCodePollStatus(), "HTTP $status")
        }
    }

    test("device code poll transient transport classification excludes cancellation, decode, and contract errors") {
        for (transient in listOf<Throwable>(
            HttpRequestTimeoutException("https://auth.openai.com/api/accounts/deviceauth/token", 30_000L),
            IOException("reset"),
            UnknownHostException("dns"),
            ConnectException("refused"),
            SocketTimeoutException("read timed out"),
            EOFException("eof"),
            SSLException("tls"),
            UnresolvedAddressException(),
        )) {
            assertTrue(transient.isTransientDeviceCodePollTransportFailure(), transient::class.simpleName)
        }
        for (nonTransient in listOf<Throwable>(
            CancellationException("cancelled"),
            SerializationException("bad json"),
            ContentConvertException("bad content"),
            UnsupportedOperationException("no transformation"),
            IllegalArgumentException("blank"),
            IllegalStateException("illegal"),
        )) {
            assertFalse(nonTransient.isTransientDeviceCodePollTransportFailure(), nonTransient::class.simpleName)
        }
    }

    test("device code poll Retry-After mapping preserves valid delays and HTTP dates while dropping negative or invalid values") {
        assertEquals(
            OpenAiDeviceCodePoll.TransientFailure.RetryAfter.Delay(0.seconds),
            OpenAiRetryAfter.Delay(0.seconds).toDeviceCodePollRetryAfter(),
        )
        assertEquals(
            OpenAiDeviceCodePoll.TransientFailure.RetryAfter.Delay(45.seconds),
            parseRetryAfterHeader("45")?.toDeviceCodePollRetryAfter(),
        )
        assertNull(OpenAiRetryAfter.Delay((-1).seconds).toDeviceCodePollRetryAfter())
        assertNull(parseRetryAfterHeader("-5")?.toDeviceCodePollRetryAfter())
        assertNull(parseRetryAfterHeader("not-a-date")?.toDeviceCodePollRetryAfter())
        assertNull(parseRetryAfterHeader("   ")?.toDeviceCodePollRetryAfter())
        val expectedInstant = Instant.parse("2030-05-01T12:30:00Z")
        assertEquals(
            OpenAiDeviceCodePoll.TransientFailure.RetryAfter.Until(expectedInstant),
            parseRetryAfterHeader("Wed, 01 May 2030 12:30:00 GMT")?.toDeviceCodePollRetryAfter(),
        )
    }

    test("refresh error code parser extracts bounded validated codes without raw body text") {
        assertEquals("invalid_grant", parseRefreshErrorCode("""{"error":"INVALID_GRANT","error_description":"secret"}"""))
        assertEquals("refresh_token_reused", parseRefreshErrorCode("""{"error":{"code":"refresh_token_reused","type":"invalid_request"}}"""))
        assertEquals("refresh_token_expired", parseRefreshErrorCode("""{"error":{"type":"refresh_token_expired","message":"expired"}}"""))
        assertEquals("account.deactivated-1", parseRefreshErrorCode("""{"error":"account.deactivated-1"}"""))
        assertNull(parseRefreshErrorCode("""{"error":"has spaces and raw details"}"""))
        assertNull(parseRefreshErrorCode("""{"error":"${"a".repeat(65)}"}"""))
        assertNull(parseRefreshErrorCode("""{"message":"invalid_grant"}"""))
        assertNull(parseRefreshErrorCode("not json"))
        assertNull(parseRefreshErrorCode(""))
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
