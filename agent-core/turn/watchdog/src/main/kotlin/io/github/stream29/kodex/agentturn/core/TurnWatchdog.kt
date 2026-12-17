package io.github.stream29.kodex.agentturn.core

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier

/** Durable Agent state as seen by Watchdog recovery. */
public enum class WatchdogAgentPhase {
    /** Empty, AssistantFinal, AwaitPending, or Compacted. */
    Parked,

    /** Ordinary tools are still pending. */
    ToolPending,

    /** UserMessage, AssistantCommentary, or ToolCompleted. */
    NeedsResume,

    /** A durable Resume already describes the continuation, including a null reason. */
    Resuming,
}

/** Read-only projection and the effective durable error, if one is selected at [frontier]. */
public data class TurnAgentSnapshot(
    public val frontier: MainTrackFrontier,
    public val phase: WatchdogAgentPhase,
    public val isError: Boolean = false,
    public val stateError: StableError? = null,
)

/**
 * Background reconciler for expired Turn leases. It reads durable Agent state without writing
 * business results and uses the ordinary control queue to recover unfinished work.
 */
public interface TurnWatchdog {
    /**
     * Claims up to [limit] expired Watchdog entries. Wakes queued controls and adds a recovery
     * `Resume` for interrupted work or a `FailTurn` for an unfinished explicit Stop.
     *
     * @return Number of expired entries reconciled (removed or woken).
     */
    public suspend fun reconcileExpired(limit: Int = 64): Int

    /**
     * Periodically executes [reconcileExpired] every [intervalMs] milliseconds until cancelled.
     */
    public suspend fun runLoop(intervalMs: Long = 1_000L)
}
