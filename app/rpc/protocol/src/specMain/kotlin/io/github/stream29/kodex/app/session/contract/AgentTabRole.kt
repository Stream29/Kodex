package io.github.stream29.kodex.app.session.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

public sealed interface AgentTabRole {
    /** No authoritative ancestry yet. Neither root nor subagent actions are available. */
    public data object Resolving : AgentTabRole
    public data object Root : AgentTabRole
    public data class Subagent(public val parentId: AgentId, public val rootId: AgentId) : AgentTabRole
}
