package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import kotlinx.serialization.SerialName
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

/**
 * Single atomic reconfiguration request unifying workspace `(environmentId, cwd)` and execution
 * runner (`Responses` / `Acp`) changes.
 */
@Serializable
public data class ReconfigureAgentExecutionRequest(
    public val expectNonce: String? = null,
    public val targetEnvironmentId: String,
    public val targetCwd: String,
    public val targetRunner: AgentRunnerSettings,
) {
    init {
        require(targetEnvironmentId.isNotBlank()) { "targetEnvironmentId must not be blank." }
        require(targetCwd.isNotBlank()) { "targetCwd must not be blank." }
    }
}

@Serializable
public sealed interface ReconfigureAgentExecutionResult {
    @Serializable
    @SerialName("updated")
    public data class Updated(
        public val commitIndex: Int,
        public val workspace: AgentWorkspaceSnapshot,
        public val runner: AgentRunnerSettings,
        public val compacted: Boolean = false,
    ) : ReconfigureAgentExecutionResult

    @Serializable
    @SerialName("rejected")
    public data class Rejected(
        public val reason: ReconfigureAgentExecutionRejection,
        public val message: String? = null,
    ) : ReconfigureAgentExecutionResult
}

@Serializable
public enum class ReconfigureAgentExecutionRejection {
    BaselineMismatch,
    AgentBusy,
    PendingAskUnanswered,
    ChildEnvironmentChangeForbidden,
    InvalidPath,
    NotDirectory,
    DirectoryUnavailable,
    UnknownEnvironment,
    EnvironmentOffline,
    EnvironmentRevoked,
    ProviderUnavailable,
    AcpClientUnavailable,
    AcpEnvironmentMismatch,
    CompactionFailed,
    Unsupported,
}
