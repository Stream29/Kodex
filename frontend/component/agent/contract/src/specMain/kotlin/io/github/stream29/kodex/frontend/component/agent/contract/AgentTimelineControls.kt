package io.github.stream29.kodex.frontend.component.agent.contract

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.CompactResult
import io.github.stream29.kodex.rpc.models.CompactResultQuery
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Synchronization round bound to a live [AgentTurnObservations] source. */
public interface AgentObservationRound {
    /** Completes normally when this observation round fails or closes; never completes for a later round. */
    public val lost: Deferred<*>

    /**
     * Verifies immediately before admission that this round is still the active synchronization round.
     *
     * @throws IllegalStateException if the observation round has changed or is no longer synchronized.
     */
    public fun ensureCurrent(): Unit
}

/** Borrowed observations for one exact Agent. All three snapshots must be initialized before admission. */
public interface AgentTurnObservations {
    public val head: StateFlow<TimelineHead>
    public val turnState: StateFlow<TurnState>
    public val controls: StateFlow<ControlsSnapshot>
    /** Agent-filtered view of the shared live feed. An absent rejection never confirms success. */
    public val turnErrors: Flow<TurnError>

    /**
     * Captures the current synchronization round, or returns `null` when this observation source
     * does not track reconnectable synchronization rounds.
     *
     * @throws IllegalStateException if a round-tracked source is not currently synchronized.
     */
    public fun captureObservationRound(): AgentObservationRound? = null
}

public class AgentTimelineControlRejected(public val error: TurnError) :
    IllegalStateException("${error.kind} (${error.code}), command ${error.commandId}: ${error.message}")

public class AgentTimelineControlOutcomeUnknown(public val commandId: String) :
    IllegalStateException("The outcome of command $commandId is unknown.")

public data class AgentCommandObservation(
    public val before: TimelineHead,
    public val head: TimelineHead,
    public val turnState: TurnState,
    public val publishedCore: AgentSnapshotResult?,
    public val leftQueue: Boolean,
)

public sealed interface AgentCommandSettlement<out T> {
    public data object Pending : AgentCommandSettlement<Nothing>
    public data class Settled<out T>(public val value: T) : AgentCommandSettlement<T>
    public data object Unknown : AgentCommandSettlement<Nothing>
}

/**
 * Admits one asynchronous turn control command and observes its settlement against live
 * [observations], [publishedCore], and an optional [extraObservation] state flow.
 *
 * Subscriptions to [AgentTurnObservations.turnErrors] and baseline capture happen before [admit]
 * runs. Admission acceptance, queue version changes, and absence of errors never confirm success
 * on their own.
 *
 * @throws IllegalStateException if the observation source is not synchronized, changes rounds
 * before admission, or [admit] returns a mismatched command ID.
 * @throws AgentTimelineControlRejected if a matching [TurnError] is observed for the admitted command.
 * @throws AgentTimelineControlOutcomeUnknown if the captured observation round is lost, [evaluate]
 * reports [AgentCommandSettlement.Unknown], or the command leaves the queue and remains idle for
 * the settlement grace period without an observed effect.
 */
public expect suspend fun <T> observeAgentCommand(
    observations: AgentTurnObservations,
    publishedCore: StateFlow<AgentSnapshotResult?>,
    admit: suspend (commandId: String, before: TimelineHead) -> TurnControlAccepted,
    extraObservation: StateFlow<*>? = null,
    evaluate: suspend (AgentCommandObservation) -> AgentCommandSettlement<T>,
): T

/** One tracker per Agent binding. The binding owns its lifetime and never replays a write on recovery. */
public interface AgentTimelineControls {
    public val inProgress: StateFlow<Boolean>

    /**
     * Returns only on observed effect, so Revert and edit may restore its captured draft afterwards.
     * Throws [AgentTimelineControlRejected] or [AgentTimelineControlOutcomeUnknown] on a non-successful
     * settlement. The visible history independently invalidates on the shared Head stream.
     */
    public suspend fun revert(untilExclusive: Long, expectedRevertClock: RevertClock, resume: Boolean): Unit


    /**
     * Duplicate input while another timeline command is in progress is ignored and returns `null`.
     * Otherwise binds the original command ID and click-time `revertClock` and reconciles the exact
     * outcome (`Compacted`, `Unchanged`, `Superseded`, or `Rejected`) via [queryCompactResult].
     * Throws [AgentTimelineControlRejected] on live rejection or [AgentTimelineControlOutcomeUnknown]
     * if observation ends without authoritative settlement.
     */
    public suspend fun compact(resume: Boolean?): CompactResult?
}

/**
 * Reconciles one action at a time. The caller may stop waiting without cancelling the
 * Agent-owned operation; closing [owner] cancels observation, never the admitted backend work.
 * [submit] must send the original command ID and revert clock. [queryCompactResult] provides the
 * authoritative receipt lookup for manual Compact independently of queue removal or head updates.
 */
public expect fun createAgentTimelineControls(
    owner: CoroutineScope,
    observations: AgentTurnObservations,
    publishedCore: StateFlow<AgentSnapshotResult?>,
    submit: suspend (TurnControl) -> TurnControlAccepted,
    queryCompactResult: suspend (CompactResultQuery) -> CompactResult,
): AgentTimelineControls
