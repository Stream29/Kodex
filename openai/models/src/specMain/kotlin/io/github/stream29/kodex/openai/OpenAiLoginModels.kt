package io.github.stream29.kodex.openai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Instant

/** Result returned by an OAuth token exchange or refresh operation. */
public typealias OpenAiLoginResult<Success> = OpenAiResult<Success, OpenAiLoginError>

/**
 * Structured failure returned by the OpenAI OAuth token endpoint.
 *
 * This is a value rather than an exception so callers can decide whether to
 * preserve credentials, show a login error, retry later, or continue with a
 * different authentication source.
 */
public data class OpenAiLoginError(
    /** HTTP status code returned by the token endpoint. */
    public val statusCode: Int,
    /** Stable human-readable description for logs and presentation. */
    public val message: String,
    /** Optional validated lowercase structured error code extracted from a refresh error body. */
    public val errorCode: String? = null,
    /** Optional non-negative relative Retry-After delay in seconds. */
    public val retryAfterDelaySeconds: Long? = null,
    /** Optional absolute Retry-After deadline parsed from an HTTP-date header. */
    public val retryAfterUntil: Instant? = null,
)

/** Authorization-code and PKCE verifier received by the local login flow. */
public data class OpenAiAuthorizationCodeExchange(
    public val authorizationCode: String,
    public val redirectUri: String,
    public val codeVerifier: String,
) {
    init {
        require(authorizationCode.isNotBlank()) { "authorizationCode must not be blank." }
        require(redirectUri.isNotBlank()) { "redirectUri must not be blank." }
        require(codeVerifier.isNotBlank()) { "codeVerifier must not be blank." }
    }
}

/** Partial OAuth token rotation returned by the refresh-token endpoint. */
@Serializable
public data class OpenAiSubscriptionTokenRefresh(
    @SerialName("id_token")
    public val idToken: String? = null,
    @SerialName("access_token")
    public val accessToken: String? = null,
    @SerialName("refresh_token")
    public val refreshToken: String? = null,
)

/**
 * Interactive Device Code Flow challenge returned by the OpenAI device authorization endpoint.
 * Never expose [deviceAuthId] outside backend code.
 */
@Serializable
public data class OpenAiDeviceCodeChallenge(
    public val deviceAuthId: String,
    public val userCode: String,
    public val verificationUrl: String,
    public val callbackRedirectUri: String,
    public val intervalSeconds: Long,
) {
    init {
        require(deviceAuthId.isNotBlank()) { "deviceAuthId must not be blank." }
        require(userCode.isNotBlank()) { "userCode must not be blank." }
        require(verificationUrl.isNotBlank()) { "verificationUrl must not be blank." }
        require(callbackRedirectUri.isNotBlank()) { "callbackRedirectUri must not be blank." }
        require(intervalSeconds >= 1L) { "intervalSeconds must be at least 1." }
    }

    override fun toString(): String =
        "OpenAiDeviceCodeChallenge(deviceAuthId=<redacted>, userCode=<redacted>, verificationUrl=$verificationUrl, intervalSeconds=$intervalSeconds)"
}

/** Authorization code and server-issued PKCE material returned when Device Code polling succeeds. */
public data class OpenAiDeviceCodeAuthorization(
    public val authorizationCode: String,
    public val codeChallenge: String,
    public val codeVerifier: String,
) {
    init {
        require(authorizationCode.isNotBlank()) { "authorizationCode must not be blank." }
        require(codeChallenge.isNotBlank()) { "codeChallenge must not be blank." }
        require(codeVerifier.isNotBlank()) { "codeVerifier must not be blank." }
    }

    override fun toString(): String =
        "OpenAiDeviceCodeAuthorization(authorizationCode=<redacted>, codeChallenge=<redacted>, codeVerifier=<redacted>)"
}

/** Result of a single poll against the OpenAI device authorization token endpoint. */
public sealed interface OpenAiDeviceCodePoll {
    public data object Pending : OpenAiDeviceCodePoll

    public data class TransientFailure(
        public val retryAfter: RetryAfter? = null,
    ) : OpenAiDeviceCodePoll {
        public sealed interface RetryAfter {
            public data class Delay(public val duration: Duration) : RetryAfter {
                init {
                    require(!duration.isNegative()) { "Retry-After delay must not be negative." }
                }
            }

            public data class Until(public val instant: Instant) : RetryAfter
        }
    }

    public data class Authorized(
        public val authorization: OpenAiDeviceCodeAuthorization,
    ) : OpenAiDeviceCodePoll
}
