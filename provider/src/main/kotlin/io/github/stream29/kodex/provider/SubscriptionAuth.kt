@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.provider

import io.github.stream29.kodex.openai.OpenAiLoginError
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.OpenAiRefreshTransportException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLHandshakeException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.serialization.SerializationException

internal data class ActiveSubscriptionAuth(
    val tokens: OpenAiSubscriptionTokens,
    val lastRefresh: Instant,
) {
    fun refreshed(
        response: OpenAiSubscriptionTokenRefresh,
        refreshedAt: Instant,
    ): ActiveSubscriptionAuth = copy(
        tokens = tokens.copy(
            idToken = response.idToken ?: tokens.idToken,
            accessToken = response.accessToken ?: tokens.accessToken,
            refreshToken = response.refreshToken ?: tokens.refreshToken,
        ),
        lastRefresh = refreshedAt,
    )
}

public fun subscriptionRefreshAt(
    tokens: OpenAiSubscriptionTokens,
    lastRefresh: Instant,
): Instant {
    val expiresAt = tokens.accessToken.subscriptionJwtClaims().expiresAt
    return expiresAt?.minus(RefreshWindow) ?: lastRefresh + RefreshFallbackInterval
}

internal sealed interface OAuthRefreshFailureKind {
    data object TerminalCredentialInvalid : OAuthRefreshFailureKind

    data class Retryable(
        val retryAfterDelaySeconds: Long? = null,
        val retryAfterUntil: Instant? = null,
    ) : OAuthRefreshFailureKind

    data object OutcomeUnknown : OAuthRefreshFailureKind
}

internal val ValidOAuthErrorCodeRegex: Regex = Regex("^[a-z0-9._-]{1,64}$")

internal val TerminalOAuthRefreshErrorCodes: Set<String> = setOf(
    "invalid_grant",
    "refresh_token_reused",
    "refresh_token_expired",
    "refresh_token_revoked",
    "account_deactivated",
    "account_suspended",
    "account_disabled",
    "session_revoked",
)

internal fun classifyOAuthRefreshHttpError(error: OpenAiLoginError): OAuthRefreshFailureKind {
    val normalizedCode = error.errorCode
        ?.trim()
        ?.lowercase()
        ?.takeIf(ValidOAuthErrorCodeRegex::matches)
    if (error.statusCode in TerminalCredentialStatusCodes &&
        normalizedCode != null &&
        normalizedCode in TerminalOAuthRefreshErrorCodes
    ) {
        return OAuthRefreshFailureKind.TerminalCredentialInvalid
    }
    return OAuthRefreshFailureKind.Retryable(
        retryAfterDelaySeconds = error.retryAfterDelaySeconds,
        retryAfterUntil = error.retryAfterUntil,
    )
}

internal fun classifyOAuthRefreshException(failure: Throwable): OAuthRefreshFailureKind {
    val chain = failure.boundedCauseChain()
    val trackedTransport = chain.firstOrNull { it is OpenAiRefreshTransportException } as? OpenAiRefreshTransportException
    if (trackedTransport != null) {
        return if (trackedTransport.requestSent) {
            OAuthRefreshFailureKind.OutcomeUnknown
        } else {
            OAuthRefreshFailureKind.Retryable()
        }
    }
    if (chain.any { it is SerializationException }) {
        return OAuthRefreshFailureKind.OutcomeUnknown
    }
    if (chain.any(Throwable::isExplicitPreSendTransportException)) {
        return OAuthRefreshFailureKind.Retryable()
    }
    return OAuthRefreshFailureKind.OutcomeUnknown
}

internal fun computeOAuthRefreshBackoff(
    failureCount: Int,
    now: Instant,
    retryAfterDelaySeconds: Long? = null,
    retryAfterUntil: Instant? = null,
): Duration {
    val baseBackoff = when {
        failureCount <= 1 -> 2.minutes
        failureCount == 2 -> 4.minutes
        failureCount == 3 -> 8.minutes
        failureCount == 4 -> 16.minutes
        else -> 30.minutes
    }
    val relativeDelay = retryAfterDelaySeconds
        ?.takeIf { it >= 0L }
        ?.coerceAtMost(MaxOAuthRefreshRetryAfter.inWholeSeconds)
        ?.seconds
    val absoluteDelay = retryAfterUntil
        ?.takeIf { it > now }
        ?.let { (it - now).coerceAtMost(MaxOAuthRefreshRetryAfter) }
    val serverDelay = maxDuration(relativeDelay, absoluteDelay)
    return if (serverDelay != null) maxOf(baseBackoff, serverDelay) else baseBackoff
}

internal fun Throwable.boundedCauseChain(maxDepth: Int = 16): List<Throwable> {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val result = mutableListOf<Throwable>()
    var current: Throwable? = this
    while (current != null && result.size < maxDepth && seen.add(current)) {
        result += current
        current = current.cause
    }
    return result
}

private fun Throwable.isExplicitPreSendTransportException(): Boolean =
    this is UnknownHostException ||
        this is ConnectException ||
        this is NoRouteToHostException ||
        this is SSLHandshakeException ||
        this is UnresolvedAddressException ||
        javaClass.name == KtorConnectTimeoutExceptionName

private fun maxDuration(a: Duration?, b: Duration?): Duration? = when {
    a == null -> b
    b == null -> a
    a >= b -> a
    else -> b
}

private val TerminalCredentialStatusCodes: Set<Int> = setOf(400, 401, 403)
private const val KtorConnectTimeoutExceptionName: String = "io.ktor.client.network.sockets.ConnectTimeoutException"
private val MaxOAuthRefreshRetryAfter: Duration = 6.hours
private val RefreshWindow: Duration = 5.minutes
private val RefreshFallbackInterval: Duration = 8.days
