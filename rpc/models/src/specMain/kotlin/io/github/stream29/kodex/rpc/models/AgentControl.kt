package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.serialization.Serializable

/** HTTP 202: admission only. Queue disappearance without evidence does not establish a result. */
@Serializable
public data class TurnControlAccepted(public val commandId: String)

public typealias AgentTurnError = io.github.stream29.kodex.agentturn.contract.AgentTurnError

/**
 * The caller supplies one stable command ID per intent from admission through reconciliation.
 * The same agent and ID with the same operation and semantic payload returns the same admission
 * without re-execution; reuse with a different payload conflicts. Invocation fencing is separate
 * from deduplication. A null target epoch explicitly means no timeline precondition.
 */
public object TurnControlRequests {
    @Serializable
    public data class Submit(
        public val commandId: String,
        public val content: List<ContentItem>,
        public val targetEpoch: RevertClock? = null,
        public val expectedInvocationId: String? = null,
    )

    @Serializable
    public data class AtEpoch(public val commandId: String, public val targetEpoch: RevertClock?)

    @Serializable
    public data class Compact(
        public val commandId: String,
        public val targetEpoch: RevertClock?,
        public val resume: Boolean,
    )

    @Serializable
    public data class SwitchLlm(
        public val commandId: String,
        public val targetEpoch: RevertClock?,
        public val intent: ExecutionConfigurationIntent,
        public val resume: Boolean,
    )

    @Serializable
    public data class RevertTo(
        public val commandId: String,
        public val targetEpoch: RevertClock,
        /** First commit index excluded from the resulting history. */
        public val untilExclusive: Long,
        public val resume: Boolean,
    )
}

/**
 * Target identity supplied to Stop:
 * - Active turn: `expectedLeaseId != null`, `epoch == null`, `pendingSnapshotIndex == null`
 * - Parked AwaitPending: `expectedLeaseId == null`, `epoch != null`, `pendingSnapshotIndex > 0L`
 * - Legacy idle observation: all fields `null` (never auto-converted to parked Stop)
 */
@Serializable
public data class AgentControlStopRequest(
    public val expectedLeaseId: TurnLeaseId? = null,
    public val epoch: RevertClock? = null,
    public val pendingSnapshotIndex: Long? = null,
) {
    init {
        require((epoch == null) == (pendingSnapshotIndex == null)) {
            "Parked Stop target requires both epoch and pendingSnapshotIndex."
        }
        require(expectedLeaseId == null || epoch == null) {
            "Stop request cannot specify both expectedLeaseId and parked target (epoch, pendingSnapshotIndex)."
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
