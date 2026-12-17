package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Redis runtime state, distinct from the persisted AgentState projection. */
@Serializable
public sealed interface TurnState {
    @Serializable
    @SerialName("not_active")
    public data object NotActive : TurnState

    @Serializable
    @SerialName("active")
    public data class Active(
        public val leaseId: TurnLeaseId,
        /** Null only before the lease is bound to the durable clock allocated by beginTurn. */
        public val turnClock: TurnClock? = null,
        public val phase: TurnPhase = TurnPhase.Running,
        public val promptSeq: Long = 0L,
    ) : TurnState {
        init {
            require(promptSeq >= 0L && (turnClock != null || promptSeq == 0L)) {
                "TurnState.Active promptSeq must be non-negative and zero while turnClock is unbound."
            }
            require(turnClock != null || phase == TurnPhase.Running || phase is TurnPhase.Cancelling)
            if (phase is TurnPhase.RequestLlm && phase.stream != null) {
                require(phase.stream.turnClock == turnClock)
            }
        }
    }
}

@Serializable
public sealed interface TurnPhase {
    @Serializable
    @SerialName("running")
    public data object Running : TurnPhase

    @Serializable
    @SerialName("request_llm")
    public data class RequestLlm(public val stream: TurnStream? = null) : TurnPhase

    @Serializable
    @SerialName("execute_tool")
    public data object ExecuteTool : TurnPhase

    @Serializable
    @SerialName("compacting")
    public data object Compacting : TurnPhase

    @Serializable
    @SerialName("cancelling")
    public data class Cancelling(public val reason: TurnStopReason = TurnStopReason.Cancelled) : TurnPhase
}

/** The live owner and its replacement use the same durable settlement identity. */
public fun TurnLeaseId.stopSettlementId(): String = "stop-recovery:$value"

/** Failure text recorded on the timeline for an accepted Stop or explicit failure. */
public fun TurnStopReason.settlementMessage(): String = when (this) {
    TurnStopReason.Cancelled -> "Turn cancelled."
    is TurnStopReason.Failed -> message
}

/**
 * Pre-release phase observed atomically by [TurnStore.releaseAndWake] before releasing the lease.
 */
public enum class TurnReleasePhase {
    Active,
    Cancelling,
}

/**
 * The one active display stream, identified by `(revertClock, turnClock, flowId)`.
 * Offsets belong to the ordered content stream, not to this state. Each new stream (including
 * regeneration at the same frontier) gets a fresh [flowId]; late fragments cannot enter it.
 * [mainTrackIndex] is the anchor at publication, not a requirement that the storage CAS frontier
 * remain equal. Revert, losing the lease, leaving the phase, or a write on a stream-invalidating
 * track retires it. An AskUser or observation-only write never does, even though an observation
 * can advance the write CAS frontier and both tracks can advance the raw TimelineHead.
 */
@Serializable
public data class TurnStream(
    public val revertClock: RevertClock,
    public val turnClock: TurnClock,
    public val flowId: String,
    public val mainTrackIndex: MainTrackCommitIndex,
) {
    init {
        require(flowId.isNotBlank())
    }
}
