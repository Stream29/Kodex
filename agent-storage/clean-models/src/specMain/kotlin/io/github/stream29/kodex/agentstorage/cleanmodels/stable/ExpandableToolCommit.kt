package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.Serializable

/**
 * Work-timeline tool commit that can be rendered as an expandable tool entry in history.
 *
 * Encompasses work-level [AgentCommit.CompletedTool] items as well as non-tool-paired
 * external ACP tool calls ([StableAcpToolCall]) and archived legacy fallback tool calls
 * ([StableFallbackJsonTool]).
 */
@Serializable
public sealed interface ExpandableToolCommit : WorkCommit
