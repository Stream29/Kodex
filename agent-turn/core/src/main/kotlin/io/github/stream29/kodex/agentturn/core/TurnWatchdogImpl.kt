@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentturn.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnPhase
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
 * Creates a [TurnWatchdog] backed by [turnStore] and [inspectEntry].
 *
 * [inspectEntry] receives the complete [WatchdogEntry] so PG-backed callers can atomically
 * execute `stopIfLeaseMatches(agentId, expiredTurn.leaseId)` and read the resulting frontier
 * snapshot in one transaction.
 *
 * [onExpiredTurnEvicted] is a post-cleanup notification for a disarmed claim that held a durable
 * turn clock. It receives the evicted lease's clock (falling back to [TurnAgentSnapshot.sealedTurnClock]
 * when PG bound a turn before Redis recorded it), never an unrelated newer turn clock.
 */
public fun TurnWatchdog(
    turnStore: TurnStore,
    onExpiredTurnEvicted: suspend (AgentId, TurnClock) -> Unit = { _, _ -> },
    inspectEntry: suspend (WatchdogEntry) -> TurnAgentSnapshot?,
): TurnWatchdog = TurnWatchdogImpl(
    turnStore = turnStore,
    onExpiredTurnEvicted = onExpiredTurnEvicted,
    inspectEntry = inspectEntry,
)

private class TurnWatchdogImpl(
    private val turnStore: TurnStore,
    private val onExpiredTurnEvicted: suspend (AgentId, TurnClock) -> Unit,
    private val inspectEntry: suspend (WatchdogEntry) -> TurnAgentSnapshot?,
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
        // Claiming evicts the expired lease and publishes NotActive. Later effects are fenced
        // by the same claim; PG pre-sealing runs before deciding Stop/recovery disposition.
        val snapshot = inspectEntry(entry)
        val removed = if (snapshot == null) {
            turnStore.discardWatchdogWorkIfClaimed(entry)
        } else {
            val expiredTurn = entry.expiredTurn
            val matchedTurnClock = expiredTurn?.turnClock ?: snapshot.sealedTurnClock
            val cancelling = expiredTurn?.phase == TurnPhase.Cancelling
            val recovery: TurnControl? = if (expiredTurn == null) {
                null
            } else if (matchedTurnClock == null || matchedTurnClock != snapshot.frontier.turnClock) {
                // An unissued or superseded lease cannot settle or recover a different turn.
                null
            } else if (cancelling) {
                val stopSettled = snapshot.lastErrorTurnClock == matchedTurnClock
                if (stopSettled) {
                    null
                } else {
                    TurnControl.FailTurn(
                        commandId = "stop-recovery:${expiredTurn.leaseId.value}",
                        targetEpoch = snapshot.frontier.revertClock,
                        message = "Turn cancelled.",
                    )
                }
            } else if (snapshot.isError || snapshot.phase == WatchdogAgentPhase.Parked) {
                null
            } else {
                snapshot.recoveryResume()
            }
            if (turnStore.wakeWatchdogWorkIfClaimed(entry, recovery)) {
                watchdogLogger.info { "Watchdog woke work for agent=${entry.agentId.value}" }
                return true
            }
            if (recovery != null) return false
            turnStore.removeWatchdogIfClaimed(entry)
        }
        if (removed) {
            val evictedClock = entry.expiredTurn?.turnClock ?: snapshot?.sealedTurnClock
            evictedClock?.let { turnClock ->
                try {
                    onExpiredTurnEvicted(entry.agentId, turnClock)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    watchdogLogger.warn(e) {
                        "Failed to notify expiry of turn=${turnClock.value} for agent=${entry.agentId.value}"
                    }
                }
            }
            watchdogLogger.info { "Watchdog removed idle agent=${entry.agentId.value}" }
        }
        return removed
    }

    private fun TurnAgentSnapshot.recoveryResume(): TurnControl.Resume = TurnControl.Resume(
        commandId = Uuid.generateV7().toString(),
        targetEpoch = frontier.revertClock,
        interruptedAtIndex = frontier.mainTrackIndex,
        reason = ResumeReason.RecoveryAfterDisconnect,
    )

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
