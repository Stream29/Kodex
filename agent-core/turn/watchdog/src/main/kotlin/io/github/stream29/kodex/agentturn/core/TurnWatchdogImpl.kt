@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentturn.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.contract.settlementMessage
import io.github.stream29.kodex.agentturn.contract.stopSettlementId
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
 * [inspectEntry] receives the complete [WatchdogEntry] so durable storage can close the matching
 * issued Turn and inspect its resulting frontier before the queue is handed to a new owner.
 *
 * [onExpiredTurnEvicted] is a post-cleanup notification for a disarmed claim that held a durable
 * turn clock. It only receives the evicted lease's own clock, never an unrelated Turn's clock.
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
            val expiredClock = expiredTurn?.turnClock
            val cancelling = expiredTurn?.phase as? TurnPhase.Cancelling
            // An already committed Resume is itself the work, even after its queue item was ACKed.
            val wakeContinuation = cancelling == null && snapshot.phase == WatchdogAgentPhase.Resuming
            val recovery: TurnControl? = if (expiredTurn == null) {
                null
            } else if (expiredClock != null && expiredClock.value < snapshot.frontier.turnClock.value) {
                // A superseded lease cannot settle or recover a newer Turn.
                null
            } else if (cancelling != null) {
                val settlementId = expiredTurn.leaseId.stopSettlementId()
                val error = snapshot.stateError
                val stopSettled = expiredClock != null && snapshot.isError && error != null &&
                    error.stopCommandId == settlementId && error.turnClock == expiredClock.value &&
                    error.revertClock == snapshot.frontier.revertClock.value
                if (stopSettled) {
                    null
                } else {
                    // If Stop won before PG issued the clock, the replacement records it in its own Turn.
                    TurnControl.FailTurn(
                        commandId = settlementId,
                        targetEpoch = snapshot.frontier.revertClock,
                        message = cancelling.reason.settlementMessage(),
                        reason = cancelling.reason,
                    )
                }
            } else if (expiredClock != snapshot.frontier.turnClock || snapshot.isError ||
                snapshot.phase == WatchdogAgentPhase.Parked || wakeContinuation
            ) {
                null
            } else {
                snapshot.recoveryResume()
            }
            if (turnStore.wakeWatchdogWorkIfClaimed(entry, recovery, wakeEvenIfIdle = wakeContinuation)) {
                watchdogLogger.info { "Watchdog woke work for agent=${entry.agentId.value}" }
                return true
            }
            if (recovery != null || wakeContinuation) return false
            turnStore.removeWatchdogIfClaimed(entry)
        }
        if (removed) {
            val evictedClock = entry.expiredTurn?.turnClock?.takeIf { it == snapshot?.frontier?.turnClock }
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
