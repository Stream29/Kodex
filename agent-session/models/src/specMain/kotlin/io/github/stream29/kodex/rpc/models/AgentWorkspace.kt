package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class ReconfigureAgentExecutionRequest(
    public val expectNonce: String? = null,
    public val targetCwd: AgentCwd,
    public val targetProviderConfig: AgentProviderConfig,
    public val resume: Boolean,
)

@Serializable
public sealed interface ReconfigureAgentExecutionResult {
    @Serializable
    @SerialName("updated")
    public data class Updated(
        public val commitIndex: Long,
        public val workspace: AgentCwd,
        public val runner: AgentRunnerSettings,
        public val compacted: Boolean = false,
    ) : ReconfigureAgentExecutionResult

    @Serializable
    @SerialName("rejected")
    public data class Rejected(
        public val reason: ReconfigureAgentExecutionRejection,
        public val message: String? = null,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val replayFailure: ExecutionReplayFailure? = null,
    ) : ReconfigureAgentExecutionResult
}

/** The target cannot replay the retained history as-is; no compaction was attempted. */
@Serializable
public enum class ExecutionReplayFailure {
    IncompatibleHistory,
    UnreadableNativeCheckpoint,
    ContextBudgetExceeded,
}

@Serializable
public enum class ReconfigureAgentExecutionRejection {
    BaselineMismatch,
    AgentBusy,
    @Deprecated("Unanswered ask_user is now inherited across execution switches; retained for wire 0.14.0 compatibility.")
    PendingAskUnanswered,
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
