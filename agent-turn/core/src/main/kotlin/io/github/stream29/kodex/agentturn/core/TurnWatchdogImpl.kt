@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentturn.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlin.uuid.Uuid

private val watchdogLogger = KotlinLogging.logger {}

/**
 * Creates a pure-read [TurnWatchdog] backed by [turnStore] and pure-read [inspectAgent].
 */
public fun TurnWatchdog(
    turnStore: TurnStore,
    inspectAgent: suspend (AgentId) -> TurnAgentSnapshot?,
): TurnWatchdog = TurnWatchdogImpl(
    turnStore = turnStore,
    inspectAgent = inspectAgent,
)

private class TurnWatchdogImpl(
    private val turnStore: TurnStore,
    private val inspectAgent: suspend (AgentId) -> TurnAgentSnapshot?,
) : TurnWatchdog {
    override suspend fun reconcileExpired(limit: Int): Int {
        require(limit > 0) { "limit must be positive, got $limit." }
        val entries = turnStore.claimExpiredWatchdog(limit)
        var reconciled = 0
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val handled = try {
                reconcileExpiredEntry(entry)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                watchdogLogger.warn(e) { "Failed to reconcile expired Turn for agent=${entry.agentId.value}" }
                false
            }
            if (handled) {
                reconciled++
            }
        }
        return reconciled
    }

    private suspend fun reconcileExpiredEntry(entry: WatchdogEntry): Boolean {
        val snapshot = inspectAgent(entry.agentId)
        val hasControls = turnStore.hasPendingControls(entry.agentId)
        if (snapshot == null || (snapshot.isLegallyParked && !hasControls)) {
            val removed = turnStore.removeWatchdogIfClaimed(entry)
            if (removed) {
                watchdogLogger.info { "Watchdog removed legally parked agent=${entry.agentId.value}" }
            }
            return removed
        }

        val resume = TurnControl.Resume(
            commandId = Uuid.generateV7().toString(),
            targetEpoch = snapshot.frontier.epoch,
        )
        val enqueued = turnStore.enqueueControlIfIdle(entry.agentId, resume)
        if (!enqueued) {
            return false
        }
        watchdogLogger.info { "Watchdog enqueued Resume wakeup for agent=${entry.agentId.value}" }
        return true
    }

    override suspend fun runLoop(intervalMs: Long) {
        require(intervalMs > 0L) { "intervalMs must be positive, got $intervalMs." }
        while (currentCoroutineContext().isActive) {
            delay(intervalMs)
            try {
                reconcileExpired()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                watchdogLogger.warn(e) { "Watchdog reconcileExpired sweep failed" }
            }
        }
    }
}
