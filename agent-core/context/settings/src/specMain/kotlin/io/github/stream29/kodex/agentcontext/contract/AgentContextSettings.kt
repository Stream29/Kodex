package io.github.stream29.kodex.agentcontext.contract

import io.github.stream29.kodex.env.protocol.QualifiedCwd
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

/** A bounded scan can omit or truncate context independently of the working directory's availability. */
public sealed interface RemoteContextScan {
    /** Registered environment name and configured path, if displayable. */
    public val qualifiedCwd: QualifiedCwd?
    /**
     * `true` when scan limits, the 32 KiB project instruction budget (on the daemon or backend fallback),
     * or isolated optional source/skill errors caused context to be omitted or truncated.
     */
    public val truncated: Boolean get() = false

    public data class Available(
        public val documents: List<RemoteContextDocument>,
        override val qualifiedCwd: QualifiedCwd? = null,
        override val truncated: Boolean = false,
    ) : RemoteContextScan

    /** The daemon is reachable, but the configured path is missing or is not a directory. */
    public data class WorkingDirectoryMissing(
        public val userDocuments: List<RemoteContextDocument>,
        override val qualifiedCwd: QualifiedCwd?,
        override val truncated: Boolean = false,
    ) : RemoteContextScan

    public data class Offline(
        override val qualifiedCwd: QualifiedCwd?,
        public val onlineEnvironmentNames: List<String>,
    ) : RemoteContextScan
}
