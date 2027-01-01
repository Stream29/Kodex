@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentturn.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.contract.isParkedStopLease
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

private val watchdogLogger = KotlinLogging.logger {}

/**
 * Creates a [TurnWatchdog] backed by [turnStore] and [inspectEntry].
 *
 * [inspectEntry] receives the complete [WatchdogEntry] so durable storage can close the matching
 * issued Turn and inspect its resulting frontier before the queue is handed to a new owner.
 */
public fun TurnWatchdog(
    turnStore: TurnStore,
    activeOwner: suspend (AgentId) -> UserContext?,
    inspectEntry: suspend (WatchdogEntry) -> TurnAgentSnapshot?,
    onStorageHandoff: () -> Unit = {},
): TurnWatchdog = TurnWatchdogImpl(
    turnStore = turnStore,
    activeOwner = activeOwner,
    inspectEntry = inspectEntry,
    onStorageHandoff = onStorageHandoff,
)

private class TurnWatchdogImpl(
    private val turnStore: TurnStore,
    private val activeOwner: suspend (AgentId) -> UserContext?,
    private val inspectEntry: suspend (WatchdogEntry) -> TurnAgentSnapshot?,
    private val onStorageHandoff: () -> Unit,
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
            } catch (handoff: StorageHandoff) {
                runCatching { onStorageHandoff() }
                throw handoff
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
        val owner = activeOwner(entry.agentId) ?: return turnStore.discardWatchdogWorkIfClaimed(entry)
        return withContext(userContextElement(owner)) {
            val snapshot = inspectEntry(entry)
            if (snapshot != null && activeOwner(entry.agentId) == null) {
                return@withContext turnStore.discardWatchdogWorkIfClaimed(entry)
            }
            reconcileSnapshot(entry, snapshot)
        }
    }

    private suspend fun reconcileSnapshot(entry: WatchdogEntry, snapshot: TurnAgentSnapshot?): Boolean {
        val removed = if (snapshot == null) {
            turnStore.discardWatchdogWorkIfClaimed(entry)
        } else {
            val expired = entry.expiredTurn
            val parkedStop = expired?.leaseId?.isParkedStopLease() == true
            val cancelling = expired?.phase is TurnPhase.Cancelling
            val immediateAwait = snapshot.phase == WatchdogAgentPhase.AwaitPendingImmediate
            val resumingHandoff = !parkedStop && !snapshot.paused && snapshot.phase == WatchdogAgentPhase.Resuming
            val wakeContinuation = cancelling || resumingHandoff
            val recovery = if (expired != null && !parkedStop &&
                !wakeContinuation && !snapshot.isError && !snapshot.paused &&
                (expired.turnClock == null || expired.turnClock == snapshot.frontier.turnClock) &&
                snapshot.phase != WatchdogAgentPhase.Parked
            ) snapshot.recoveryResume() else null
            val wakeEvenIfIdle = wakeContinuation || (recovery == null && immediateAwait)
            if (turnStore.wakeWatchdogWorkIfClaimed(entry, recovery, wakeEvenIfIdle = wakeEvenIfIdle)) {
                watchdogLogger.info { "Watchdog woke work for agent=${entry.agentId.value}${expired.diagnosticSuffix()}" }
                return true
            }
            if (recovery != null || wakeEvenIfIdle) return false
            turnStore.removeWatchdogIfClaimed(entry)
        }
        if (removed) {
            watchdogLogger.info { "Watchdog removed idle agent=${entry.agentId.value}${entry.expiredTurn.diagnosticSuffix()}" }
        }
        return removed
    }

    private fun TurnState.Active?.diagnosticSuffix(): String =
        if (this == null) "" else " leaseId=${leaseId.value} turnClock=${turnClock?.value}"

    private fun TurnAgentSnapshot.recoveryResume(): TurnControl.Resume = TurnControl.Resume(
        commandId = Uuid.generateV7().toString(),
        targetRevertClock = frontier.revertClock,
        interruptedAtIndex = frontier.mainTrackIndex,
        reason = ResumeReason.Recovery,
    )

    override suspend fun runLoop(intervalMs: Long) {
        require(intervalMs > 0L) { "intervalMs must be positive, got $intervalMs." }
        while (currentCoroutineContext().isActive) {
            delay(intervalMs)
            try {
                reconcileExpired()
            } catch (e: CancellationException) {
                throw e
            } catch (_: StorageHandoff) {
                runCatching { onStorageHandoff() }
                return
            } catch (e: Throwable) {
                watchdogLogger.warn(e) { "Watchdog reconcileExpired sweep failed" }
            }
        }
    }
}
