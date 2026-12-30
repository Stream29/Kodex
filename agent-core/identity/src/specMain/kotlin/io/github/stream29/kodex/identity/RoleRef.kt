package io.github.stream29.kodex.identity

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
 * Canonical 36-character lowercase UUID identifying a custom role (`custom_roles.role_id`).
 * Not trimmed, case-folded, or restricted by UUID version or variant.
 * @throws IllegalArgumentException if [value] is not a canonical lowercase UUID.
 */
@JvmInline
@Serializable
public value class RoleId(public val value: String) {
    init { require(isCanonicalLowercaseUuid(value)) { "RoleId must be a canonical lowercase UUID." } }
    override fun toString(): String = value
}

/**
 * Identity of a role within a tenant for resource authorization.
 *
 * Distinct from [TenantRole] (governance level) and [ResourceOwner] (resource lifecycle ownership).
 */
@Serializable
public sealed interface RoleRef {
    public val tenantId: TenantId

    @Serializable
    @SerialName("tenant")
    public data class Tenant(
        public override val tenantId: TenantId,
    ) : RoleRef

    @Serializable
    @SerialName("personal")
    public data class Personal(
        public override val tenantId: TenantId,
        public val userId: UserId,
    ) : RoleRef

    @Serializable
    @SerialName("custom")
    public data class Custom(
        public override val tenantId: TenantId,
        public val roleId: RoleId,
    ) : RoleRef
}
