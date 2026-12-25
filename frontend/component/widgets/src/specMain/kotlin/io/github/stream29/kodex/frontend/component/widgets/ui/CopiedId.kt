package io.github.stream29.kodex.frontend.component.widgets.ui

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.session.contract.AgentTabRole

public fun formatCopiedSessionId(id: AgentId): String = "Session ${id.value}"

public fun formatCopiedAgentId(id: AgentId): String = "Agent ${id.value}"

public fun formatCopiedId(id: AgentId, role: AgentTabRole): String = when (role) {
    AgentTabRole.Root -> formatCopiedSessionId(id)
    is AgentTabRole.Subagent -> formatCopiedAgentId(id)
    AgentTabRole.Resolving -> id.value.toString()
}

public fun formatCopiedIdToast(copiedText: String): String = "Copied \"$copiedText\""
