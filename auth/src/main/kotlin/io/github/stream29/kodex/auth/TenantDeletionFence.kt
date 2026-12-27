package io.github.stream29.kodex.auth

import kotlin.time.Instant

/** Pure two-phase deletion step derived from durable tenant fence state and remaining user rows. */
public enum class TenantDeletionStep {
    /** Tenant is active (even if it currently has zero users); never auto-delete an unfenced tenant. */
    KeepActive,

    /** Tenant is fenced for deletion and still has member rows awaiting drain/hard-delete. */
    DrainMembers,

    /** Tenant is fenced for deletion and all member rows are gone; safe to execute `DELETE FROM tenants`. */
    FinalizeTenant,
}

/**
 * Evaluate the durable two-phase tenant deletion state machine.
 * Zero members alone never triggers deletion; [tenantDeletingAt] must be non-null.
 */
public fun evaluateTenantDeletionStep(
    tenantDeletingAt: Instant?,
    remainingUsers: Int,
): TenantDeletionStep {
    require(remainingUsers >= 0) { "remainingUsers must be non-negative: $remainingUsers" }
    return when {
        tenantDeletingAt == null -> TenantDeletionStep.KeepActive
        remainingUsers > 0 -> TenantDeletionStep.DrainMembers
        else -> TenantDeletionStep.FinalizeTenant
    }
}

/** Reject new invitations, accepts, role changes, and tenant-scoped background refreshes once fenced. */
public fun canAcceptTenantMutation(tenantDeletingAt: Instant?): Boolean = tenantDeletingAt == null
