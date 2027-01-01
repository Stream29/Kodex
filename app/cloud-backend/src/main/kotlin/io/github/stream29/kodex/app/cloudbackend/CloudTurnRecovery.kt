package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentTurnSettlement
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.activeAgentOwner
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.agentstorage.postgres.scanUnclosedTurnAgents
import io.github.stream29.kodex.agentstorage.postgres.settleAgentStopWithHead
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*

internal fun startUnclosedTurnFallbackScanner(
    scope: CoroutineScope,
    database: PostgresDatabase,
    turnStore: TurnStore,
    onTurnSettled: (suspend (AgentId, AgentTurnSettlement) -> Unit)? = null,
    onStorageHandoff: () -> Unit = {},
): Job = scope.launch(CoroutineName("cloud-unclosed-turn-scanner")) {
    while (isActive) {
        delay(5.seconds)
        try {
            reconcileUnclosedTurnsOnce(database, turnStore, onTurnSettled = onTurnSettled)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: StorageHandoff) {
            runCatching { onStorageHandoff() }
            break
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
    onTurnSettled: (suspend (AgentId, AgentTurnSettlement) -> Unit)? = null,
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
                val owner = database.activeAgentOwner(row.agentId) ?: continue
                val settlement = withContext(userContextElement(owner)) {
                    database.settleAgentStopWithHead(row.agentId, row.turnClock)
                }
                if (settlement.withdrawnAcpNativeAsks && settlement.updatedHead != null && onTurnSettled != null) {
                    try {
                        onTurnSettled(row.agentId, settlement)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (handoff: StorageHandoff) {
                        throw handoff
                    } catch (failure: Exception) {
                        serverLogger.warn(failure) {
                            "Failed to publish ACP ask withdrawal after reconciling turn agent=${row.agentId.value} turn=${row.turnClock.value}."
                        }
                    }
                }
                if (settlement.stopped) sealed++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                serverLogger.warn(failure) {
                    "Failed to reconcile unclosed turn agent=${row.agentId.value} turn=${row.turnClock.value}; will retry."
                }
            }
        }
    } while (page.size == batchLimit)
    return sealed
}
