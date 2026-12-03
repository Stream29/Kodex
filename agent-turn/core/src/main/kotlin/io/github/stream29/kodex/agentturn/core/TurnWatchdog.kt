package io.github.stream29.kodex.agentturn.core

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier

/**
 * Pure-read durable snapshot of an Agent's current frontier and pending tool state.
 */
public data class TurnAgentSnapshot(
    public val frontier: StorageFrontier,
    public val hasNonAwaitPending: Boolean,
    public val hasOnlyAwaitPending: Boolean,
    public val isLegallyParked: Boolean,
    public val pendingCalls: List<PendingToolCall>,
)

/**
 * Pure-read background reconciler for expired Turn leases.
 */
public interface TurnWatchdog {
    /**
     * Claims up to [limit] expired Watchdog lease entries, removes legally parked idle Agents
     * conditionally, and enqueues idle `Resume` wakeups for Agents that died mid-run.
     *
     * @return Number of expired entries reconciled (removed or enqueued for recovery).
     */
    public suspend fun reconcileExpired(limit: Int = 64): Int

    /**
     * Periodically executes [reconcileExpired] every [intervalMs] milliseconds until cancelled.
     */
    public suspend fun runLoop(intervalMs: Long = 1_000L)
}
