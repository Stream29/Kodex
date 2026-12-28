package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix

/** Complete transient instructions for a built-in Responses or Gemini request. */
public expect fun AgentContextPrefix.renderBuiltIn(): String

/** Stable system prompt append for a managed ACP session, independent of host documents and interpreters. */
public expect fun AgentContextPrefix.renderAcp(): String
