package io.github.stream29.kodex.agentturn.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.contract.isParkedStopLease
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private val watchdogLogger = KotlinLogging.logger {}

/**
 * Compatibility phase classification retained for `inspectClaimedPostgresAgentSnapshot` and
 * `CloudTurnRecoveryActions` until targeted recovery actions migrate to [WatchdogClaimDisposition].
 */
public enum class WatchdogAgentPhase {
    /** Empty, AssistantFinal, parked AwaitPending without immediate outcomes, or Compacted. */
    Parked,

    /** Ordinary tools are still pending. */
    ToolPending,

    /** AwaitPending with at least one immediate outcome ready for recovery or wake handoff. */
    AwaitPendingImmediate,

    /** UserMessage, AssistantCommentary, or ToolCompleted. */
    NeedsResume,

    /** A durable Resume already describes the continuation, including a null reason. */
    Resuming,
}

/**
 * Compatibility read-only snapshot retained for `inspectClaimedPostgresAgentSnapshot` and
 * `CloudTurnRecoveryActions`.
 */
public data class TurnAgentSnapshot(
    public val frontier: MainTrackFrontier,
    public val phase: WatchdogAgentPhase,
    public val isError: Boolean = false,
    /** True when the effective `Snapshot.LlmSettings.pausedThrough` suppresses the current `Resume`. */
    public val paused: Boolean = false,
)

/**
 * Creates a [TurnWatchdog] implementing RL33 §3 branch 3 & §7 while preserving DB-R5 §3.4
 * deletion/owner-unavailability fencing:
 * - Requires proven [checkAdmission] and [isRunGenerationContinuous] before claiming or releasing.
 * - Uses [resolveOwner] to distinguish physical deletion from a deleting/unavailable owner.
 * - Diverts expired [TurnPhase.Cancelling] entries before durable locking without clearing `acp:call`.
 * - Delegates non-cancelling claim verification and durable sealing/ACP failure to [reconcileEntry].
 * - Invokes [onCleanAcpCall] only after proving the expired lease is sealed, unissued, or deleted.
 * - Never constructs synthetic `TurnControl.Resume(reason = ResumeReason.Recovery)`.
 */
public fun TurnWatchdog(
    turnStore: TurnStore,
    resolveOwner: suspend (AgentId) -> WatchdogOwnerResolution,
    reconcileEntry: suspend (WatchdogEntry) -> WatchdogClaimDisposition,
    isRunGenerationContinuous: suspend () -> Boolean,
    checkAdmission: () -> Unit,
    onCleanAcpCall: suspend (AgentId, TurnLeaseId) -> Unit,
    onStorageHandoff: () -> Unit = {},
): TurnWatchdog = TurnWatchdogImpl(
    turnStore = turnStore,
    resolveOwner = resolveOwner,
    reconcileEntry = reconcileEntry,
    isRunGenerationContinuous = isRunGenerationContinuous,
    checkAdmission = checkAdmission,
    onCleanAcpCall = onCleanAcpCall,
    onStorageHandoff = onStorageHandoff,
)

private class TurnWatchdogImpl(
    private val turnStore: TurnStore,
    private val resolveOwner: suspend (AgentId) -> WatchdogOwnerResolution,
    private val reconcileEntry: suspend (WatchdogEntry) -> WatchdogClaimDisposition,
    private val isRunGenerationContinuous: suspend () -> Boolean,
    private val checkAdmission: () -> Unit,
    private val onCleanAcpCall: suspend (AgentId, TurnLeaseId) -> Unit,
    private val onStorageHandoff: () -> Unit,
) : TurnWatchdog {
    override suspend fun reconcileExpired(limit: Int): Int {
        require(limit > 0) { "limit must be positive, got $limit." }
        checkAdmission()
        if (!isRunGenerationContinuous()) {
            watchdogLogger.debug {
                "Skipping Watchdog claim sweep because Redis run generation continuity is unproven."
            }
            return 0
        }
        val entries = turnStore.claimExpiredWatchdog(limit)
        var reconciled = 0
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            checkAdmission()
            if (!isRunGenerationContinuous()) {
                watchdogLogger.debug {
                    "Halting Watchdog sweep before agent=${entry.agentId.value}: run generation continuity unproven."
                }
                break
            }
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
        val expired = entry.expiredTurn
        return when (val resolved = resolveOwner(entry.agentId)) {
            WatchdogOwnerResolution.PhysicallyDeleted -> {
                if (!isRunGenerationContinuous()) return false
                val cleanLease = expired?.leaseId?.takeUnless { it.isParkedStopLease() }
                if (cleanLease != null && !cleanAcpCallSafely(entry.agentId, cleanLease)) return false
                turnStore.discardWatchdogWorkIfClaimed(entry).also { discarded ->
                    if (discarded) {
                        watchdogLogger.info {
                            "Watchdog discarded physically deleted agent=${entry.agentId.value}${expired.diagnosticSuffix()}"
                        }
                    }
                }
            }
            WatchdogOwnerResolution.OwnerUnavailable -> {
                if (expired != null && expired.phase is TurnPhase.Cancelling) {
                    watchdogLogger.warn {
                        "Watchdog retaining cancelling claim for agent=${entry.agentId.value}${expired.diagnosticSuffix()}: " +
                            "physical Agent row exists while owner or tenant is unavailable."
                    }
                } else {
                    watchdogLogger.debug {
                        "Watchdog retaining claim for agent=${entry.agentId.value}${expired.diagnosticSuffix()}: " +
                            "physical Agent row exists while owner or tenant is unavailable."
                    }
                }
                false
            }
            is WatchdogOwnerResolution.Active -> {
                // Pre-lock triage: Cancelling never enters ordinary lost-owner failure and never clears acp:call early.
                if (expired != null && expired.phase is TurnPhase.Cancelling) {
                    if (!isRunGenerationContinuous()) return false
                    return turnStore.wakeWatchdogWorkIfClaimed(
                        entry = entry,
                        recovery = null,
                        wakeEvenIfIdle = true,
                    ).also { woken ->
                        if (woken) {
                            watchdogLogger.info {
                                "Watchdog released Cancelling handoff for agent=${entry.agentId.value}${expired.diagnosticSuffix()}"
                            }
                        }
                    }
                }
                val disposition = withContext(userContextElement(resolved.owner)) {
                    reconcileEntry(entry)
                }
                applyDisposition(entry, disposition)
            }
        }
    }

    private suspend fun applyDisposition(
        entry: WatchdogEntry,
        disposition: WatchdogClaimDisposition,
    ): Boolean {
        val expired = entry.expiredTurn
        checkAdmission()
        if (!isRunGenerationContinuous()) {
            watchdogLogger.debug {
                "Watchdog retaining claim for agent=${entry.agentId.value}${expired.diagnosticSuffix()}: " +
                    "run generation continuity unproven before claim release."
            }
            return false
        }
        return when (disposition) {
            is WatchdogClaimDisposition.Blocked -> {
                watchdogLogger.debug {
                    "Watchdog blocked claim release for agent=${entry.agentId.value}${expired.diagnosticSuffix()}: ${disposition.reason}"
                }
                false
            }
            is WatchdogClaimDisposition.DiscardPhysicallyDeleted -> {
                val cleanLease = disposition.cleanAcpCallLeaseId?.takeUnless { it.isParkedStopLease() }
                if (cleanLease != null && !cleanAcpCallSafely(entry.agentId, cleanLease)) return false
                turnStore.discardWatchdogWorkIfClaimed(entry).also { discarded ->
                    if (discarded) {
                        watchdogLogger.info {
                            "Watchdog discarded physically deleted agent=${entry.agentId.value}${expired.diagnosticSuffix()}"
                        }
                    }
                }
            }
            is WatchdogClaimDisposition.WakeWithoutResume -> {
                val cleanLease = disposition.cleanAcpCallLeaseId?.takeUnless { it.isParkedStopLease() }
                if (cleanLease != null && !cleanAcpCallSafely(entry.agentId, cleanLease)) return false
                turnStore.wakeWatchdogWorkIfClaimed(
                    entry = entry,
                    recovery = null,
                    wakeEvenIfIdle = true,
                ).also { woken ->
                    if (woken) {
                        watchdogLogger.info {
                            "Watchdog woke agent=${entry.agentId.value} without synthetic Resume${expired.diagnosticSuffix()}"
                        }
                    }
                }
            }
            is WatchdogClaimDisposition.WakeIfQueuedOrDisarm -> {
                val cleanLease = disposition.cleanAcpCallLeaseId?.takeUnless { it.isParkedStopLease() }
                if (cleanLease != null && !cleanAcpCallSafely(entry.agentId, cleanLease)) return false
                if (turnStore.wakeWatchdogWorkIfClaimed(entry = entry, recovery = null, wakeEvenIfIdle = false)) {
                    watchdogLogger.info {
                        "Watchdog woke queued controls for agent=${entry.agentId.value}${expired.diagnosticSuffix()}"
                    }
                    return true
                }
                turnStore.removeWatchdogIfClaimed(entry).also { removed ->
                    if (removed) {
                        watchdogLogger.info {
                            "Watchdog disarmed idle agent=${entry.agentId.value}${expired.diagnosticSuffix()}"
                        }
                    }
                }
            }
        }
    }

    private suspend fun cleanAcpCallSafely(agentId: AgentId, leaseId: TurnLeaseId): Boolean = try {
        onCleanAcpCall(agentId, leaseId)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (handoff: StorageHandoff) {
        runCatching { onStorageHandoff() }
        throw handoff
    } catch (failure: Throwable) {
        watchdogLogger.warn(failure) {
            "Failed to clean settled/unissued acp:call for agent=${agentId.value} leaseId=${leaseId.value}; retaining claim for retry."
        }
        false
    }

    private fun TurnState.Active?.diagnosticSuffix(): String =
        if (this == null) "" else " leaseId=${leaseId.value} turnClock=${turnClock?.value}"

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
