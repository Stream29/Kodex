package io.github.stream29.kodex.agentcontext.prefix.render

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.openai.ResponseItem

/**
 * Renders current host context into the transient prefix of one Responses request.
 *
 * Emits Developer-role sections for the shared `kodex <domain> <action>` CLI toolset,
 * the built-in `spawn_terminal`, mailbox `await_event`, and `read_media` tools, and
 * [AgentContextPrefix.availableSkills], followed by contextual User-role sections for
 * `AGENTS.md` and `<environment_context>`. [AgentContextPrefix.requestUserInputMode]
 * controls whether the built-in guidance allows questions and documents `kodex ask`.
 *
 * The returned items are intentionally never written to agent storage.
 */
public expect fun AgentContextPrefix.render(): List<ResponseItem.HistoryItem>
