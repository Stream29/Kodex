package io.github.stream29.kodex.agentturn.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public sealed interface ControlAdmission {
    @Serializable
    @SerialName("accepted")
    public data object Accepted : ControlAdmission

    @Serializable
    @SerialName("already_settled")
    public data class AlreadySettled(public val result: ControlResult) : ControlAdmission

    @Serializable
    @SerialName("payload_conflict")
    public data object PayloadConflict : ControlAdmission
}

@Serializable
public sealed interface ControlResult {
    @Serializable
    @SerialName("applied")
    public data class Applied(
        public val epoch: Long,
        public val commitIndex: Int,
        public val executionCompacted: Boolean? = null,
    ) : ControlResult

    @Serializable
    @SerialName("rejected")
    public data class Rejected(
        public val reason: ControlRejection,
        public val detail: String? = null,
        /** Stable, non-sensitive failure category for operation-specific compatibility adapters. */
        public val failureCode: String? = null,
    ) : ControlResult

    @Serializable
    @SerialName("cancelled")
    public data object Cancelled : ControlResult

    @Serializable
    @SerialName("outcome_unknown")
    public data class OutcomeUnknown(public val detail: String? = null) : ControlResult
}

@Serializable
public enum class ControlRejection {
    StaleEpoch,
    InvalidPayload,
    Unsupported,
    PreconditionFailed,
    ExecutionFailed,
}

/** Clear Pending committed at least one interruption before a later interruption failed. */
public const val PendingClearPartiallyCommittedCode: String = "PENDING_CLEAR_PARTIALLY_COMMITTED"

/** Queue projection. Stop-scoped commands awaiting durable settlement are listed separately in TurnStore. */
@Serializable
public data class ControlQueueSnapshot(public val commands: List<TurnControl>)

@Serializable
public enum class StopResult {
    Requested,
    AlreadyRequested,
    NoActiveLease,
    LeaseChanged,
}

public enum class StopInputPolicy {
    Preserve,
    CancelQueuedUserInputs,
}

public enum class TurnReleaseResult {
    Released,
    ReleasedAndWoken,
    PendingWork,
}
