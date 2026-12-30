package io.github.stream29.kodex.identity

public actual fun resolveEffectiveRoles(
    caller: UserContext,
    assignedCustomRoles: Set<RoleRef.Custom>,
    callerActive: Boolean,
    credentialEligible: Boolean,
): Set<RoleRef> {
    if (!callerActive || !credentialEligible) return emptySet()
    return buildSet {
        add(RoleRef.Tenant(caller.tenantId))
        add(RoleRef.Personal(caller.tenantId, caller.userId))
        for (role in assignedCustomRoles) {
            if (role.tenantId == caller.tenantId) {
                add(role)
            }
        }
    }
}

public actual fun ResourceActionSet.union(other: ResourceActionSet): ResourceActionSet = when {
    this is ResourceActionSet.Provider && other is ResourceActionSet.Provider ->
        ResourceActionSet.Provider(allowed + other.allowed)
    this is ResourceActionSet.Environment && other is ResourceActionSet.Environment ->
        ResourceActionSet.Environment(allowed + other.allowed)
    this is ResourceActionSet.Mcp && other is ResourceActionSet.Mcp ->
        ResourceActionSet.Mcp(allowed + other.allowed)
    this is ResourceActionSet.Acp && other is ResourceActionSet.Acp ->
        ResourceActionSet.Acp(allowed + other.allowed)
    else -> throw IllegalArgumentException(
        "Cannot combine actions for '${kind.wireName}' with actions for '${other.kind.wireName}'.",
    )
}

private fun ResourceActionSet.usageOnly(): ResourceActionSet = when (this) {
    is ResourceActionSet.Provider ->
        ResourceActionSet.Provider(allowed.filterTo(LinkedHashSet()) { it.isUsage })
    is ResourceActionSet.Environment ->
        ResourceActionSet.Environment(allowed.filterTo(LinkedHashSet()) { it.isUsage })
    is ResourceActionSet.Mcp ->
        ResourceActionSet.Mcp(allowed.filterTo(LinkedHashSet()) { it.isUsage })
    is ResourceActionSet.Acp ->
        ResourceActionSet.Acp(allowed.filterTo(LinkedHashSet()) { it.isUsage })
}

public actual fun evaluateResourcePermissions(
    caller: UserContext,
    target: ResourceRef,
    targetOwner: ResourceOwner,
    assignedCustomRoles: Set<RoleRef.Custom>,
    grants: Iterable<ResourceRoleGrant>,
    intrinsic: ResourceActionSet,
    system: ResourceActionSet,
    callerActive: Boolean,
    ownerActive: Boolean,
    targetActive: Boolean,
    credentialEligible: Boolean,
): EffectiveResourcePermissions {
    target.requireActionSet(intrinsic)
    target.requireActionSet(system)

    fun deny(decision: ResourceAuthorizationDecision): EffectiveResourcePermissions =
        EffectiveResourcePermissions(
            caller = caller,
            target = target,
            targetOwner = targetOwner,
            decision = decision,
            actions = ResourceActionSet.empty(target.kind),
        )

    if (!callerActive) return deny(ResourceAuthorizationDecision.DeniedInactiveCaller)
    if (!credentialEligible) return deny(ResourceAuthorizationDecision.DeniedIneligibleCredential)
    if (!targetActive) return deny(ResourceAuthorizationDecision.DeniedInactiveTarget)
    if (!target.belongsTo(caller.tenantId)) return deny(ResourceAuthorizationDecision.DeniedCrossTenant)

    when (targetOwner) {
        is ResourceOwner.Tenant -> {
            if (targetOwner.tenantId != caller.tenantId) {
                return deny(ResourceAuthorizationDecision.DeniedCrossTenant)
            }
        }
        is ResourceOwner.User -> {
            if (targetOwner.tenantId != caller.tenantId) {
                return deny(ResourceAuthorizationDecision.DeniedCrossTenant)
            }
            if (!ownerActive) {
                return deny(ResourceAuthorizationDecision.DeniedInactiveOwner)
            }
        }
        ResourceOwner.Platform -> Unit
    }

    val granted = if (targetOwner == ResourceOwner.Platform) {
        ResourceActionSet.empty(target.kind)
    } else {
        val effectiveRoles = resolveEffectiveRoles(
            caller = caller,
            assignedCustomRoles = assignedCustomRoles,
            callerActive = true,
            credentialEligible = true,
        )
        var accumulated = ResourceActionSet.empty(target.kind)
        for (grant in grants) {
            if (grant.resource != target) continue
            if (grant.role !in effectiveRoles) continue
            val contribution = if (targetOwner is ResourceOwner.User) {
                grant.actions.usageOnly()
            } else {
                grant.actions
            }
            accumulated = accumulated.union(contribution)
        }
        accumulated
    }

    val effective = intrinsic.union(system).union(granted)
    val decision = if (effective.isEmpty) {
        ResourceAuthorizationDecision.DeniedNoAccess
    } else {
        ResourceAuthorizationDecision.Allowed
    }
    return EffectiveResourcePermissions(
        caller = caller,
        target = target,
        targetOwner = targetOwner,
        decision = decision,
        actions = effective,
    )
}
