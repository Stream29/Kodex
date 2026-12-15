package io.github.stream29.kodex.agentturn.core

import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.TurnClock

/** Durable Agent state as seen by Watchdog recovery. */
public enum class WatchdogAgentPhase {
    /** Empty, AssistantFinal, AwaitPending, or Compacted. */
    Parked,

    /** Ordinary tools are still pending. */
    ToolPending,

    /** UserMessage, AssistantCommentary, or ToolCompleted. */
    NeedsResume,
}

/** Read-only projection at [frontier] plus optional PG-sealed turn clock matched by lease ID. */
public data class TurnAgentSnapshot(
    public val frontier: MainTrackFrontier,
    public val phase: WatchdogAgentPhase,
    public val isError: Boolean = false,
    public val lastErrorTurnClock: TurnClock? = null,
    public val sealedTurnClock: TurnClock? = null,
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
