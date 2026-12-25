package io.github.stream29.kodex.identity

import io.github.stream29.kodex.env.protocol.TokenRole

public actual fun ResourceOwner.isDownwardClosedReference(target: ResourceOwner): Boolean =
    target == ResourceOwner.Platform || target == this ||
        (this is ResourceOwner.User && target is ResourceOwner.Tenant && tenantId == target.tenantId)

public actual fun ResourceOwner.isVisibleTo(caller: UserContext): Boolean =
    ResourceOwner.User(caller.userId, caller.tenantId).isDownwardClosedReference(this)

public actual fun ResourceOwner.canWriteBy(caller: UserContext): Boolean = when (this) {
    is ResourceOwner.User -> isVisibleTo(caller)
    is ResourceOwner.Tenant -> caller.role == TenantRole.Owner && tenantId == caller.tenantId
    ResourceOwner.Platform -> false
}

public actual fun resolveDeviceAuthOwner(
    role: TokenRole,
    caller: UserContext,
    requestedScope: ResourceScope?,
): ResourceOwner? = when {
    role == TokenRole.AgentCli -> null
    requestedScope != ResourceScope.Tenant -> ResourceOwner.User(caller.userId, caller.tenantId)
    role == TokenRole.EnvironmentAgent && caller.role == TenantRole.Owner -> ResourceOwner.Tenant(caller.tenantId)
    else -> null
}
