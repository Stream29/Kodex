package io.github.stream29.kodex.identity

import io.github.stream29.kodex.env.protocol.TokenRole
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

private fun isCanonicalLowercaseUuid(value: String): Boolean {
    if (value.length != 36) return false
    for (index in 0 until 36) {
        val ch = value[index]
        val valid = if (index == 8 || index == 13 || index == 18 || index == 23) {
            ch == '-'
        } else {
            ch in '0'..'9' || ch in 'a'..'f'
        }
        if (!valid) return false
    }
    return true
}

/**
 * Canonical 36-character lowercase UUID identifying a tenant (not trimmed, case-folded,
 * or restricted by UUID version or variant).
 * @throws IllegalArgumentException if [value] is not a canonical lowercase UUID.
 */
@JvmInline
@Serializable
public value class TenantId(public val value: String) {
    init { require(isCanonicalLowercaseUuid(value)) { "TenantId must be a canonical lowercase UUID." } }
    override fun toString(): String = value
}

/**
 * Validates internal user ID references only (not login inputs): accepts only a canonical
 * 36-character lowercase UUID without trimming, case-folding, or version/variant checks.
 */
public fun validUserId(value: String): Boolean = isCanonicalLowercaseUuid(value)

/** @throws IllegalArgumentException if [value] does not satisfy [validUserId]. */
@JvmInline
@Serializable
public value class UserId(public val value: String) {
    init { require(validUserId(value)) { "UserId must be a canonical lowercase UUID." } }
    override fun toString(): String = value
}

@Serializable
public enum class TenantRole {
    @SerialName("owner") Owner,
    @SerialName("admin") Admin,
    @SerialName("member") Member;

    public val canManageTenant: Boolean
        get() = this == Owner || this == Admin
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
 * Resolves the target ownership for transferring a resource from [current] to [targetScope].
 * Strictly closed on `{User(caller.userId, caller.tenantId), Tenant(caller.tenantId)}` for callers
 * with [TenantRole.canManageTenant]. Idempotent when [current] already matches [targetScope];
 * returns null for members, peer-owned private resources, cross-tenant resources, and [ResourceOwner.Platform].
 */
public expect fun resolveResourceScopeTransfer(
    caller: UserContext,
    current: ResourceOwner,
    targetScope: ResourceScope,
): ResourceOwner?

/**
 * Omitted scope is personal. Returns null for AgentCli (not a device credential) or
 * an explicit tenant request other than an Owner or Admin approving an EnvironmentAgent.
 */
public expect fun resolveDeviceAuthOwner(
    role: TokenRole,
    caller: UserContext,
    requestedScope: ResourceScope? = null,
): ResourceOwner?
