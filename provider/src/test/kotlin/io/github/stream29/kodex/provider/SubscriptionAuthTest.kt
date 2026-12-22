package io.github.stream29.kodex.provider

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.OpenAiLoginError
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.OpenAiRefreshTransportException
import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import javax.net.ssl.SSLHandshakeException
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Valid JWT, scheduling, refresh failure classification, and backoff model assertions. */
val subscriptionAuthTest by testSuite {
    test("access token expiry schedules refresh five minutes early") {
        val expiresAt = Instant.parse("2030-01-01T03:00:00Z")
        val tokens = authHelperTokens().copy(accessToken = authHelperJwt(expiresAt))
        assertEquals(expiresAt - 5.minutes, subscriptionRefreshAt(tokens, expiresAt - 4.days))
    }

    test("opaque access token falls back to eight days from the last refresh") {
        val lastRefresh = Instant.parse("2030-01-01T00:00:00Z")
        assertEquals(lastRefresh + 8.days, subscriptionRefreshAt(authHelperTokens(), lastRefresh))
    }

    test("ID token account plan and email survive JWT claim extraction") {
        val refreshedAt = Instant.parse("2030-01-01T00:00:00Z")
        val tokens = authHelperTokens().copy(idToken = authHelperJwt(refreshedAt + 1.days), accountId = null)
        val payload = CredentialWritePayload.fromTokens(tokens, refreshedAt)
        assertEquals("jwt-account", payload.accountId)
        assertEquals(OpenAiSubscriptionPlan.Plus, payload.planType)
        assertEquals("jwt@example.com", payload.email)
        assertEquals("opaque-access", payload.tokens.accessToken)
        assertEquals(
            "explicit-account",
            CredentialWritePayload.fromTokens(tokens.copy(accountId = "explicit-account"), refreshedAt).accountId,
        )
        assertEquals(
            "jwt-account",
            CredentialWritePayload.fromTokens(tokens.copy(accountId = " "), refreshedAt).accountId,
        )
    }

    for ((raw, expected) in listOf(
        "promax" to OpenAiSubscriptionPlan.ProMax,
        "PROMAX" to OpenAiSubscriptionPlan.ProMax,
        "future-plan" to null,
    )) {
        test("JWT plan $raw preserves authentication across refresh") {
            val refreshedAt = Instant.parse("2030-01-01T00:00:00Z")
            val tokens = authHelperTokens().copy(
                idToken = authHelperJwt(refreshedAt + 1.days, raw),
                accountId = null,
            )
            val initialPayload = CredentialWritePayload.fromTokens(tokens, refreshedAt)
            assertEquals(expected, initialPayload.planType)
            assertEquals("jwt-account", initialPayload.accountId)
            assertEquals("jwt@example.com", initialPayload.email)
            assertEquals("opaque-access", initialPayload.tokens.accessToken)

            val auth = ActiveSubscriptionAuth(tokens = tokens, lastRefresh = refreshedAt)
            val partial = auth.refreshed(
                OpenAiSubscriptionTokenRefresh(accessToken = "rotated-access"),
                refreshedAt + 1.days,
            )
            val refreshedPayload = CredentialWritePayload.fromTokens(partial.tokens, partial.lastRefresh)
            assertEquals(expected, refreshedPayload.planType)
            assertEquals("rotated-access", refreshedPayload.tokens.accessToken)
        }
    }

    test("refresh can adopt a ProMax ID token without replacing omitted credentials") {
        val refreshedAt = Instant.parse("2030-01-01T00:00:00Z")
        val original = ActiveSubscriptionAuth(
            authHelperTokens().copy(idToken = authHelperJwt(refreshedAt + 1.days)),
            refreshedAt,
        )
        val refreshed = original.refreshed(
            OpenAiSubscriptionTokenRefresh(idToken = authHelperJwt(refreshedAt + 2.days, "promax")),
            refreshedAt + 1.days,
        )
        assertEquals(OpenAiSubscriptionPlan.Plus, CredentialWritePayload.fromTokens(original.tokens, original.lastRefresh).planType)
        assertEquals(OpenAiSubscriptionPlan.ProMax, CredentialWritePayload.fromTokens(refreshed.tokens, refreshed.lastRefresh).planType)
        assertEquals(original.tokens.accessToken, refreshed.tokens.accessToken)
        assertEquals(original.tokens.refreshToken, refreshed.tokens.refreshToken)
        assertEquals(original.tokens.accountId, refreshed.tokens.accountId)
    }

    test("partial refresh preserves omitted ID and refresh tokens and changes only refresh timestamp") {
        val refreshedAt = Instant.parse("2030-01-01T00:00:00Z")
        val original = ActiveSubscriptionAuth(authHelperTokens(), refreshedAt)
        val refreshed = original.refreshed(
            OpenAiSubscriptionTokenRefresh(accessToken = "rotated-access"),
            refreshedAt + 1.days,
        )
        assertEquals(original.tokens.copy(accessToken = "rotated-access"), refreshed.tokens)
        assertEquals(refreshedAt + 1.days, refreshed.lastRefresh)
        assertEquals(original.tokens, original.refreshed(OpenAiSubscriptionTokenRefresh(), refreshedAt).tokens)
    }

    test("OAuth refresh HTTP error classification stops only on 400/401/403 with explicit terminal codes") {
        for (status in listOf(400, 401, 403)) {
            for (code in TerminalOAuthRefreshErrorCodes) {
                val lower = classifyOAuthRefreshHttpError(
                    OpenAiLoginError(statusCode = status, message = "rejected", errorCode = code),
                )
                assertEquals(OAuthRefreshFailureKind.TerminalCredentialInvalid, lower, "HTTP $status $code")
                val upper = classifyOAuthRefreshHttpError(
                    OpenAiLoginError(statusCode = status, message = "rejected", errorCode = code.uppercase()),
                )
                assertEquals(OAuthRefreshFailureKind.TerminalCredentialInvalid, upper, "HTTP $status ${code.uppercase()}")
            }
            // Bare 400/401/403, unknown error codes, or free-text message substrings must stay retryable.
            assertIs<OAuthRefreshFailureKind.Retryable>(
                classifyOAuthRefreshHttpError(OpenAiLoginError(statusCode = status, message = "invalid_grant in message")),
            )
            assertIs<OAuthRefreshFailureKind.Retryable>(
                classifyOAuthRefreshHttpError(OpenAiLoginError(statusCode = status, message = "waf", errorCode = "waf_blocked")),
            )
            assertIs<OAuthRefreshFailureKind.Retryable>(
                classifyOAuthRefreshHttpError(OpenAiLoginError(statusCode = status, message = "bad", errorCode = "invalid grant")),
            )
        }

        val until = Instant.parse("2030-01-01T01:00:00Z")
        for (status in listOf(408, 429, 500, 502, 503, 504)) {
            val classified = classifyOAuthRefreshHttpError(
                OpenAiLoginError(
                    statusCode = status,
                    message = "transient",
                    errorCode = "invalid_grant",
                    retryAfterDelaySeconds = 180L,
                    retryAfterUntil = until,
                ),
            )
            val retryable = assertIs<OAuthRefreshFailureKind.Retryable>(classified, "HTTP $status")
            assertEquals(180L, retryable.retryAfterDelaySeconds)
            assertEquals(until, retryable.retryAfterUntil)
        }
    }

    test("OAuth refresh exception classification separates provably pre-send from post-send unknown outcome") {
        assertIs<OAuthRefreshFailureKind.Retryable>(
            classifyOAuthRefreshException(OpenAiRefreshTransportException(false, "connect", ConnectException("refused"))),
        )
        assertEquals(
            OAuthRefreshFailureKind.OutcomeUnknown,
            classifyOAuthRefreshException(OpenAiRefreshTransportException(true, "after send", ConnectException("reset"))),
        )
        for (preSend in listOf<Throwable>(
            UnknownHostException("dns"),
            ConnectException("refused"),
            NoRouteToHostException("no route"),
            SSLHandshakeException("tls"),
            UnresolvedAddressException(),
        )) {
            assertIs<OAuthRefreshFailureKind.Retryable>(
                classifyOAuthRefreshException(preSend),
                preSend::class.simpleName,
            )
        }
        for (unknown in listOf<Throwable>(
            SocketTimeoutException("read timed out"),
            EOFException("eof"),
            IOException("broken pipe"),
            SerializationException("malformed json"),
        )) {
            assertEquals(
                OAuthRefreshFailureKind.OutcomeUnknown,
                classifyOAuthRefreshException(unknown),
                unknown::class.simpleName,
            )
        }
    }

    test("OAuth refresh backoff follows 2/4/8/16/30m ladder and respects bounded Retry-After") {
        val now = Instant.parse("2030-01-01T00:00:00Z")
        assertEquals(2.minutes, computeOAuthRefreshBackoff(0, now))
        assertEquals(2.minutes, computeOAuthRefreshBackoff(1, now))
        assertEquals(4.minutes, computeOAuthRefreshBackoff(2, now))
        assertEquals(8.minutes, computeOAuthRefreshBackoff(3, now))
        assertEquals(16.minutes, computeOAuthRefreshBackoff(4, now))
        assertEquals(30.minutes, computeOAuthRefreshBackoff(5, now))
        assertEquals(30.minutes, computeOAuthRefreshBackoff(9, now))

        // Retry-After floor respects exponential minimum; ceiling caps absurdly distant server directives.
        assertEquals(2.minutes, computeOAuthRefreshBackoff(1, now, retryAfterDelaySeconds = 0L))
        assertEquals(2.minutes, computeOAuthRefreshBackoff(1, now, retryAfterDelaySeconds = 60L))
        assertEquals(10.minutes, computeOAuthRefreshBackoff(1, now, retryAfterDelaySeconds = 600L))
        assertEquals(6.hours, computeOAuthRefreshBackoff(1, now, retryAfterDelaySeconds = 1_000_000L))
        assertEquals(2.minutes, computeOAuthRefreshBackoff(1, now, retryAfterDelaySeconds = -30L))

        assertEquals(2.minutes, computeOAuthRefreshBackoff(1, now, retryAfterUntil = now - 5.minutes))
        assertEquals(2.minutes, computeOAuthRefreshBackoff(1, now, retryAfterUntil = now + 30.seconds))
        assertEquals(15.minutes, computeOAuthRefreshBackoff(1, now, retryAfterUntil = now + 15.minutes))
        assertEquals(6.hours, computeOAuthRefreshBackoff(1, now, retryAfterUntil = now + 24.hours))
    }

    test("OAuth refresh diagnostics and credential fingerprint are deterministic and microsecond-normalized") {
        val knownErr = OpenAiLoginError(400, "OpenAI login request failed with HTTP 400 (Bad Request).", errorCode = "invalid_grant")
        val knownDiag = oauthRefreshHttpFailureDiagnostic(knownErr)
        assertTrue(knownDiag.contains("; invalid_grant (invalid grant)"))
        assertEquals(knownDiag, oauthRefreshHttpFailureDiagnostic(knownErr))

        val customErr = OpenAiLoginError(403, "OpenAI login request failed with HTTP 403 (Forbidden).", errorCode = "custom_upstream_code")
        val customDiag = oauthRefreshHttpFailureDiagnostic(customErr)
        assertTrue(customDiag.endsWith("; custom_upstream_code"))

        val t1 = Instant.fromEpochSeconds(1_900_000_000L, 123_456_400)
        val t1Rounded = Instant.fromEpochSeconds(1_900_000_000L, 123_456_000)
        val t2 = Instant.fromEpochSeconds(1_900_000_000L, 123_456_600)
        val t2Rounded = Instant.fromEpochSeconds(1_900_000_000L, 123_457_000)
        assertEquals(
            oauthCredentialFingerprint("p1", "acc", "ref", t1),
            oauthCredentialFingerprint("p1", "acc", "ref", t1Rounded),
        )
        assertEquals(
            oauthCredentialFingerprint("p1", "acc", "ref", t2),
            oauthCredentialFingerprint("p1", "acc", "ref", t2Rounded),
        )
        assertNotEquals(
            oauthCredentialFingerprint("p1", "acc", "ref", t1Rounded),
            oauthCredentialFingerprint("p1", "acc", "ref", t2Rounded),
        )
    }
}

private fun authHelperTokens() = OpenAiSubscriptionTokens("opaque-id", "opaque-access", "refresh", "account")

private fun authHelperJwt(expiresAt: Instant, plan: String = "plus"): String {
    val payload = buildJsonObject {
        put("exp", expiresAt.epochSeconds)
        put("email", "jwt@example.com")
        put("https://api.openai.com/auth", buildJsonObject {
            put("chatgpt_account_id", "jwt-account")
            put("chatgpt_plan_type", plan)
        })
    }
    return "e30." + Base64.UrlSafe.encode(payload.toString().encodeToByteArray()).trimEnd('=') + "."
}
