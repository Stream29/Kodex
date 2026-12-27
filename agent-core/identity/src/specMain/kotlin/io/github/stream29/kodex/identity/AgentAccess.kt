package io.github.stream29.kodex.identity

/** [Personal] covers operations already restricted to the caller, including personal streams. */
public enum class AgentAction {
    History, ListAgents, Sql, Control, Configure, Derive, Ask, Schedule, Observe, Personal, Terminal, Media,
}

/** Ordered by inclusion. Both [Self] and [Tenant] require the caller's tenant. */
public enum class AgentScope { None, Self, Tenant }

/** Only [Allowed] authorizes an individual target. [ScopeFilter] requires filtering before querying. */
public enum class AgentAccessDecision {
    Allowed, ScopeFilter, DeniedNoScope, DeniedCrossTenant, DeniedNotSelf,
}

/**
 * Ownership decision, not a transferable permission. [scope] is [AgentScope.None] on denial.
 * @property target Verified owner for an individual review; null for a collection filter.
 */
public class AgentAccessReview internal constructor(
    public val originalCaller: UserContext,
    public val action: AgentAction,
    public val target: UserContext?,
    public val roleLimit: AgentScope,
    public val actionLimit: AgentScope,
    public val scope: AgentScope,
    public val decision: AgentAccessDecision,
)

/**
 * Intersects the authenticated caller's role limit with the action's existing limit.
 * Credential, host, liveness and service-specific checks remain mandatory at the call site.
 * @param target Active owner, or null to request a collection filter. An unresolved individual
 * target must be rejected by the resolver, never submitted as a collection.
 */
public expect fun review(
    originalCaller: UserContext,
    action: AgentAction,
    target: UserContext?,
): AgentAccessReview

/** Collection scope from [review]. [AgentScope.None] forbids execution. */
public expect fun reviewAgentAccess(caller: UserContext, action: AgentAction): AgentScope

/** Whether [review] permits this individual [owner] for the authenticated receiver. */
public expect fun UserContext.canAccessAgent(owner: UserContext, action: AgentAction): Boolean
