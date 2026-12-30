package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionFollowup
import io.github.stream29.kodex.agentstorage.contract.ResumeIntent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** HTTP 202: admission only. Queue disappearance without evidence does not establish a result. */
@Serializable
public data class TurnControlAccepted(public val commandId: String)

public typealias AgentTurnError = io.github.stream29.kodex.agentturn.contract.AgentTurnError

/**
 * The caller supplies one stable command ID per intent from admission through reconciliation.
 * The same agent and ID with the same operation and semantic payload returns the same admission
 * without re-execution; reuse with a different payload conflicts. Invocation fencing is separate
 * from deduplication. A null target revert clock explicitly means no timeline precondition.
 */
public object TurnControlRequests {
    @Serializable
    public data class Submit(
        public val commandId: String,
        public val content: List<ContentItem>,
        public val targetRevertClock: RevertClock? = null,
        public val expectedInvocationId: String? = null,
    )

    @Serializable
    public data class AtRevertClock(public val commandId: String, public val targetRevertClock: RevertClock?)

    /**
     * [resume] carries three-valued execution intent: omitted/`null` preserves current execution
     * intent at the execution head, `true` explicitly resumes when legally supported, and `false`
     * explicitly parks after settlement. Existing callers continue sending explicit Booleans until
     * U6/U7/U10 enable preserve-intent semantics.
     */
    @Serializable
    public data class Compact(
        public val commandId: String,
        public val targetRevertClock: RevertClock?,
        public val resume: Boolean? = null,
    )

    /**
     * [resume] carries three-valued execution intent: omitted/`null` preserves current execution
     * intent at the execution head, `true` explicitly resumes when legally supported, and `false`
     * explicitly parks after settlement. Existing callers continue sending explicit Booleans until
     * U6/U7/U10 enable preserve-intent semantics.
     */
    @Serializable
    public data class SwitchLlm(
        public val commandId: String,
        public val targetRevertClock: RevertClock?,
        public val intent: ExecutionConfigurationIntent,
        public val resume: Boolean? = null,
    )

    @Serializable
    public data class RevertTo(
        public val commandId: String,
        public val targetRevertClock: RevertClock,
        /** First commit index excluded from the resulting history. */
        public val untilExclusive: Long,
        public val resume: Boolean,
    )
}

/**
 * Target identity supplied to Stop:
 * - Active turn: `expectedLeaseId != null`, `revertClock == null`, `pendingSnapshotIndex == null`
 * - Parked AwaitPending: `expectedLeaseId == null`, `revertClock != null`, `pendingSnapshotIndex > 0L`
 * - Legacy idle observation: all fields `null` (never auto-converted to parked Stop)
 */
@Serializable
public data class AgentControlStopRequest(
    public val expectedLeaseId: TurnLeaseId? = null,
    public val revertClock: RevertClock? = null,
    public val pendingSnapshotIndex: Long? = null,
) {
    init {
        require((revertClock == null) == (pendingSnapshotIndex == null)) {
            "Parked Stop target requires both revertClock and pendingSnapshotIndex."
        }
        require(expectedLeaseId == null || revertClock == null) {
            "Stop request cannot specify both expectedLeaseId and parked target (revertClock, pendingSnapshotIndex)."
        }
        if (pendingSnapshotIndex != null) {
            require(pendingSnapshotIndex > 0L) {
                "pendingSnapshotIndex must be positive: $pendingSnapshotIndex."
            }
        }
    }
}

/** Current execution lease exposed to clients so Stop can be fenced to the observed turn. */
@Serializable
public data class AgentControlLease(
    public val leaseId: TurnLeaseId,
    public val cancelling: Boolean = false,
)

/** RPC/HTTP wire form of TurnStore.stop's result. */
@Serializable
public enum class AgentControlStopResult {
    Requested,
    AlreadyRequested,
    NoActiveLease,
    LeaseChanged,
    SettledParked,
    TargetChanged,
    NoActiveWork,
}

/** Read-only query for the durable outcome of a `switchLlm` command under one timeline generation. */
@Serializable
public data class SwitchResultQuery(
    public val commandId: String,
    public val revertClock: RevertClock,
)

/** Outcome classification returned by the read-only `switchLlm` result query (`A70`). */
@Serializable
public enum class SwitchResultStatus {
    Unknown,
    Applied,
    Unchanged,
    Rejected,
}

/** Public wire projection of a `switchLlm` outcome without internal diagnostic evidence. */
@Serializable
public data class SwitchResult(
    public val commandId: String,
    public val revertClock: RevertClock,
    public val status: SwitchResultStatus,
    public val settingsIndex: Long? = null,
    public val settings: KodexAgentSettings? = null,
    public val compacted: Boolean = false,
    public val blocked: Boolean = false,
    public val rejectionCode: String? = null,
)

/** Read-only query for the exact outcome of a manual `compact` command. */
@Serializable
public data class CompactResultQuery(
    public val commandId: String,
    public val targetRevertClock: RevertClock? = null,
)

/** Outcome classification returned by the read-only manual `compact` result query (`A71`). */
@Serializable
public enum class CompactResultStatus {
    Unknown,
    Queued,
    Compacted,
    Unchanged,
    Superseded,
    Rejected,
}

/** Public wire projection of a manual `compact` command outcome bound to its original command ID. */
@Serializable
public data class CompactResult(
    public val commandId: String,
    public val targetRevertClock: RevertClock? = null,
    public val observedRevertClock: RevertClock,
    public val status: CompactResultStatus,
    public val executedRevertClock: RevertClock? = null,
    public val resumeIntent: ResumeIntent? = null,
    public val executionFollowup: ManualCompactionFollowup? = null,
    public val checkpointIndex: Long? = null,
    public val reason: String? = null,
    public val createdAt: Instant? = null,
)
