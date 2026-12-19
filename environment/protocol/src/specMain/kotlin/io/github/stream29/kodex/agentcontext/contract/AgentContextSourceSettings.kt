package io.github.stream29.kodex.agentcontext.contract

import kotlinx.serialization.Serializable

/** Enablement and user-defined roots used by one context resolution snapshot. */
@Serializable
public data class AgentContextSourceSettings(
    public val agentsHomeEnabled: Boolean = true,
    public val kodexHomeEnabled: Boolean = true,
    public val codexHomeEnabled: Boolean = true,
    public val gitRootEnabled: Boolean = true,
    public val workingDirectoryEnabled: Boolean = true,
    public val customSources: List<AgentContextCustomSource> = emptyList(),
)

/** One user-defined context root retained in settings order. */
@Serializable
public data class AgentContextCustomSource(
    public val path: String,
    public val enabled: Boolean = true,
) {
    init {
        require(path.isNotBlank()) { "A custom context source path must not be blank." }
    }
}
