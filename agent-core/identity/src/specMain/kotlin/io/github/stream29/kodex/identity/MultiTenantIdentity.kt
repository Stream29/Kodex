package io.github.stream29.kodex.identity

import io.github.stream29.kodex.env.protocol.TokenRole
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/** @throws IllegalArgumentException if the tenant identifier is blank. */
@JvmInline
@Serializable
public value class TenantId(public val value: String) {
    init { require(value.isNotBlank()) }
    override fun toString(): String = value
}

/** Login identifiers are not trimmed or case-folded. */
public fun validUserId(value: String): Boolean =
    value.length in 1..128 && value.none { it.isWhitespace() || it.isISOControl() }

/** @throws IllegalArgumentException if [value] does not satisfy [validUserId]. */
@JvmInline
@Serializable
public value class UserId(public val value: String) {
    init { require(validUserId(value)) }
    override fun toString(): String = value
}

@Serializable
public enum class TenantRole {
    @SerialName("owner") Owner,
    @SerialName("member") Member,
}

@Serializable
public enum class ResourceScope {
    @SerialName("user") User,
    @SerialName("tenant") Tenant,
}

@Serializable
public data class UserContext(public val userId: UserId, public val tenantId: TenantId, public val role: TenantRole)

@Serializable
public sealed interface ResourceOwner {
    @Serializable
    @SerialName("user")
    public data class User(public val userId: UserId, public val tenantId: TenantId) : ResourceOwner

    @Serializable
    @SerialName("tenant")
    public data class Tenant(public val tenantId: TenantId) : ResourceOwner

    @Serializable
    @SerialName("platform")
    public data object Platform : ResourceOwner
}

/** The receiver holds the reference. Platform ≤ Tenant(w) ≤ User(u, w). */
public expect fun ResourceOwner.isDownwardClosedReference(target: ResourceOwner): Boolean

public expect fun ResourceOwner.isVisibleTo(caller: UserContext): Boolean

public expect fun ResourceOwner.canWriteBy(caller: UserContext): Boolean

/**
 * Omitted scope is personal. Returns null for AgentCli (not a device credential) or
 * an explicit tenant request other than an Owner approving an EnvironmentAgent.
 */
public expect fun resolveDeviceAuthOwner(
    role: TokenRole,
    caller: UserContext,
    requestedScope: ResourceScope? = null,
): ResourceOwner?
