@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.scanUnclosedTurnAgents
import io.github.stream29.kodex.agentstorage.postgres.settleAgentStop
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import java.sql.Connection
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*

private val UnclosedTurnScanInterval: Duration = 5.seconds
private const val UnclosedTurnScanBatchLimit: Int = 100

internal fun formatUnconsumedWaitAlert(wait: UnconsumedResolvedWait): String? {
    if (wait.hasLiveOutboxRow) return null
    val issue = if (wait.deadLetterError != null) "dead-lettered outbox" else "orphaned or uncertain delivery"
    return "Unconsumed resolved managed wait ($issue) awaitId=${wait.awaitId.value} " +
        "agentId=${wait.agentId.value} mode=${wait.mode.wireName} hasRetryIssued=${wait.hasRetryIssued} " +
        "deadLetterError=${wait.deadLetterError} diagnosticReason=${wait.diagnosticReason}"
}

internal suspend fun inspectUnconsumedWaitEvidence(
    wait: UnconsumedResolvedWait,
    readQueue: suspend () -> RawControlsSnapshot,
    hasAdmissionRecord: suspend (String) -> Boolean,
    originalRowId: suspend () -> Long?,
): OrphanWaitEvidence {
    val initial = waitDeliveryCommandId(wait.awaitId)
    val snapshot = readQueue()
    var queued = false
    for (entry in snapshot.entries) {
        if (entry !is QueuedControlEntry.Valid) return OrphanWaitEvidence.Uncertain
        // The queue codec unwraps sealed winners; a matching command string alone is not evidence.
        val control = entry.control
        val id = control.commandId
        if (id != initial) {
            val retry = parseWaitRetryCommandIdOrNull(id) ?: continue
            if (retry.first != wait.awaitId) continue
            val original = originalRowId()
            if (original != null && retry.second != original || original == null && wait.hasRetryIssued) {
                return OrphanWaitEvidence.Uncertain
            }
        }
        val matches = when (control) {
            is TurnControl.BuiltinAwaitEvent -> wait.mode == EventWaitMode.Builtin && control.awaitId == wait.awaitId
            is TurnControl.AcpAwaitEvent -> wait.mode == EventWaitMode.Acp && control.awaitId == wait.awaitId
            else -> false
        }
        if (!matches) return OrphanWaitEvidence.Uncertain
        queued = true
    }
    if (!queued) {
        // Admission proves past enqueueing only. A missing key may simply have expired.
        val admitted = hasAdmissionRecord(initial) ||
            originalRowId()?.let { hasAdmissionRecord(waitRetryCommandId(wait.awaitId, it)) } == true
        serverLogger.debug { "Wait absent from queue awaitId=${wait.awaitId.value} hasAdmissionRecord=$admitted" }
    }
    if (readQueue().version != snapshot.version) return OrphanWaitEvidence.Uncertain
    return if (queued) OrphanWaitEvidence.StillInQueueOrAdmitted else OrphanWaitEvidence.Uncertain
}

internal suspend fun inspectOrphanWait(
    database: PostgresDatabase,
    store: TurnStore,
    wait: UnconsumedResolvedWait,
): OrphanWaitEvidence {
    val initial = waitDeliveryCommandId(wait.awaitId)
    try {
        return inspectUnconsumedWaitEvidence(
            wait = wait,
            readQueue = { store.listRawControlsWithVersion(wait.agentId) },
            hasAdmissionRecord = { store.hasAdmissionRecord(wait.agentId, ControlDeduplicationScope.System, it) },
        ) {
        // A derived retry retains the original row until W is consumed, even after the retry is ACKed.
        database.suspendTransaction {
            (connection.connection as Connection).prepareStatement(
                "SELECT id FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id = ?",
            ).use { stmt ->
                stmt.setInt(1, wait.agentId.value)
                stmt.setString(2, initial)
                stmt.executeQuery().use { if (it.next()) it.getLong(1) else null }
            }
        }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        serverLogger.warn(failure) { "Cannot establish delivery evidence for wait ${wait.awaitId.value}." }
        return OrphanWaitEvidence.Uncertain
    }
}

internal fun startUnclosedTurnFallbackScanner(
    scope: CoroutineScope,
    database: PostgresDatabase,
    turnStore: TurnStore,
): Job = scope.launch(CoroutineName("cloud-unclosed-turn-scanner")) {
    while (isActive) {
        delay(UnclosedTurnScanInterval)
        try {
            reconcileUnclosedTurnsOnce(database, turnStore)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            serverLogger.warn(failure) { "Periodic unclosed-turn reconciliation sweep failed." }
        }
    }
}

internal suspend fun reconcileUnclosedTurnsOnce(
    database: PostgresDatabase,
    turnStore: TurnStore,
    batchLimit: Int = UnclosedTurnScanBatchLimit,
): Int {
    require(batchLimit > 0)
    var cursor: AgentId? = null
    var sealed = 0
    do {
        val page = database.scanUnclosedTurnAgents(limit = batchLimit, afterAgentId = cursor)
        if (page.isEmpty()) break
        cursor = page.last().agentId
        for (row in page) {
            if (reconcileUnclosedTurn(database, turnStore, row.agentId, row.turnClock)) sealed++
        }
    } while (page.size == batchLimit)
    return sealed
}

private suspend fun reconcileUnclosedTurn(
    database: PostgresDatabase,
    turnStore: TurnStore,
    agentId: AgentId,
    turnClock: io.github.stream29.kodex.agentstorage.contract.TurnClock,
): Boolean {
    currentCoroutineContext().ensureActive()
    return try {
        val recovery = turnStore.inspectTurnRecoveryState(agentId)
        // Watchdog owns active claims and retained expired/cancelling states.
        if (recovery.liveTurn != null || recovery.retainedState != null || recovery.hasActiveClaim) {
            false
        } else {
            database.settleAgentStop(agentId, turnClock)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        serverLogger.warn(failure) {
            "Failed to reconcile unclosed turn agent=${agentId.value} turn=${turnClock.value}; will retry."
        }
        false
    }
}
