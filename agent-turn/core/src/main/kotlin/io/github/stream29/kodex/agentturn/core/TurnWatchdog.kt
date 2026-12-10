package io.github.stream29.kodex.agentturn.core

import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier

/**
 * Read-only projection at [frontier]. The storage adapter supplies [isLegallyParked] for exactly
 * Empty, AssistantFinal, AwaitPending and Compacted; other states require recovery. A completed
 * child is terminal regardless of its last state. A missing Agent is represented by no snapshot.
 */
public data class TurnAgentSnapshot(
    public val frontier: MainTrackFrontier,
    public val isLegallyParked: Boolean,
    public val isCompletedChild: Boolean = false,
)

/**
 * Background reconciler for expired Turn leases. It reads durable Agent state without writing
 * business results and uses the ordinary control queue to recover unfinished work.
 */
public interface TurnWatchdog {
    /**
     * Claims up to [limit] expired Watchdog entries. Wakes queued controls and adds a recovery
     * `Resume` for interrupted work when needed. Explicit Stop does not resume the Turn.
     *
     * @return Number of expired entries reconciled (removed or woken).
     */
    public suspend fun reconcileExpired(limit: Int = 64): Int

    /**
     * Periodically executes [reconcileExpired] every [intervalMs] milliseconds until cancelled.
     */
    public suspend fun runLoop(intervalMs: Long = 1_000L)
}
