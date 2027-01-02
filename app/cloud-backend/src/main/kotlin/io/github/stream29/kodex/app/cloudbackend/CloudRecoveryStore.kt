package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnHandoffStatus
import io.github.stream29.kodex.agentstorage.postgres.CancellingHandoffAgentRow
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresRecoveryTurnLookup
import io.github.stream29.kodex.agentstorage.postgres.readRecoveryTurnLookups
import io.github.stream29.kodex.agentstorage.postgres.scanCancellingHandoffAgents
import io.github.stream29.kodex.agentstorage.postgres.scanUnclosedTurnAgents
import io.github.stream29.kodex.agentturn.contract.LiveTurnObservationSnapshot
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.agentturn.redis.StaleExecutionCleanupResult
import io.github.stream29.kodex.identity.TenantId

internal fun CloudTurnRecoveryStartupContext.recoveryOperations(
    settler: CloudPriorityCancellingHandoffSettler?,
): CloudRecoveryStore {
    require(role.runsWorker == (settler != null)) {
        "Only worker processes may take over a retained cancellation."
    }
    val actions = CloudTurnRecoveryActions(
        gate = gate,
        database = database,
        turnStore = turnStore,
        onTurnSettled = onTurnSettled,
        onWatchdogSettled = { id, lease -> activeHub.acp.reconcileWatchdogSettled(id, lease?.value) },
        targetedWatchdogClaim = CloudTargetedWatchdogClaimPort(turnStore::claimExpiredWatchdogForAgent),
        cancellingHandoffSettler = settler,
        conditionalStaleCleaner = CloudConditionalStaleExecutionCleaner { id, lease, clock, older ->
            when (val result = turnStore.clearStaleExecutionIfMatching(id, lease, clock, older)) {
                StaleExecutionCleanupResult.Cleared -> CloudConditionalStaleCleanupResult.Cleared
                StaleExecutionCleanupResult.NotMatched -> CloudConditionalStaleCleanupResult.NotMatched
                StaleExecutionCleanupResult.ProtectedCancelling -> CloudConditionalStaleCleanupResult.ProtectedCancelling
                is StaleExecutionCleanupResult.Corrupted -> CloudConditionalStaleCleanupResult.Corrupted(result.reason)
            }
        },
    )
    return CloudRecoveryStore(
        database,
        turnStore,
        actions::reconcileExistingCancellingHandoff,
        actions::reconcileDeletedOrStaleExecution,
    )
}

internal class CloudRecoveryStore(
    private val database: PostgresDatabase,
    private val turnStore: RedisTurnStoreHandle,
    private val recoverCancellation: suspend (AgentId, TurnHandoffStatus, TenantId?, LiveTurnObservationSnapshot) -> Unit,
    private val reconcileStale: suspend (AgentId, CloudRecoveryPgTurnLookup, LiveTurnObservationSnapshot) -> Unit,
) : CloudTurnRecoveryScanOperations {
    override suspend fun scanUnclosedTurnAgentsPage(limit: Int, afterAgentId: AgentId?) =
        database.scanUnclosedTurnAgents(limit, afterAgentId)

    override suspend fun scanCancellingHandoffAgentsPage(limit: Int, afterAgentId: AgentId?) =
        database.scanCancellingHandoffAgents(limit, afterAgentId)

    override suspend fun readPgTurnStatuses(agentIds: Set<AgentId>): Map<AgentId, CloudRecoveryPgTurnLookup> {
        val rows = database.readRecoveryTurnLookups(agentIds)
        return buildMap {
            for ((id, row) in rows) {
                when (row) {
                    is PostgresRecoveryTurnLookup.Visible ->
                        put(id, CloudRecoveryPgTurnLookup.Present(row.status, row.tenantId))
                    PostgresRecoveryTurnLookup.PhysicallyAbsent ->
                        put(id, CloudRecoveryPgTurnLookup.AbsentOrDeleted)
                    // Omission blocks this scan. Loss of visibility must never authorize Redis cleanup.
                    PostgresRecoveryTurnLookup.OwnerDeleting,
                    PostgresRecoveryTurnLookup.InaccessibleOrUnknown -> continue
                }
            }
        }
    }

    override suspend fun recoverMissingRetainedCancellingHandoff(
        row: CancellingHandoffAgentRow,
        attempt: CloudRecoveryAttempt,
        gate: CloudTurnRecoveryGate,
    ) = recoverMissingRetainedCancellingHandoffRow(row, attempt, gate, database, turnStore)

    override suspend fun reconcileExistingCancellingHandoff(
        agentId: AgentId,
        pgStatus: TurnHandoffStatus,
        tenantId: TenantId?,
        observation: LiveTurnObservationSnapshot,
    ) = recoverCancellation(agentId, pgStatus, tenantId, observation)

    override suspend fun reconcileDeletedOrStaleExecution(
        agentId: AgentId,
        pgLookup: CloudRecoveryPgTurnLookup,
        observation: LiveTurnObservationSnapshot,
    ) = reconcileStale(agentId, pgLookup, observation)
}
