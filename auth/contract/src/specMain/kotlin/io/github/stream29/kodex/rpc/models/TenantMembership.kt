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
    public val username: String,
    public val displayName: String,
    public val role: TenantRole,
    public val createdAt: Instant,
)

/** Maximum rows before applying the response byte limit. */
public const val TenantInvitationPageSize: Int = 50

/** Pass null for [after] on the first page. Unaccepted invitations include expired ones. */
@Serializable
public data class TenantInvitationQuery(
    public val unacceptedOnly: Boolean,
    public val after: TenantInvitationCursor?,
)

/** Exact key of the last received row, in descending creation time and ascending ID order. */
@Serializable
public data class TenantInvitationCursor(
    public val createdAt: Instant,
    public val inviteId: String,
) {
    init {
        // PostgreSQL finite timestamps have microsecond precision; never round a continuation key.
        require(createdAt.epochSeconds in -210_866_803_200L until 9_224_318_016_000L &&
            createdAt.nanosecondsOfSecond % 1_000 == 0
        ) { "Invalid invitation cursor timestamp." }
        require('\u0000' !in inviteId) { "Invalid invitation cursor ID." }
    }
}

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

/** Never return tenant/user IDs, the inviter, accepted account or management ID to a link visitor. */
@Serializable
public data class TenantInvitationPreview(
    public val tenantName: String,
    public val role: TenantRole,
    public val expiresAt: Instant,
    public val emailVerificationEnabled: Boolean = false,
)

/**
 * Request to send an email verification code for a pending tenant invitation.
 */
@Serializable
public class InviteEmailCodeRequest(
    public val token: String,
    public val email: String,
) {
    init {
        require(token.isNotBlank()) { "An invitation token must not be blank." }
        require(email.isNotBlank()) { "An email address must not be blank." }
    }

    override fun toString(): String = "InviteEmailCodeRequest(redacted)"
}

/**
 * Request to accept a tenant invitation and create a new user account.
 *
 * @property email Optional email address to bind; null or ASCII-space-only omits email registration.
 * @property emailCode Verification code required when [email] is supplied; must be null when [email] is omitted.
 */
@Serializable
public class AcceptTenantInvitationRequest(
    public val token: String,
    public val username: String,
    public val email: String? = null,
    public val displayName: String,
    public val password: String,
    public val emailCode: String? = null,
) {
    init {
        val hasEmail = email != null && !email.all { it == ' ' }
        if (hasEmail) {
            require(!emailCode.isNullOrBlank()) {
                "An email verification code is required when an email address is supplied."
            }
        } else {
            require(emailCode == null) {
                "An email verification code must not be supplied without an email address."
            }
        }
    }

    override fun toString(): String = "AcceptTenantInvitationRequest(redacted)"
}

@Serializable
public data class UpdateTenantNameRequest(public val name: String)

@Serializable
public data class UpdateMemberRoleRequest(public val userId: UserId, public val role: TenantRole)

@Serializable
public data class RemoveMemberRequest(public val userId: UserId)

/**
 * Receipt returned by member removal (G128).
 *
 * - [Marked]: proves a deletion fence was written or observed; final deletion is not confirmed,
 *   and this does not guarantee the fence still exists or that every cancel signal succeeded.
 * - [Removed]: preserves final-deletion success semantics; does not guarantee best-effort external cleanup.
 */
@Serializable
public enum class MemberRemovalResult {
    Marked,
    Removed,
}

@Serializable
public data class UpdateProfileRequest(public val displayName: String)

@Serializable
public data class TransferTenantOwnershipRequest(public val targetUserId: UserId)

public enum class TenantTransitionOutcome {
    Allowed,
    Forbidden,
    OwnerProtected,
}

/**
 * Evaluate a single active member role change ([nextRole] != null) or removal ([nextRole] == null)
 * under the three-role single-owner invariant. Use [canTransferTenantOwnership] to change the owner.
 */
public expect fun evaluateTenantMemberTransition(
    callerRole: TenantRole,
    targetRole: TenantRole,
    nextRole: TenantRole?,
    sameUser: Boolean,
): TenantTransitionOutcome

/**
 * Evaluate an atomic ownership transfer from the caller to another active member in the same tenant.
 */
public expect fun canTransferTenantOwnership(
    callerRole: TenantRole,
    targetRole: TenantRole,
    sameUser: Boolean,
): Boolean
