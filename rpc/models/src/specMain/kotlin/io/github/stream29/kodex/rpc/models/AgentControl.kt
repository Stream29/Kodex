package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** HTTP 202: admission only. Queue disappearance without evidence does not establish a result. */
@Serializable
public data class TurnControlAccepted(public val commandId: String)

public typealias AgentTurnError = io.github.stream29.kodex.agentturn.contract.AgentTurnError

/** Synchronous success: the addressed agent's completion has been committed. */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
public data class AgentCompletionReceipt(
    public val agentId: AgentId,
    public val outcome: AgentCompletionOutcome,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("completion_event_id")
    public val completionEventId: String? = null,
) {
    public constructor(agentId: AgentId) : this(agentId, AgentCompletionOutcome.Success, null)
}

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
        public val untilExclusive: Int,
        public val resume: Boolean,
    )

    @Serializable
    public data class ClearPending(
        public val commandId: String,
        public val targetEpoch: RevertClock?,
        public val includeAwaits: Boolean,
        public val resume: Boolean,
    )
}

/** Lease identity supplied to Stop; null is an explicit idle observation, never "stop current". */
@Serializable
public data class AgentControlStopRequest(
    public val expectedLeaseId: TurnLeaseId?,
)

/** Deliberately fail the caller's own active Turn; never retarget another lease. */
@Serializable
public data class AgentControlThrowRequest(
    public val expectedLeaseId: TurnLeaseId,
    public val message: String,
)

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
}
