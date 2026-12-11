package io.github.stream29.kodex.agentturn.core

import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier

/** Durable Agent state as seen by Watchdog recovery. */
public enum class WatchdogAgentPhase {
    /** Empty, AssistantFinal, AwaitPending, or Compacted. */
    Parked,

    /** Ordinary tools are still pending. */
    ToolPending,

    /** UserMessage, AssistantCommentary, or ToolCompleted. */
    NeedsResume,
}

/** Read-only projection at [frontier]. A missing Agent is represented by no snapshot. */
public data class TurnAgentSnapshot(
    public val frontier: MainTrackFrontier,
    public val phase: WatchdogAgentPhase,
)

/**
 * Background reconciler for expired Turn leases. It reads durable Agent state without writing
 * business results and uses the ordinary control queue to recover unfinished work.
 */
public interface TurnWatchdog {
    /**
     * Claims up to [limit] expired Watchdog entries. Wakes queued controls and adds a recovery
     * `Resume` for interrupted work when needed. After an explicit Stop, it only wakes work
     * to clear outstanding ordinary tools, without scheduling a `Resume`.
     *
     * @return Number of expired entries reconciled (removed or woken).
     */
    public suspend fun reconcileExpired(limit: Int = 64): Int

    /**
     * Periodically executes [reconcileExpired] every [intervalMs] milliseconds until cancelled.
     */
    public suspend fun runLoop(intervalMs: Long = 1_000L)
}
