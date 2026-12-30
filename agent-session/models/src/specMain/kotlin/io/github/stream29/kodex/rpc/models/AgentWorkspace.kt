package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class ReconfigureAgentExecutionRequest(
    public val expectedRevertClock: String? = null,
    public val targetCwd: AgentCwd,
    public val targetProviderConfig: LlmConfig,
    /**
     * Three-valued execution intent: omitted/`null` preserves current execution intent at the
     * execution head, `true` explicitly resumes when legally supported, and `false` explicitly
     * parks after settlement without dropping unfinished work.
     */
    public val resume: Boolean? = null,
)

@Serializable
public sealed interface ReconfigureAgentExecutionResult {
    /** Acknowledges queue admission, not a change to the observed settings. */
    @Serializable
    @SerialName("accepted")
    public data object Accepted : ReconfigureAgentExecutionResult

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
