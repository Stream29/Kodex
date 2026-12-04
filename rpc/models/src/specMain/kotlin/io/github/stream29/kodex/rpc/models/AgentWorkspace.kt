package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.Serializable

/** Atomic environment and directory snapshot committed for a persisted Agent. */
@Serializable
public data class AgentWorkspaceSnapshot(
    public val environmentId: String,
    public val workingDirectory: String,
)

@Serializable
public sealed interface AgentWorkspaceUpdateResult {
    @Serializable
    public data class Updated(public val workspace: AgentWorkspaceSnapshot) : AgentWorkspaceUpdateResult

    @Serializable
    public data class Rejected(public val reason: AgentWorkspaceRejection) : AgentWorkspaceUpdateResult
}

@Serializable
public enum class AgentWorkspaceRejection {
    BaselineMismatch,
    ChildEnvironmentChangeForbidden,
    InvalidCrossEnvironmentPath,
    InvalidRelativeBase,
    InvalidPath,
    NotDirectory,
    DirectoryUnavailable,
    UnknownEnvironment,
    EnvironmentOffline,
    EnvironmentRevoked,
    ConnectionChanged,
    Unsupported,
}
