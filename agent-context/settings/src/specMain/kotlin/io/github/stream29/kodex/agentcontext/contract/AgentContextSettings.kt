package io.github.stream29.kodex.agentcontext.contract

import io.github.stream29.kodex.env.workspace.QualifiedCwd
import kotlinx.io.files.Path
import kotlinx.serialization.Serializable

/**
 * Minimal application-wide settings required to resolve Agent context.
 *
 * A frontend or backend settings model may implement this interface without
 * exposing its concrete type or unrelated settings to AgentState.
 *
 * @property agentsHome Root directory used for Agents-level AGENTS and skills.
 * @property kodexHome Kodex-owned application data directory used for its
 * AGENTS and skills. This is distinct from the external Codex data source.
 */
public interface AgentContextSettings {
    public val agentsHome: Path

    public val kodexHome: Path

    public val codexHome: Path

    public val sources: AgentContextSourceSettings
}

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

/** Result of a fresh daemon context scan. Invalid paths and scan limits remain errors. */
public sealed interface RemoteContextScan {
    /** Registered environment name and configured path, if displayable. */
    public val qualifiedCwd: QualifiedCwd?

    public data class Available(
        public val documents: List<RemoteContextDocument>,
        override val qualifiedCwd: QualifiedCwd? = null,
    ) : RemoteContextScan

    /** The daemon is reachable, but the configured path is missing or is not a directory. */
    public data class WorkingDirectoryMissing(
        public val userDocuments: List<RemoteContextDocument>,
        override val qualifiedCwd: QualifiedCwd?,
    ) : RemoteContextScan

    public data class Offline(
        override val qualifiedCwd: QualifiedCwd?,
        public val onlineEnvironmentNames: List<String>,
    ) : RemoteContextScan
}
