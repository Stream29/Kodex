package io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract

import kotlinx.io.files.Path

/**
 * One raw source contributing to AGENTS.md instructions.
 *
 * @property source Exact discovered source file.
 * @property text Model-visible instruction text from this source.
 */
public data class AgentsMdInstruction(
    public val source: Path,
    public val text: String,
)
