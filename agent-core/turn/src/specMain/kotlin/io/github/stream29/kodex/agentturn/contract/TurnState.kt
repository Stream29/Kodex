package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * Private lower bound for the bound work of one lease, excluded from A51 via [Transient] and
 * persisted only by the turn store. [revertClock] (E) and [mainTrackIndex] (I) are immutable once
 * bound; [revertedHeadIndex] (J) stores the retained tail of generation `E + 1` before a revert.
 */
public data class TurnWorkBoundary(
    public val revertClock: RevertClock,
    public val mainTrackIndex: MainTrackCommitIndex,
    public val revertedHeadIndex: Long? = null,
) {
    init {
        require(mainTrackIndex >= 0L) { "mainTrackIndex must be non-negative, got $mainTrackIndex." }
        require(revertedHeadIndex == null || revertedHeadIndex >= 0L) {
            "revertedHeadIndex must be non-negative, got $revertedHeadIndex."
        }
    }
}

/**
 * Shared CAS validation for [TurnStore.transitionTurnState] across all store implementations.
 * Lease identity cannot change, cancellation is reserved for [TurnStore.signalCancel]. An unchanged
 * manual cancellation may only reserve a positive clock for settlement, without drain or work bounds. `turnClock`
 * binds at most once, and once [TurnState.Active.workBoundary] is bound its `(E, I)` cannot be
 * modified or cleared (only `J` may be updated).
 */
public fun canTransitionTurnState(expected: TurnState.Active, next: TurnState.Active): Boolean {
    if (expected.leaseId != next.leaseId) return false
    if (expected.phase is TurnPhase.Cancelling || next.phase is TurnPhase.Cancelling) {
        return expected.phase == TurnPhase.Cancelling(TurnStopReason.Cancelled) &&
            expected.turnClock == null && next.turnClock != null && next.turnClock.value > 0L &&
            expected.geminiDrainFrontier == null && expected.workBoundary == null &&
            next == expected.copy(turnClock = next.turnClock)
    }
    if (expected.turnClock != null && expected.turnClock != next.turnClock) return false
    if (next.workBoundary != null && next.turnClock == null) return false
    val priorBoundary = expected.workBoundary
    if (priorBoundary != null) {
        val nextBoundary = next.workBoundary ?: return false
        if (nextBoundary.revertClock != priorBoundary.revertClock ||
            nextBoundary.mainTrackIndex != priorBoundary.mainTrackIndex
        ) return false
    }
    return true
}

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
        /** Proposed before beginTurn and inherited on cancellation takeover. A proposal alone does not prove issuance. */
        public val turnClock: TurnClock? = null,
        public val phase: TurnPhase = TurnPhase.Running,
        /** Unbound lease only. Survives exact ACK so recovery need not infer its cause from the remaining queue. */
        public val geminiDrainFrontier: MainTrackFrontier? = null,
        /** Private work boundary (E, I, optional J), omitted from A51 and persisted in the turn store. */
        @Transient
        public val workBoundary: TurnWorkBoundary? = null,
    ) : TurnState {
        init {
            require(turnClock != null || phase == TurnPhase.Running || phase is TurnPhase.Cancelling)
            require(turnClock != null || workBoundary == null) {
                "workBoundary requires a bound turnClock."
            }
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
        require(flowId.isNotBlank() && mainTrackIndex >= 0L)
    }
}
