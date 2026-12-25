package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.identity.ResourceScope
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** The two durable device roles. Scoped agent-shell credentials are never issued or listed here. */
@Serializable
public enum class AccessDeviceRole { Frontend, Agent }

/** Metadata only: bearer token plaintext and hashes are never returned by listing APIs. */
@Serializable
public data class AccessDeviceToken(
    public val id: String,
    public val label: String,
    public val role: AccessDeviceRole,
    public val environmentId: String?,
    public val createdAt: Instant,
    public val expiresAt: Instant?,
    public val revokedAt: Instant?,
)

@Serializable
public data class CreateAccessDeviceToken(
    public val label: String,
    public val role: AccessDeviceRole,
    public val environmentId: String? = null,
    public val expiresInDays: Int? = null,
    public val scope: ResourceScope? = null,
)

/** Returned only to the caller of a successful creation. */
@Serializable
public class IssuedAccessDeviceToken(public val metadata: AccessDeviceToken, public val token: String) {
    override fun toString(): String = "IssuedAccessDeviceToken(metadata=$metadata, token=<redacted>)"
}

@Serializable
public data class AccessPasskey(
    public val id: String,
    public val label: String,
    public val createdAt: Instant,
    public val lastUsedAt: Instant?,
)

@Serializable
public class ChangeAccessPassword(public val currentPassword: String, public val newPassword: String) {
    override fun toString(): String = "ChangeAccessPassword(currentPassword=<redacted>, newPassword=<redacted>)"
}

@Serializable
public enum class AccessPasswordChangeResult { Changed, WrongPassword, InvalidNewPassword, RateLimited, Uninitialized }
