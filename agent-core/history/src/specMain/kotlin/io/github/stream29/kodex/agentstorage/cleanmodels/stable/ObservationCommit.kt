package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** No measurable response: preserve dispatch evidence without creating a usage or TPS sample. */
@Serializable
@SerialName("Log.Other.ResponsesObservation")
public data class StableResponsesObservation(
    public val diagnostics: TokenCountDiagnostics,
) : AgentCommit

/** A planned retry. Its attempt number and reason are observational, not replay input. */
@Serializable
@SerialName("Log.Other.Retry")
public data class StableRetry(
    public val attempt: Int,
    public val message: String,
    @SerialName("recovery_scope") public val recoveryScope: String? = null,
) : AgentCommit

@Serializable
public sealed interface ArchivedLog : AgentCommit {
    @Serializable @SerialName("Log.Other.SwitchEvidence")
    public data class SwitchEvidence(public val evidence: JsonObject) : ArchivedLog
    @Serializable @SerialName("Log.Other.LegacyToolArchive")
    public data class LegacyToolArchive(public val record: JsonObject) : ArchivedLog
    @Serializable @SerialName("Log.Other.MigrationMarker")
    public data object MigrationMarker : ArchivedLog
}

@Serializable
public sealed interface AgentLifecycleCommit : AgentCommit

@Serializable
public sealed interface Completed : AgentLifecycleCommit {
    @Serializable
    @SerialName("Completed.Success")
    public data object Success : Completed

    @Serializable
    @SerialName("Completed.Failure")
    public data class Failure(
        public val message: String? = null,
        @SerialName("abort_reason") public val abortReason: TurnAbortReason? = null,
        @SerialName("raw_stop_reason") public val rawStopReason: String? = null,
    ) : Completed {
        public val wasCancelled: Boolean get() = abortReason == TurnAbortReason.Cancelled
        public val detail: String? get() = message ?: rawStopReason
    }
}

@Serializable
public enum class ResumeReason { UserRequest, Recovery, Handoff }

@Serializable
@SerialName("Resume")
public data class Resume(public val reason: ResumeReason? = null) : AgentLifecycleCommit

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
