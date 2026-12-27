package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.identity.TenantRole

public actual fun evaluateTenantMemberTransition(
    callerRole: TenantRole,
    targetRole: TenantRole,
    nextRole: TenantRole?,
    sameUser: Boolean,
): TenantTransitionOutcome = when {
    !callerRole.canManageTenant -> TenantTransitionOutcome.Forbidden
    sameUser -> when {
        callerRole == TenantRole.Owner && targetRole == TenantRole.Owner && nextRole != TenantRole.Owner ->
            TenantTransitionOutcome.OwnerProtected
        else -> TenantTransitionOutcome.Forbidden
    }
    targetRole == TenantRole.Owner ->
        if (callerRole == TenantRole.Owner) TenantTransitionOutcome.OwnerProtected else TenantTransitionOutcome.Forbidden
    nextRole == TenantRole.Owner ->
        if (callerRole == TenantRole.Owner) TenantTransitionOutcome.OwnerProtected else TenantTransitionOutcome.Forbidden
    else -> TenantTransitionOutcome.Allowed
}

public actual fun canTransferTenantOwnership(
    callerRole: TenantRole,
    targetRole: TenantRole,
    sameUser: Boolean,
): Boolean = callerRole == TenantRole.Owner && !sameUser && targetRole != TenantRole.Owner
