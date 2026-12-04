@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Authentication projection that never contains request credentials. Render a signed-in
 * identity/plan or the typed unavailable reason; this is not an OAuth completion receipt.
 * Its original package and serializer descriptors are part of the existing RPC contract.
 */
@Serializable
public sealed interface SettingsAuthenticationState {
    /**
     * Safe optional identity fields. Prefer email, then account id, then "Signed in"; append
     * the plan when known. Null means unknown, not an empty identity.
     *
     * @throws IllegalArgumentException if accountId or email is non-null but blank.
     */
    @Serializable
    public data class Authenticated(
        public val accountId: String? = null,
        public val planType: OpenAiSubscriptionPlan? = null,
        public val email: String? = null,
    ) : SettingsAuthenticationState {
        init {
            require(accountId == null || accountId.isNotBlank()) {
                "A Settings account id must be null or non-blank."
            }
            require(email == null || email.isNotBlank()) {
                "A Settings account email must be null or non-blank."
            }
        }
    }

    /** Render the typed reason and a sign-in action, never raw store/OAuth diagnostics. */
    @Serializable
    public data class Unavailable(
        public val reason: OpenAiAuthState.Unavailable,
    ) : SettingsAuthenticationState
}

@Serializable
public enum class CloudOpenAiCredentialStatus {
    @SerialName("active") Active,
    @SerialName("refresh_failed") RefreshFailed,
}

/** Public projection of one Postgres-managed OpenAI credential. Never contains raw tokens. */
@Serializable
public data class CloudOpenAiCredentialSummary(
    public val id: String,
    public val label: String,
    public val authMode: String,
    public val accountId: String? = null,
    public val email: String? = null,
    public val planType: OpenAiSubscriptionPlan? = null,
    public val status: CloudOpenAiCredentialStatus,
    public val lastError: String? = null,
    public val lastRefreshAt: Instant,
    public val updatedAt: Instant,
) {
    init {
        require(id.isNotBlank()) { "A credential id must not be blank." }
        require(label.isNotBlank()) { "A credential label must not be blank." }
        require(authMode.isNotBlank()) { "A credential authMode must not be blank." }
        require(accountId == null || accountId.isNotBlank()) { "A credential accountId must be null or non-blank." }
        require(email == null || email.isNotBlank()) { "A credential email must be null or non-blank." }
    }
}
