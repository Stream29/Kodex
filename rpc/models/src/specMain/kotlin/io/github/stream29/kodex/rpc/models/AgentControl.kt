package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import kotlinx.serialization.Serializable

/** Lease identity supplied to Stop; null is an explicit idle observation, never "stop current". */
@Serializable
public data class AgentControlStopRequest(
    public val expectedLeaseId: TurnLeaseId?,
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
