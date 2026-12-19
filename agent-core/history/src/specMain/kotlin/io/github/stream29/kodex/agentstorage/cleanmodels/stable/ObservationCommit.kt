package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.PlanItemArg

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** No measurable response: preserve dispatch evidence without creating a usage or TPS sample. */
@Serializable
@SerialName("responses_observation")
public data class StableResponsesObservation(
    public val diagnostics: TokenCountDiagnostics,
) : AgentCommit

/** A planned retry. Its attempt number and reason are observational, not replay input. */
@Serializable
@SerialName("retry")
public data class StableRetry(
    public val attempt: Int,
    public val message: String,
) : AgentCommit

/** A terminal execution error, distinct from model-visible tool failures. */
@Serializable
@SerialName("error")
public data class StableError(
    public val message: String? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("stop_command_id")
    public val stopCommandId: String? = null,
    @SerialName("turn_clock")
    public val turnClock: Long? = null,
    @SerialName("revert_clock")
    public val revertClock: Long? = null,
    @SerialName("abort_reason") public val abortReason: TurnAbortReason? = null,
    @SerialName("raw_stop_reason") public val rawStopReason: String? = null,
    /** Only a provider-visible stop contributes a message to the next request. */
    @SerialName("model_visible") public val modelVisible: Boolean = false,
) : IndexCommit {
    public val wasCancelled: Boolean get() = abortReason == TurnAbortReason.Cancelled
    public val detail: String? get() = message ?: rawStopReason

    init {
        require(!modelVisible || abortReason != null) { "A visible stop requires its original stop reason." }
    }
}

/** The Agent's own lifecycle, distinct from messages and notifications about its children. */
@Serializable
public sealed interface AgentLifecycleCommit : IndexCommit

/** A completion explicitly recorded for an Agent, independently of provider output. */
@Serializable
@SerialName("agent_completed")
public data class StableAgentCompleted(
    public val outcome: AgentCompletionOutcome,
    public val reason: String? = null,
) : AgentLifecycleCommit

/** The next request's prompt policy, shared by queued controls and committed history. */
@Serializable
public enum class ResumeReason {
    @SerialName("user_requested")
    UserRequested,

    @SerialName("recovery_after_disconnect")
    RecoveryAfterDisconnect,

    @SerialName("execution_reconfigured")
    ExecutionReconfigured,

    @SerialName("subagent_completion_required")
    SubagentCompletionRequired,
}

/** An accepted request to continue, not a message, a result, or a provider cursor. */
@Serializable
@SerialName("resume")
public data class StableResume(
    public val reason: ResumeReason? = null,
    @SerialName("command_id") public val commandId: String? = null,
) : AgentLifecycleCommit

/** A timeline note. Only selected checkpoint notes enter model history. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("message_commit")
public data class StableMessageCommit(
    public val message: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val compaction: ManualCompactionResult? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val todo: List<PlanItemArg>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("system_notice")
    public val systemNotice: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("acp_native")
    public val acpNative: Boolean = false,
) : CompactionRetainedItem

public val StableMessageCommit.isSystemNotice: Boolean get() = compaction != null || systemNotice

public expect fun StableMessageCommit.formatRetainedProgressNote(): String?

/** Strict CLI input. An empty array explicitly clears the todo list. */
public expect fun parseCommitTodo(source: String): List<PlanItemArg>

/** Returns a diagnostic before persistence, or null for a valid note. */
public expect fun progressNoteProblem(message: String, todo: List<PlanItemArg>?, acpNative: Boolean = false): String?

/** A committed result shares the checkpoint's index and transaction. Other results are notes only. */
@Serializable
public data class ManualCompactionResult(
    @SerialName("command_id") public val commandId: String,
    public val status: Status,
    public val reason: String? = null,
) {
    @Serializable
    public enum class Status {
        @SerialName("committed") Committed,
        @SerialName("rejected") Rejected,
        @SerialName("generation_failed") GenerationFailed,
        @SerialName("commit_failed") CommitFailed,
    }
}
