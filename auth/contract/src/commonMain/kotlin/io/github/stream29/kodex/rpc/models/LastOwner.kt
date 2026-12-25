package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.identity.TenantRole

public actual fun preservesLastOwner(activeOwnerCount: Int, currentRole: TenantRole, nextRole: TenantRole?): Boolean =
    activeOwnerCount > 1 ||
        (activeOwnerCount == 1 && (currentRole != TenantRole.Owner || nextRole == TenantRole.Owner))
