@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.provider

import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import kotlin.time.Instant

/** Derived write payload when inserting, relogging, or refreshing an OpenAI credential. */
public data class CredentialWritePayload(
    public val authMode: String,
    public val accountId: String?,
    public val email: String?,
    public val planType: OpenAiSubscriptionPlan?,
    public val tokens: OpenAiSubscriptionTokens,
    public val expiresAt: Instant?,
    public val lastRefreshAt: Instant,
) {
    public companion object {
        public fun fromTokens(tokens: OpenAiSubscriptionTokens, refreshAt: Instant): CredentialWritePayload {
            val idClaims = tokens.idToken.subscriptionJwtClaims()
            val accessClaims = tokens.accessToken.subscriptionJwtClaims()
            return CredentialWritePayload(
                authMode = "chatgpt",
                accountId = tokens.accountId?.takeIf(String::isNotBlank) ?: idClaims.accountId,
                email = idClaims.email?.takeIf(String::isNotBlank),
                planType = idClaims.planType,
                tokens = tokens,
                expiresAt = accessClaims.expiresAt,
                lastRefreshAt = refreshAt,
            )
        }
    }
}
