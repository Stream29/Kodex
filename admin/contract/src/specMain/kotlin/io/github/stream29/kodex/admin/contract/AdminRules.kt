package io.github.stream29.kodex.admin.contract

import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId

/** Decision produced when an operator updates a member role or deletes a user. */
public sealed interface AdminRoleDecision {
    /** Transition is valid; when [demoteOwnerId] is non-null, demote that owner to Admin first in the same transaction. */
    public data class Allowed(public val demoteOwnerId: UserId? = null) : AdminRoleDecision

    /** Target user is currently fenced for deletion. */
    public data object TargetDeleting : AdminRoleDecision

    /** Promoting [targetUserId] to Owner requires confirming replacement of [existingOwnerId]. */
    public data class RequiresOwnerReplacementConfirmation(public val existingOwnerId: UserId) : AdminRoleDecision

    /** Demoting or deleting the sole active Owner requires explicit confirmation to leave the tenant without an Owner. */
    public data object RequiresNoOwnerConfirmation : AdminRoleDecision
}

/**
 * Evaluate an admin-initiated role change under the three-role single-owner invariant with
 * explicit override confirmations.
 */
public expect fun evaluateAdminRoleChange(
    targetUserId: UserId,
    targetRole: TenantRole,
    targetDeleting: Boolean,
    activeOwnerId: UserId?,
    nextRole: TenantRole,
    replaceExistingOwner: Boolean,
    confirmWithoutOwner: Boolean,
): AdminRoleDecision

/**
 * Evaluate an admin-initiated single-user deletion fence.
 * Allows overriding Last-Owner only when [confirmWithoutOwner] is true.
 */
public expect fun evaluateAdminUserDeletion(
    targetUserId: UserId,
    targetRole: TenantRole,
    targetDeleting: Boolean,
    activeOwnerId: UserId?,
    confirmWithoutOwner: Boolean,
): AdminRoleDecision

/**
 * Admin may issue an Owner invitation only when the tenant is active and currently has no active Owner.
 */
public expect fun canIssueAdminOwnerInvite(
    tenantDeleting: Boolean,
    hasActiveOwner: Boolean,
): Boolean

/**
 * Sanitize audit metadata strictly via an allowlist of non-secret keys and value checks.
 * Never persists passwords, admin tokens, device tokens, session tokens, PHC hashes, or invite tokens.
 */
public expect fun sanitizeAuditDetail(
    action: String,
    raw: Map<String, String>,
): Map<String, String>

/** Return the isolated admin session cookie name; never collides with business `kodex_session`. */
public expect fun adminSessionCookieName(secure: Boolean): String

/**
 * Fail-closed CSRF origin verification for admin routes.
 * Safe methods (`GET`, `HEAD`, `OPTIONS`) pass; mutations require exact same-origin confirmation.
 */
public expect fun isAllowedAdminMutationOrigin(
    method: String,
    originHeader: String?,
    secFetchSite: String?,
    expectedOrigin: String,
): Boolean
