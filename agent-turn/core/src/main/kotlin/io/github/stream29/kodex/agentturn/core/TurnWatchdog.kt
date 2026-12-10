package io.github.stream29.kodex.agentturn.core

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier

/**
 * Pure-read durable snapshot of an Agent's frontier, pending tool state, and child completion.
 */
public data class TurnAgentSnapshot(
    public val frontier: StorageFrontier,
    public val hasNonAwaitPending: Boolean,
    public val hasOnlyAwaitPending: Boolean,
    public val isLegallyParked: Boolean,
    public val pendingCalls: List<PendingToolCall>,
    public val isCompletedChild: Boolean = false,
)

/**
 * Pure-read background reconciler for expired Turn leases.
 */
public interface TurnWatchdog {
    /**
     * Claims up to [limit] expired Watchdog entries. Wakes queued controls and Stop settlements
     * without adding a command; only interrupted durable inference needs a `Resume` marker.
     *
     * @return Number of expired entries reconciled (removed or woken).
     */
    public suspend fun reconcileExpired(limit: Int = 64): Int

    /**
     * Periodically executes [reconcileExpired] every [intervalMs] milliseconds until cancelled.
     */
    public suspend fun runLoop(intervalMs: Long = 1_000L)
}
