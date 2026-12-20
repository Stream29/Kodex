package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.scanUnclosedTurnAgents
import io.github.stream29.kodex.agentstorage.postgres.settleAgentStop
import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*

internal fun startUnclosedTurnFallbackScanner(
    scope: CoroutineScope,
    database: PostgresDatabase,
    turnStore: TurnStore,
): Job = scope.launch(CoroutineName("cloud-unclosed-turn-scanner")) {
    while (isActive) {
        delay(5.seconds)
        try {
            reconcileUnclosedTurnsOnce(database, turnStore)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            serverLogger.warn(failure) { "Periodic unclosed-turn reconciliation sweep failed." }
        }
    }
}

/** Only orphaned PG turns are ours. Watchdog owns expired leases and retained Stop handoffs. */
internal suspend fun reconcileUnclosedTurnsOnce(
    database: PostgresDatabase,
    turnStore: TurnStore,
    batchLimit: Int = 100,
): Int {
    require(batchLimit > 0)
    var cursor: AgentId? = null
    var sealed = 0
    do {
        val page = database.scanUnclosedTurnAgents(limit = batchLimit, afterAgentId = cursor)
        if (page.isEmpty()) break
        cursor = page.last().agentId
        for (row in page) {
            currentCoroutineContext().ensureActive()
            try {
                val recovery = turnStore.inspectTurnRecoveryState(row.agentId)
                if (recovery.liveTurn != null || recovery.retainedState != null || recovery.hasActiveClaim) continue
                if (database.settleAgentStop(row.agentId, row.turnClock)) sealed++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                serverLogger.warn(failure) {
                    "Failed to reconcile unclosed turn agent=${row.agentId.value} turn=${row.turnClock.value}; will retry."
                }
            }
        }
    } while (page.size == batchLimit)
    return sealed
}
