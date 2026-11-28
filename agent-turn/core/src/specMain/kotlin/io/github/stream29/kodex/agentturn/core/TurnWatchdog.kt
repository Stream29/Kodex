package io.github.stream29.kodex.agentturn.core

import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.utils.mq.MqBroker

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
 * Background reconciler for expired Turn leases and undelivered answered `ask_user` events.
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
     * Sweeps up to [limit] persisted answered `ask_user` entries that have not yet been committed as
     * `StableAskUserEvent`, idempotently re-enqueuing missing steers and publishing MQ wakeups.
     *
     * @return Number of missing `StableAskUserEvent` entries newly enqueued.
     */
    public suspend fun reconcileUndeliveredAskUser(limit: Int = 64): Int

    /**
     * Periodically executes [reconcileExpired] and [reconcileUndeliveredAskUser] every [intervalMs]
     * milliseconds until cancelled.
     */
    public suspend fun runLoop(intervalMs: Long = 1_000L)
}

/**
 * Creates a [TurnWatchdog] backed by [turnStore], optional global wakeup [mq],
 * [sessionRepository], and pure-read [inspectAgent].
 */
public expect fun TurnWatchdog(
    turnStore: TurnStore,
    mq: MqBroker?,
    sessionRepository: KodexSessionRepository,
    inspectAgent: suspend (AgentId) -> TurnAgentSnapshot?,
): TurnWatchdog
