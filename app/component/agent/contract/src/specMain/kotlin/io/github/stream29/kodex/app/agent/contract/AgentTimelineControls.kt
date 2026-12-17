package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Borrowed observations for one exact Agent. All three snapshots must be initialized before admission. */
public interface AgentTurnObservations {
    public val head: StateFlow<TimelineHead>
    public val turnState: StateFlow<TurnState>
    public val controls: StateFlow<ControlsSnapshot>
    /** Agent-filtered view of the shared live feed. An absent rejection never confirms success. */
    public val turnErrors: Flow<TurnError>
}

public class AgentTimelineControlRejected(public val error: TurnError) :
    IllegalStateException("${error.kind} (${error.code}), command ${error.commandId}: ${error.message}")

public class AgentTimelineControlOutcomeUnknown(public val commandId: String) :
    IllegalStateException("The outcome of command $commandId is unknown.")

/** One tracker per Agent binding. The binding owns its lifetime and never replays a write on recovery. */
public interface AgentTimelineControls {
    public val inProgress: StateFlow<Boolean>

    /**
     * Returns only on observed effect, so Revert and edit may restore its captured draft afterwards.
     * Throws [AgentTimelineControlRejected] or [AgentTimelineControlOutcomeUnknown] on a non-successful
     * settlement. The visible history independently invalidates on the shared Head stream.
     */
    public suspend fun revert(untilExclusive: Int, expectedEpoch: RevertClock, resume: Boolean): Unit

    /** Duplicate input while another timeline command is in progress is ignored. */
    public suspend fun clearPending(includeAwaits: Boolean, resume: Boolean): Unit

    /** Duplicate input while another timeline command is in progress is ignored. */
    public suspend fun compact(resume: Boolean): Unit
}

/**
 * Reconciles one action at a time. The caller may stop waiting without cancelling the
 * Agent-owned operation; closing [owner] cancels observation, never the admitted backend work.
 * [submit] must send the original command ID and epoch. [publishedCore] supplies the
 * durable evidence for Compact and ClearPending independently of the live head stream.
 */
public expect fun createAgentTimelineControls(
    owner: CoroutineScope,
    observations: AgentTurnObservations,
    publishedCore: StateFlow<AgentSnapshotResult?>,
    submit: suspend (TurnControl) -> TurnControlAccepted,
): AgentTimelineControls
