package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
public data class TenantInfo(
    public val tenantId: TenantId,
    public val name: String,
    public val createdAt: Instant,
    public val updatedAt: Instant,
)

@Serializable
public data class TenantMemberInfo(
    public val userId: UserId,
    public val displayName: String,
    public val role: TenantRole,
    public val createdAt: Instant,
)

/** User references may disappear after hard deletion. Only [acceptedAt] records consumption. */
@Serializable
public data class TenantInvitationInfo(
    public val inviteId: String,
    public val tenantId: TenantId,
    public val role: TenantRole,
    public val invitedBy: UserId?,
    public val expiresAt: Instant,
    public val acceptedAt: Instant?,
    public val acceptedUserId: UserId?,
    public val createdAt: Instant,
)

@Serializable
public class IssuedTenantInvitation(
    public val invitation: TenantInvitationInfo,
    public val token: String,
    public val invitePath: String,
) {
    override fun toString(): String = "IssuedTenantInvitation(invitation=$invitation, token=<redacted>, invitePath=<redacted>)"
}

@Serializable
public data class CreateTenantInvitationRequest(public val role: TenantRole, public val expiresInHours: Int)

@Serializable
public class AcceptTenantInvitationRequest(
    public val token: String,
    public val userId: UserId,
    public val displayName: String,
    public val password: String,
) {
    override fun toString(): String = "AcceptTenantInvitationRequest(token=<redacted>, userId=$userId, password=<redacted>)"
}

@Serializable
public data class UpdateTenantNameRequest(public val name: String)

@Serializable
public data class UpdateMemberRoleRequest(public val userId: UserId, public val role: TenantRole)

@Serializable
public data class RemoveMemberRequest(public val userId: UserId)

@Serializable
public data class UpdateProfileRequest(public val displayName: String)

/**
 * Test a single active member's transition against the locked tenant snapshot.
 * [activeOwnerCount] includes the target if an owner, but excludes all deleting members.
 * A null [nextRole] starts deletion. This predicate does not authorize the caller.
 */
public expect fun preservesLastOwner(activeOwnerCount: Int, currentRole: TenantRole, nextRole: TenantRole?): Boolean
