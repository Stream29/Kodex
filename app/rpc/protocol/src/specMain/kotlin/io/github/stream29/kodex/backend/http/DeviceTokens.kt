package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Metadata for one persisted cloud device token (never contains plaintext or hash). */
@Serializable
public data class DeviceTokenRecord(
    @SerialName("token_id") public val tokenId: String,
    public val label: String,
    public val role: TokenRole = TokenRole.FrontendClient,
    @SerialName("bound_environment_id") public val boundEnvironmentId: EnvironmentId? = null,
    @SerialName("created_at") public val createdAt: Instant,
    @SerialName("expires_at") public val expiresAt: Instant? = null,
    @SerialName("revoked_at") public val revokedAt: Instant? = null,
    @SerialName("last_used_at") public val lastUsedAt: Instant? = null,
) {
    public val isFrontend: Boolean get() = role == TokenRole.FrontendClient
    public val isEnvironmentAgent: Boolean get() = role == TokenRole.EnvironmentAgent
}

/** One-time issuance response carrying [plaintextToken] (redacted in [toString]). */
@Serializable
public data class IssuedDeviceToken(
    public val record: DeviceTokenRecord,
    @SerialName("token") public val plaintextToken: String,
) {
    override fun toString(): String = "IssuedDeviceToken(record=$record, plaintextToken=<redacted>)"
}

@Serializable
public data class DeviceTokenTarget(public val role: TokenRole, public val label: String, public val environmentId: EnvironmentId?) {
    public fun record(id: String, createdAt: Instant, expiresAt: Instant?): DeviceTokenRecord {
        val name = label.trim()
        require(name.isNotEmpty()) { "Device token label must not be blank." }
        require(role != TokenRole.EnvironmentAgent || environmentId != null) {
            "boundEnvironmentId is required when creating an EnvironmentAgent token."
        }
        require(expiresAt == null || expiresAt > createdAt) { "Device token expiration must be in the future." }
        return DeviceTokenRecord(id, name, role, environmentId, createdAt, expiresAt)
    }

    public companion object {
        public fun parse(role: String, label: String, environmentId: String?): DeviceTokenTarget? {
            val cleanLabel = label.trim()
            if (cleanLabel.length !in 1..128 || cleanLabel.any(Char::isISOControl)) return null
            return when (role) {
                "frontend" -> if (environmentId == null) DeviceTokenTarget(TokenRole.FrontendClient, cleanLabel, null) else null
                "agent" -> {
                    val id = environmentId?.trim() ?: return null
                    if (id.length !in 1..128 || id.any(Char::isISOControl)) return null
                    DeviceTokenTarget(TokenRole.EnvironmentAgent, cleanLabel, EnvironmentId(id))
                }
                else -> null
            }
        }
    }
}
