package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix

/**
 * Renders the complete transient instructions for a turn, separate from conversation history.
 */
public expect fun AgentContextPrefix.render(): String
