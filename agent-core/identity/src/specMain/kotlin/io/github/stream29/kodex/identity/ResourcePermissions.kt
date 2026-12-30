package io.github.stream29.kodex.identity

/**
 * Single role-to-resource grant tuple `(RoleRef, ResourceRef, Actions)` (R4c §3).
 *
 * Enforces tenant alignment and kind alignment between [role], [resource], and [actions].
 */
public data class ResourceRoleGrant(
    public val role: RoleRef,
    public val resource: ResourceRef,
    public val actions: ResourceActionSet,
) {
    init {
        require(role.tenantId == resource.tenantId) {
            "Role tenant '${role.tenantId}' does not match resource tenant '${resource.tenantId}'."
        }
        resource.requireActionSet(actions)
    }
}

/**
 * Outcome of evaluating effective actions for a single concrete resource target (R4c §3).
 *
 * Only [Allowed] authorizes actions in [EffectiveResourcePermissions.actions]; all other
 * variants represent default-deny outcomes with an empty action set.
 */
public enum class ResourceAuthorizationDecision {
    Allowed,
    DeniedNoAccess,
    DeniedInactiveCaller,
    DeniedIneligibleCredential,
    DeniedInactiveTarget,
    DeniedCrossTenant,
    DeniedInactiveOwner,
}

/**
 * Pure merged permissions for a single concrete [target] and [caller] (R4c §3).
 *
 * Carries no grant provenance entities and infers no intrinsic permissions. Instances
 * are created only through [evaluateResourcePermissions].
 */
public class EffectiveResourcePermissions internal constructor(
    public val caller: UserContext,
    public val target: ResourceRef,
    public val targetOwner: ResourceOwner,
    public val decision: ResourceAuthorizationDecision,
    public val actions: ResourceActionSet,
) {
    public fun allows(action: ResourceAction): Boolean =
        decision == ResourceAuthorizationDecision.Allowed &&
            target.accepts(action) &&
            action in actions

    public fun allowsAll(required: ResourceActionSet): Boolean =
        decision == ResourceAuthorizationDecision.Allowed &&
            target.accepts(required) &&
            required.actions.all { it in actions }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EffectiveResourcePermissions) return false
        return caller == other.caller &&
            target == other.target &&
            targetOwner == other.targetOwner &&
            decision == other.decision &&
            actions == other.actions
    }

    override fun hashCode(): Int {
        var result = caller.hashCode()
        result = 31 * result + target.hashCode()
        result = 31 * result + targetOwner.hashCode()
        result = 31 * result + decision.hashCode()
        result = 31 * result + actions.hashCode()
        return result
    }

    override fun toString(): String =
        "EffectiveResourcePermissions(caller=$caller, target=$target, targetOwner=$targetOwner, decision=$decision, actions=$actions)"
}

/**
 * Derives `roles(u) = {Tenant(t), Personal(t, u)} ∪ assignedRoles(u)` for an active,
 * credential-eligible caller (R4c §3).
 *
 * Returns an empty set if [callerActive] or [credentialEligible] is false. Any entry in
 * [assignedCustomRoles] belonging to another tenant is excluded.
 */
public expect fun resolveEffectiveRoles(
    caller: UserContext,
    assignedCustomRoles: Set<RoleRef.Custom>,
    callerActive: Boolean,
    credentialEligible: Boolean,
): Set<RoleRef>

/**
 * Returns the union of two action sets belonging to the same [ResourceKind].
 *
 * @throws IllegalArgumentException if [other] has a different [ResourceActionSet.kind].
 */
public expect fun ResourceActionSet.union(other: ResourceActionSet): ResourceActionSet

/**
 * Evaluates `permissions(u, x) = intrinsic(u, x) ∪ system(u, x) ∪ ⋃ grant(role, x)` for a
 * single concrete [target] after checking caller, credential, target liveness, tenant, and
 * private-owner preconditions (R4c §3).
 *
 * - Default-denies with an empty action set whenever any precondition fails.
 * - Matches [grants] strictly by exact [target] and effective same-tenant [RoleRef], preventing
 *   cross-target, cross-tenant, or cartesian-product combination.
 * - Ignores all [grants] for [ResourceOwner.Platform] targets.
 * - Restricts [grants] on [ResourceOwner.User] targets to usage-only actions (never `manage`).
 * - Merges caller-supplied [intrinsic] and [system] verbatim without inferring new rights.
 *
 * @throws IllegalArgumentException if [intrinsic] or [system] does not match [target]'s kind.
 */
public expect fun evaluateResourcePermissions(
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
): EffectiveResourcePermissions
