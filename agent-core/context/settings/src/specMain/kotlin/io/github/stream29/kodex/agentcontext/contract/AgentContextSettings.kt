package io.github.stream29.kodex.agentcontext.contract

import kotlinx.serialization.Serializable

/** Source selection is shared; the bound daemon resolves all directories. */
public interface AgentContextSettings {
    public val sources: AgentContextSourceSettings
}

/**
 * Context document (`AGENTS.md`, `AGENTS.override.md`, or `SKILL.md`) fetched from a bound remote
 * execution environment instead of the local host filesystem.
 */
@Serializable
public data class RemoteContextDocument(
    public val path: String,
    public val scope: String,
    public val kind: String,
    public val content: String,
)
