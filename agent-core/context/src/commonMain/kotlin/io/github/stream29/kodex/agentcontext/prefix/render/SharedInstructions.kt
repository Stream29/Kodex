package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta

// Keep mutable session titles out of ACP's connection-scoped prompt.
internal fun AgentSessionMeta.renderIdentity(): String {
    val parentId = agentPath.lastOrNull()
        ?: return "You are Session #$agentId, working directly with the user."
    return "You are subagent #$agentId, delegated by parent agent #$parentId. " +
        "Your agent hierarchy (root to you) is ${agentPath.joinToString(" → ")} → $agentId. " +
        "Work from the task you received and match its language. " +
        "A final response records success and notifies the parent. " +
        "If blocked or unable to finish, run `kodex agent throw` (`--message`, `--file`, or `--stdin`) to end this execution as failed. Whether success or failure, your completion will automatically notify your parent, don't notify manually."
}
