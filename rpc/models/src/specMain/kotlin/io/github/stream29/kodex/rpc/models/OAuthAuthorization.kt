package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

/**
 * Prepared login shared by both OAuth targets.
 *
 * The id is unique within the connected backend's lifetime, not a durable credential handle.
 * The URL is transient authorization data for the frontend browser, not a setting or log value.
 */
@Serializable
public data class OAuthAuthorization(
    public val attemptId: Long,
    public val challenge: OAuthChallenge,
) {
    init {
        require(attemptId > 0) { "An OAuth attempt id must be positive." }
    }

    override fun toString(): String = "OAuthAuthorization(attemptId=$attemptId, challenge=$challenge)"
}

/** Events from a single OAuth operation: authorization first, then committed credentials. */
@Serializable
public sealed interface OAuthLoginEvent {
    @Serializable
    @SerialName("authorization")
    public data class Authorization(public val authorization: OAuthAuthorization) : OAuthLoginEvent

    @Serializable
    @SerialName("committed")
    public data object Committed : OAuthLoginEvent
}
