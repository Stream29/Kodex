package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.hasImmediateOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnControl

/**
 * Pure durable-state predicate returning `true` when [stateCommitIndex] is suppressed by an
 * active historical [pausedThrough] bound (`pausedThrough != null && stateCommitIndex != null &&
 * stateCommitIndex <= pausedThrough`).
 */
public fun isResumePausedAt(stateCommitIndex: Long?, pausedThrough: Long?): Boolean =
    pausedThrough != null && stateCommitIndex != null && stateCommitIndex <= pausedThrough

/**
 * Pure durable-state predicate shared by wakeup filtering, Watchdog recovery, and Cloud wakeup
 * entry checks: returns `true` when [this] justifies running or waking an Agent with an empty
 * control queue (`Resuming`, or `AwaitPending` with at least one immediate outcome).
 */
public fun AgentState.wakesWithoutControls(): Boolean =
    this == AgentState.Resuming || (this is AgentState.AwaitPending && hasImmediateOutcome)

/**
 * Pause-aware overload: suppresses waking on an older [AgentState.Resuming] entry at or before
 * [pausedThrough] while preserving immediate [AgentState.AwaitPending] deliveries.
 */
public fun AgentState.wakesWithoutControls(
    stateCommitIndex: Long?,
    pausedThrough: Long?,
): Boolean = when {
    this is AgentState.AwaitPending && hasImmediateOutcome -> true
    this == AgentState.Resuming -> !isResumePausedAt(stateCommitIndex, pausedThrough)
    else -> false
}

/**
 * Pure durable-state predicate returning `true` when [this] is [AgentState.AwaitPending]
 * containing at least one [PendingSpawnTerminalAwait], which defers current-generation
 * [TurnControl.ProgressNote] entries during control selection.
 */
public fun AgentState.awaitsSpawnTerminal(): Boolean =
    this is AgentState.AwaitPending && events.any { it is PendingSpawnTerminalAwait }

/**
 * Pure durable-state predicate for orphaned non-empty control queue checks: returns `true`
 * only for a non-immediate [AgentState.AwaitPending] with at least one
 * [PendingSpawnTerminalAwait], whose queue may remain silent while every entry is a
 * current-generation [TurnControl.ProgressNote].
 */
public fun AgentState.canDeferProgressNotesSilently(): Boolean =
    awaitsSpawnTerminal() && !wakesWithoutControls()

/**
 * Pure queue-entry predicate returning `true` only when [this] is a valid
 * [TurnControl.ProgressNote] targeting [revertClock]. Corrupted entries, stale notes,
 * and all main-track controls return `false`.
 */
public fun QueuedControlEntry.isCurrentProgressNote(revertClock: RevertClock): Boolean =
    this is QueuedControlEntry.Valid &&
        control is TurnControl.ProgressNote &&
        control.targetRevertClock == revertClock

/**
 * Pure queue-entry predicate returning `true` only when [this] is a valid
 * [TurnControl.ProgressNote] targeting a generation other than [revertClock].
 */
public fun QueuedControlEntry.isStaleProgressNote(revertClock: RevertClock): Boolean =
    this is QueuedControlEntry.Valid &&
        control is TurnControl.ProgressNote &&
        control.targetRevertClock != revertClock
