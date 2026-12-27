package io.github.stream29.kodex.identity

internal fun AgentScope.intersect(other: AgentScope): AgentScope = minOf(this, other)

public actual fun review(
    originalCaller: UserContext,
    action: AgentAction,
    target: UserContext?,
): AgentAccessReview {
    val roleLimit = if (originalCaller.role.canManageTenant) AgentScope.Tenant else AgentScope.Self
    val actionLimit = when (action) {
        AgentAction.Personal -> AgentScope.Self
        AgentAction.History, AgentAction.ListAgents, AgentAction.Sql, AgentAction.Control,
        AgentAction.Configure, AgentAction.Derive, AgentAction.Ask, AgentAction.Schedule,
        AgentAction.Observe, AgentAction.Terminal, AgentAction.Media -> AgentScope.Tenant
    }
    val limit = roleLimit.intersect(actionLimit)
    val decision = when (limit) {
        AgentScope.None -> AgentAccessDecision.DeniedNoScope
        AgentScope.Self, AgentScope.Tenant -> when {
            target == null -> AgentAccessDecision.ScopeFilter
            target.tenantId != originalCaller.tenantId -> AgentAccessDecision.DeniedCrossTenant
            target.userId == originalCaller.userId || limit == AgentScope.Tenant -> AgentAccessDecision.Allowed
            else -> AgentAccessDecision.DeniedNotSelf
        }
    }
    val scope = when (decision) {
        AgentAccessDecision.Allowed, AgentAccessDecision.ScopeFilter -> limit
        AgentAccessDecision.DeniedNoScope, AgentAccessDecision.DeniedCrossTenant,
        AgentAccessDecision.DeniedNotSelf -> AgentScope.None
    }
    return AgentAccessReview(originalCaller, action, target, roleLimit, actionLimit, scope, decision)
}

public actual fun reviewAgentAccess(caller: UserContext, action: AgentAction): AgentScope =
    review(caller, action, target = null).scope

public actual fun UserContext.canAccessAgent(owner: UserContext, action: AgentAction): Boolean =
    review(this, action, owner).decision == AgentAccessDecision.Allowed
