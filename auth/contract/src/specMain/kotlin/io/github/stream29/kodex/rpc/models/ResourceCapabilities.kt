package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.identity.ResourceActionSet
import io.github.stream29.kodex.identity.ResourceRef
import kotlinx.serialization.Serializable

/**
 * Caller-scoped capability snapshot for a concrete [ResourceRef] (R4c §4, U1).
 *
 * Carries the caller's effective [actions] together with explicit lifecycle and governance
 * capability flags ([canGrant], [canDelete], [canTransfer], [canManageDevices]).
 * [readOnly] is derived strictly from `!actions.hasManage` and must not be used to infer
 * any other capability.
 *
 * Pure DTO: performs no role union, intrinsic permission evaluation, or authorization check.
 *
 * @throws IllegalArgumentException if [actions] does not match [resource]'s kind.
 */
@Serializable
public data class ResourceCapabilities(
    public val resource: ResourceRef,
    public val actions: ResourceActionSet,
    public val canGrant: Boolean,
    public val canDelete: Boolean,
    public val canTransfer: Boolean,
    public val canManageDevices: Boolean,
) {
    init {
        resource.requireActionSet(actions)
    }

    /** Derived strictly from `!actions.hasManage`; never infers other capabilities. */
    public val readOnly: Boolean
        get() = !actions.hasManage
}
